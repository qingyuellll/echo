package com.echo.mq;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.echo.component.OrderTimeoutCompensator;
import com.echo.component.ShowCacheInvalidator;
import com.echo.entity.PreOrder;
import com.echo.entity.Ticket;
import com.echo.enums.PreOrderStatus;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ITicketService;
import com.echo.utils.MqConstants;
import com.echo.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * 订单超时自动取消消费者(RocketMQ Clustering模式)
 * <p>
 * 消费延时消息，自动取消超时未支付订单并回滚库存、释放座位、清理缓存。
 * <p>
 * 重试与幂等设计：
 * 1. 消息体为空、JSON解析失败、缺少tempId/orderId属于永久性错误，记录指标后确认消费成功；
 * 2. 数据库与Redis瞬时异常向上抛出，容器返回RECONSUME_LATER触发重试，3次后进入死信队列；
 * 3. 秒杀库存回滚由幂等Lua脚本执行，同一预订单重复回滚直接返回幂等命中；
 * 4. MySQL侧采用两阶段补偿：状态0→5并归还普通库存与座位在单事务提交，Redis回滚完成后删除预订单行；
 * 5. 重试读到状态5时跳过已完成的MySQL资源归还，仅续做Redis回滚与预订单删行；
 * 6. 提交后的座位锁释放、缓存清理为软清理，依赖TTL与定时补偿兜底。
 *
 * @author tulip
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rocketmq.enabled", havingValue = "true")
@RocketMQMessageListener(
        topic = MqConstants.ORDER_TIMEOUT_TOPIC,
        consumerGroup = MqConstants.ORDER_TIMEOUT_CONSUMER_GROUP
)
public class OrderTimeoutConsumer implements RocketMQListener<MessageExt>,
        RocketMQPushConsumerLifecycleListener {

    /** 秒杀票类型标识 */
    private static final int TICKET_TYPE_SECKILL = 1;
    /** 秒杀库存回滚幂等Key前缀 */
    private static final String SECKILL_ROLLBACK_IDEM_KEY = "seckill:rollback:done:";

    @Override
    public void prepareStart(DefaultMQPushConsumer consumer) {
        // 消费失败最多重试3次（RocketMQ默认16次），耗尽后进入死信队列 %DLQ%+组名，由DlqAlertMonitor告警
        consumer.setMaxReconsumeTimes(3);
    }

    /** 预订单服务(查询预订单) */
    @Resource
    private IPreOrderService preOrderService;

    /** 座位服务(释放座位锁) */
    @Resource
    private ISeatService seatService;

    /** 票种服务(查询票种信息判断是否秒杀票) */
    @Resource
    private ITicketService ticketService;

    /** 超时取消事务组件(MySQL侧单事务补偿) */
    @Resource
    private OrderTimeoutCompensator orderTimeoutCompensator;

    /** 演出缓存失效器(提交后清理演出详情与票种缓存) */
    @Resource
    private ShowCacheInvalidator showCacheInvalidator;

    /** Redis字符串操作模板(秒杀库存回滚/缓存清理) */
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 秒杀库存幂等回滚Lua脚本 */
    @Resource
    private DefaultRedisScript<Long> seckillRollbackIdempotentScript;

    /** 订单指标监控服务(可选，用于记录超时处理指标) */
    @Resource
    private OrderMetricsService orderMetricsService;

    /**
     * 处理超时订单消息
     * <p>
     * 核心流程：解析消息 → 校验参数 → 查询预订单 → 秒杀库存幂等回滚 → MySQL单事务取消 → 提交后清理
     *
     * @param rawMessage RocketMQ原始消息
     */
    @Override
    public void onMessage(MessageExt rawMessage) {
        long startTime = System.currentTimeMillis();

        JSONObject payload = parsePayload(rawMessage);
        if (payload == null) {
            return;
        }

        String tempId = payload.getStr("tempId");
        String orderId = payload.getStr("orderId");
        if (StrUtil.isBlank(tempId) && StrUtil.isBlank(orderId)) {
            log.error("[超时订单] 消息缺少tempId和orderId字段，确认消费成功");
            recordFailMetrics("unknown", "缺少tempId/orderId", startTime);
            return;
        }

        String preOrderId = StrUtil.isNotBlank(tempId) ? tempId : orderId;
        log.info("[超时订单] 收到延时消息 - preOrderId:{}, userId:{}, ticketId:{}",
                preOrderId, payload.getLong("userId"), payload.getLong("ticketId"));

        try {
            PreOrder preOrder = queryAndValidatePreOrder(preOrderId);
            if (preOrder == null) {
                recordSuccessMetrics(startTime, preOrderId, "订单不存在或已处理");
                return;
            }

            Long ticketId = preOrder.getTicketId();
            Long userId = preOrder.getUserId();
            Integer quantity = resolveQuantity(preOrder);

            // 第一阶段：抢占取消处理中状态(0→5)并归还MySQL侧资源(普通库存+座位)，单事务提交
            OrderTimeoutCompensator.BeginResult beginResult =
                    orderTimeoutCompensator.beginCancel(preOrder);
            if (!beginResult.proceed()) {
                recordSuccessMetrics(startTime, preOrderId, "幂等拦截");
                return;
            }

            // 第二阶段：秒杀票 Redis 库存幂等回滚，重复重试由幂等Key吸收
            rollbackSeckillStockIdempotent(ticketId, userId, preOrderId, quantity);

            // 第二阶段收尾：删除取消处理中的预订单行，行已删除按幂等完成
            orderTimeoutCompensator.completeCancel(preOrderId);

            cleanupAfterCommit(preOrder, beginResult.releasedSeatIds());

            log.info("[超时订单] 处理完成 - preOrderId:{}, ticketId:{}, 释放座位数:{}",
                    preOrderId, ticketId, beginResult.releasedSeatIds().size());
            recordSuccessMetrics(startTime, preOrderId, "成功");

        } catch (Exception e) {
            boolean retryable = isRetryable(e);
            log.error("[超时订单] 处理失败 - preOrderId:{}, retryable:{}, error:{}",
                    preOrderId, retryable, e.getMessage(), e);
            recordFailMetrics(preOrderId, e.getMessage(), startTime);
            if (retryable) {
                // 抛出到监听器容器之外，容器返回 RECONSUME_LATER 触发 Broker 重试
                throw new RuntimeException("超时订单处理失败，触发MQ重试", e);
            }
            log.warn("[超时订单] 不可重试异常，确认消费成功 - preOrderId:{}", preOrderId);
        }
    }

    /**
     * 解析原始消息体。
     * 消息体为空或 JSON 格式非法属于永久性错误，记录指标后返回 null，消费位点正常提交。
     */
    private JSONObject parsePayload(MessageExt rawMessage) {
        if (rawMessage == null || rawMessage.getBody() == null || rawMessage.getBody().length == 0) {
            log.error("[超时订单] 消息体为空，确认消费成功");
            recordFailMetrics("unknown", "消息体为空", System.currentTimeMillis());
            return null;
        }
        try {
            String body = new String(rawMessage.getBody(), StandardCharsets.UTF_8);
            if (StrUtil.isBlank(body)) {
                log.error("[超时订单] 消息体为空白，确认消费成功，msgId:{}", rawMessage.getMsgId());
                recordFailMetrics("unknown", "消息体为空白", System.currentTimeMillis());
                return null;
            }
            return JSONUtil.parseObj(body);
        } catch (Exception e) {
            log.error("[超时订单] 消息体解析失败，确认消费成功，msgId:{}, error:{}",
                    rawMessage.getMsgId(), e.getMessage());
            recordFailMetrics("unknown", "消息体解析失败", System.currentTimeMillis());
            return null;
        }
    }

    /**
     * 查询预订单并验证状态。
     * 待支付(0)进入首次补偿；取消处理中(5)说明前一次补偿已完成MySQL资源归还，继续执行后续步骤；
     * 其他状态或已删除表示已被支付、用户取消等流程处理完成。
     *
     * @param preOrderId 预订单ID
     * @return 预订单实体(待支付或取消处理中), null(已处理完成)
     */
    private PreOrder queryAndValidatePreOrder(String preOrderId) {
        PreOrder preOrder = preOrderService.getById(preOrderId);

        if (preOrder == null) {
            log.info("[超时订单] 预订单不存在（已支付或已取消），跳过 - preOrderId:{}", preOrderId);
            return null;
        }

        Integer status = preOrder.getStatus();
        boolean processable = status != null
                && (status == PreOrderStatus.PENDING_PAYMENT.getCode()
                || status == PreOrderStatus.CANCELLING.getCode());
        if (!processable) {
            log.info("[超时订单] 预订单状态无需超时处理（status={}），跳过 - preOrderId:{}",
                    status, preOrderId);
            return null;
        }

        return preOrder;
    }

    /**
     * 解析购买数量(默认为1)
     */
    private Integer resolveQuantity(PreOrder preOrder) {
        return preOrder.getQuantity() != null ? preOrder.getQuantity() : 1;
    }

    /**
     * 秒杀票 Redis 库存幂等回滚。
     * Lua 脚本内检查幂等Key：首次执行 INCRBY/SREM/DEL 并写入幂等Key，重复调用返回幂等命中，
     * 重试或并发投递不会造成库存重复增加。
     */
    private void rollbackSeckillStockIdempotent(Long ticketId, Long userId, String preOrderId, Integer quantity) {
        if (ticketId == null) {
            log.warn("[超时订单] 无票种信息，跳过秒杀库存回滚 - preOrderId:{}", preOrderId);
            return;
        }

        Ticket ticket = ticketService.getById(ticketId);
        if (ticket == null) {
            log.warn("[超时订单] 票种不存在，跳过秒杀库存回滚 - ticketId:{}", ticketId);
            return;
        }

        boolean isSeckill = ticket.getType() != null && ticket.getType() == TICKET_TYPE_SECKILL;
        if (!isSeckill) {
            return;
        }

        String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;
        if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(stockKey))) {
            log.warn("[超时订单] 秒杀库存Key不存在，跳过回滚 - ticketId:{}, preOrderId:{}", ticketId, preOrderId);
            return;
        }

        List<String> keys = Arrays.asList(
                stockKey,
                RedisConstants.SECKILL_ORDER_KEY + ticketId,
                RedisConstants.PENDING_SECKILL_ORDER + preOrderId,
                SECKILL_ROLLBACK_IDEM_KEY + preOrderId
        );
        Long result = stringRedisTemplate.execute(
                seckillRollbackIdempotentScript,
                keys,
                String.valueOf(userId != null ? userId : 0),
                String.valueOf(quantity != null ? quantity : 1)
        );

        if (result == null) {
            throw new IllegalStateException("秒杀库存回滚脚本返回空结果 - preOrderId:" + preOrderId);
        }
        if (result == 0L) {
            log.info("[超时订单] 秒杀库存回滚成功 - ticketId:{}, userId:{}, quantity:{}, preOrderId:{}",
                    ticketId, userId, quantity, preOrderId);
        } else if (result == 1L) {
            log.info("[超时订单] 秒杀库存已回滚过，幂等命中 - preOrderId:{}", preOrderId);
        } else if (result == 2L) {
            log.warn("[超时订单] 秒杀库存Key已不存在，跳过回滚 - ticketId:{}, preOrderId:{}", ticketId, preOrderId);
        } else {
            throw new IllegalStateException("秒杀库存回滚返回异常值:" + result + " - preOrderId:" + preOrderId);
        }
    }

    /**
     * 判断异常是否可重试。
     * 参数非法（IllegalArgumentException）属于永久性错误，其余查询与补偿异常按可恢复处理触发重试。
     */
    private boolean isRetryable(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof IllegalArgumentException) {
                return false;
            }
            cursor = cursor.getCause();
        }
        return true;
    }

    /**
     * 事务提交后的软清理：释放座位归属锁、删除待支付缓存、失效演出与票种缓存。
     * 每一步独立捕获异常，清理失败由锁TTL与缓存TTL兜底。
     */
    private void cleanupAfterCommit(PreOrder preOrder, List<Long> releasedSeatIds) {
        Long ticketId = preOrder.getTicketId();
        Long userId = preOrder.getUserId();
        String preOrderId = preOrder.getTempId();

        for (Long seatId : releasedSeatIds) {
            try {
                seatService.releaseSeatLockIfOwned(ticketId, seatId, userId);
            } catch (Exception e) {
                log.warn("[超时订单] 释放座位锁失败 - seatId:{}, preOrderId:{}, error:{}",
                        seatId, preOrderId, e.getMessage());
            }
        }

        try {
            stringRedisTemplate.delete(RedisConstants.PENDING_PRE_ORDER + preOrderId);
        } catch (Exception e) {
            log.warn("[超时订单] 清理预订单缓存失败 - preOrderId:{}, error:{}", preOrderId, e.getMessage());
        }

        try {
            if (preOrder.getShowId() != null) {
                showCacheInvalidator.invalidateAllNow(preOrder.getShowId());
            }
        } catch (Exception e) {
            log.warn("[超时订单] 失效演出缓存失败 - showId:{}, error:{}", preOrder.getShowId(), e.getMessage());
        }
    }

    /**
     * 记录成功处理的监控指标
     */
    private void recordSuccessMetrics(long startTime, String preOrderId, String result) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordOrderTimeoutSuccess(preOrderId, result, duration);
        } catch (Exception ignored) {
        }
    }

    /**
     * 记录失败处理的监控指标
     */
    private void recordFailMetrics(String preOrderId, String errorMessage, long startTime) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordOrderTimeoutFail(preOrderId, errorMessage, duration);
        } catch (Exception ignored) {
        }
    }
}
