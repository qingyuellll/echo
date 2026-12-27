package com.echo.mq;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.echo.entity.PreOrder;
import com.echo.enums.PreOrderStatus;
import com.echo.message.SeckillOrderMessage;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.utils.MqConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;

/**
 * 秒杀预订单消费者(RocketMQ Clustering模式)
 * <p>
 * 轻量级预处理组件：接收秒杀成功消息，仅做状态确认和日志记录，
 * 真正的建单+扣库存由payOrder()在支付时同步完成。
 * <p>
 * 异常与重试策略：
 * 1. 消息体为空、JSON解析失败、缺少tempId、非法参数属于不可重试异常，记录失败指标后确认消费成功；
 * 2. 数据库超时、连接失败等可恢复异常记录日志与指标后向上抛出，容器返回RECONSUME_LATER触发Broker重试；
 * 3. 重试次数由 maxReconsumeTimes=3 控制，耗尽后进入死信队列由 DlqAlertMonitor 告警。
 * <p>
 * 幂等性：本消费者只读查询预订单并记录日志与指标，重复投递可直接重放。
 *
 * @author tulip
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rocketmq.enabled", havingValue = "true")
@RocketMQMessageListener(
        topic = MqConstants.SECKILL_ORDER_TOPIC,
        consumerGroup = MqConstants.SECKILL_ORDER_CONSUMER_GROUP
)
public class SeckillOrderConsumer implements RocketMQListener<MessageExt>,
        RocketMQPushConsumerLifecycleListener {

    @Override
    public void prepareStart(DefaultMQPushConsumer consumer) {
        // 消费失败最多重试3次（RocketMQ默认16次），耗尽后进入死信队列 %DLQ%+组名，由DlqAlertMonitor告警
        consumer.setMaxReconsumeTimes(3);
    }

    /** 预订单服务(查询预订单状态) */
    @Resource
    private IPreOrderService preOrderService;

    /** 订单指标监控服务(可选，用于记录秒杀消费指标) */
    @Resource
    private OrderMetricsService orderMetricsService;

    /**
     * 处理秒杀预订单消息
     * <p>
     * 核心职责：解析消息 → 参数校验 → 查询PreOrder → 状态确认 → 记录日志
     * <p>
     * 设计原则：轻量级、无副作用、可重试、可观察
     *
     * @param rawMessage RocketMQ原始消息
     */
    @Override
    public void onMessage(MessageExt rawMessage) {
        long startTime = System.currentTimeMillis();

        SeckillOrderMessage message = parseMessage(rawMessage);
        if (message == null) {
            return;
        }

        if (!validateMessage(message, startTime)) {
            return;
        }

        log.info("[秒杀消费] 收到预订单消息 - tempId:{}, userId:{}, ticketId:{}",
                message.getTempId(), message.getUserId(), message.getTicketId());

        try {
            PreOrder preOrder = queryAndValidatePreOrder(message.getTempId());
            if (preOrder == null) {
                recordSuccessMetrics(startTime, message.getTempId(), "订单不存在");
                return;
            }

            logInfoForValidOrder(message, preOrder);
            recordSuccessMetrics(startTime, message.getTempId(), "确认有效");

        } catch (Exception e) {
            boolean retryable = isRetryable(e);
            log.error("[秒杀消费] 处理失败 - tempId:{}, retryable:{}, error:{}",
                    message.getTempId(), retryable, e.getMessage(), e);
            recordFailMetrics(message.getTempId(), e.getMessage(), startTime);
            if (retryable) {
                // 抛出到监听器容器之外，容器返回 RECONSUME_LATER 触发 Broker 重试
                throw new RuntimeException("秒杀预订单消息处理失败，触发MQ重试", e);
            }
            log.warn("[秒杀消费] 不可重试异常，确认消费成功 - tempId:{}", message.getTempId());
        }
    }

    /**
     * 解析原始消息体为秒杀预订单消息。
     * 消息体为空或 JSON 格式非法属于永久性错误，记录指标后返回 null，消费位点正常提交。
     *
     * @param rawMessage RocketMQ原始消息
     * @return 解析后的消息；null 表示消息不可用
     */
    private SeckillOrderMessage parseMessage(MessageExt rawMessage) {
        if (rawMessage == null || rawMessage.getBody() == null || rawMessage.getBody().length == 0) {
            log.error("[秒杀消费] 消息体为空，确认消费成功");
            recordFailMetrics("unknown", "消息体为空", System.currentTimeMillis());
            return null;
        }

        try {
            String body = new String(rawMessage.getBody(), StandardCharsets.UTF_8);
            if (StrUtil.isBlank(body)) {
                log.error("[秒杀消费] 消息体为空白，确认消费成功，msgId:{}", rawMessage.getMsgId());
                recordFailMetrics("unknown", "消息体为空白", System.currentTimeMillis());
                return null;
            }
            JSONObject json = JSONUtil.parseObj(body);
            SeckillOrderMessage message = new SeckillOrderMessage();
            message.setTempId(json.getStr("tempId"));
            message.setUserId(json.getLong("userId"));
            message.setTicketId(json.getLong("ticketId"));
            return message;
        } catch (Exception e) {
            log.error("[秒杀消费] 消息体解析失败，确认消费成功，msgId:{}, error:{}",
                    rawMessage.getMsgId(), e.getMessage());
            recordFailMetrics("unknown", "消息体解析失败", System.currentTimeMillis());
            return null;
        }
    }

    /**
     * 校验消息参数有效性。
     * 参数缺失属于永久性错误，记录指标后确认消费成功，避免无效重试进入死信队列。
     *
     * @param message   秒杀预订单消息
     * @param startTime 开始时间戳
     * @return true=有效, false=无效
     */
    private boolean validateMessage(SeckillOrderMessage message, long startTime) {
        if (message == null || StrUtil.isBlank(message.getTempId())) {
            log.error("[秒杀消费] 消息缺少tempId字段，确认消费成功");
            recordFailMetrics("unknown", "缺少tempId", startTime);
            return false;
        }
        return true;
    }

    /**
     * 判断异常是否可重试。
     * 参数非法（IllegalArgumentException）属于永久性错误，其余查询链路异常按可恢复处理触发重试。
     *
     * @param error 捕获到的异常
     * @return true=可重试, false=不可重试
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
     * 查询预订单并验证状态
     * <p>
     * 两道防线：
     * 1. 存在性校验（PreOrder是否已被删除）
     * 2. 状态校验（是否已被取消）
     *
     * @param tempId 预订单ID
     * @return 预订单实体(如果有效), null(如果无效)
     */
    private PreOrder queryAndValidatePreOrder(String tempId) {
        PreOrder preOrder = preOrderService.getById(tempId);

        if (preOrder == null) {
            log.warn("[秒杀消费] 预订单不存在（可能已支付并清理），tempId:{}", tempId);
            return null;
        }

        Integer status = preOrder.getStatus();
        if (status != null && (status == PreOrderStatus.CANCELLED.getCode()
                || status == PreOrderStatus.CANCELLING.getCode())) {
            log.info("[秒杀消费] 预订单已取消或取消处理中，无需处理 - tempId:{}, status:{}", tempId, status);
            return null;
        }

        return preOrder;
    }

    /**
     * 记录有效预订单的详细信息日志
     *
     * @param message 秒杀预订单消息
     * @param preOrder 预订单实体
     */
    private void logInfoForValidOrder(SeckillOrderMessage message, PreOrder preOrder) {
        log.info("[秒杀消费] 预订单确认有效，等待用户支付 - tempId:{}, userId:{}, ticketId:{}, 数量:{}, 状态:{}",
                message.getTempId(),
                preOrder.getUserId(),
                preOrder.getTicketId(),
                preOrder.getQuantity(),
                PreOrderStatus.descriptionOf(preOrder.getStatus()));
    }

    /**
     * 记录成功处理的监控指标
     *
     * @param startTime 开始时间戳
     * @param tempId 预订单ID
     * @param result 结果描述
     */
    private void recordSuccessMetrics(long startTime, String tempId, String result) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordSeckillOrderSuccess(tempId, result, duration);
        } catch (Exception ignored) {
        }
    }

    /**
     * 记录失败处理的监控指标
     *
     * @param tempId 预订单ID
     * @param errorMessage 错误信息
     * @param startTime 开始时间戳
     */
    private void recordFailMetrics(String tempId, String errorMessage, long startTime) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordSeckillOrderFail(tempId, errorMessage, duration);
        } catch (Exception ignored) {
        }
    }
}
