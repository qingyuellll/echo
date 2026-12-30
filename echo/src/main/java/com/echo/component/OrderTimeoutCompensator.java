package com.echo.component;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.echo.entity.PreOrder;
import com.echo.entity.Seat;
import com.echo.entity.Ticket;
import com.echo.enums.PreOrderStatus;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ITicketOrderService;
import com.echo.service.ITicketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.annotation.PostConstruct;
import java.util.List;
import java.util.Objects;

/**
 * 超时预订单分阶段幂等补偿组件
 * <p>
 * 取消流程拆成两个阶段，使 MySQL 写入、Redis 回滚、预订单删除在重试场景下均可重复执行：
 * <p>
 * 第一阶段 {@link #beginCancel(PreOrder)}（单事务）：
 * 1. 预订单状态 CAS：待支付(0) → 取消处理中(5)，抢占成功即取得该预订单的超时取消独占权；
 * 2. 普通票恢复 MySQL 库存，失败抛出异常整体回滚；
 * 3. 释放预占座位，按 pre_order_id 条件更新；
 * 事务提交后预订单保持“取消处理中”，支付、用户取消、定时补偿的 0 条件更新均会失败；
 * 重试读到状态 5 时直接返回续做信号，跳过重复的资源归还。
 * <p>
 * 第二阶段（调用方执行）：幂等回滚秒杀 Redis 库存，随后调用 {@link #completeCancel(String)} 删除预订单行；
 * 删除动作按幂等语义处理，行已删除视为完成。
 *
 * @author echo
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTimeoutCompensator {

    /** 票种类型：秒杀票 */
    private static final int TICKET_TYPE_SECKILL = 1;
    /** 座位状态：已锁定 */
    private static final int SEAT_STATUS_LOCKED = 1;
    /** 座位状态：空闲 */
    private static final int SEAT_STATUS_FREE = 0;

    private final IPreOrderService preOrderService;
    private final ITicketService ticketService;
    private final ITicketOrderService ticketOrderService;
    private final ISeatService seatService;
    private final PlatformTransactionManager transactionManager;

    /** 秒杀库存幂等回滚脚本（按预订单ID去重，重复调用不会重复加库存） */
    @javax.annotation.Resource
    private org.springframework.data.redis.core.script.DefaultRedisScript<Long> seckillRollbackIdempotentScript;

    @javax.annotation.Resource
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    private TransactionTemplate transactionTemplate;

    @PostConstruct
    public void initTransactionTemplate() {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 第一阶段处理结果
     *
     * @param proceed           true=继续执行 Redis 回滚与预订单删除；false=该预订单已被其他流程处理完成
     * @param releasedSeatIds   本次事务释放的座位ID列表（续做场景为空列表）
     */
    public record BeginResult(boolean proceed, List<Long> releasedSeatIds) {

        public static BeginResult done() {
            return new BeginResult(false, List.of());
        }

        public static BeginResult resume() {
            return new BeginResult(true, List.of());
        }

        public static BeginResult claimed(List<Long> releasedSeatIds) {
            return new BeginResult(true, releasedSeatIds == null ? List.of() : releasedSeatIds);
        }
    }

    /**
     * 第一阶段：抢占预订单并归还 MySQL 侧资源（普通票库存 + 预占座位）
     *
     * @param preOrder 待处理预订单
     * @return 处理结果；proceed=false 表示已被其他流程处理
     */
    public BeginResult beginCancel(PreOrder preOrder) {
        BeginResult result = transactionTemplate.execute(status -> doBeginCancel(preOrder));
        return result != null ? result : BeginResult.done();
    }

    private BeginResult doBeginCancel(PreOrder preOrder) {
        String tempId = preOrder.getTempId();

        // 1. CAS 抢占：0→5；先执行锁定更新，抢占失败再读取最新状态
        boolean claimed = preOrderService.update()
                .set("status", PreOrderStatus.CANCELLING.getCode())
                .eq("temp_id", tempId)
                .eq("status", PreOrderStatus.PENDING_PAYMENT.getCode())
                .update();
        if (!claimed) {
            PreOrder latest = preOrderService.getById(tempId);
            if (latest != null && latest.getStatus() != null
                    && latest.getStatus() == PreOrderStatus.CANCELLING.getCode()) {
                log.info("[超时补偿] 预订单处于取消处理中，续做后续步骤 - tempId:{}", tempId);
                return BeginResult.resume();
            }
            log.info("[超时补偿] 预订单已被其他流程处理，跳过 - tempId:{}, latestStatus:{}",
                    tempId, latest != null ? latest.getStatus() : "已删除");
            return BeginResult.done();
        }

        // 2. 普通票恢复 MySQL 库存；秒杀票库存位于 Redis，由第二阶段幂等回滚
        Long ticketId = preOrder.getTicketId();
        if (ticketId != null) {
            Ticket ticket = ticketService.getById(ticketId);
            boolean isSeckill = ticket != null && ticket.getType() != null
                    && ticket.getType() == TICKET_TYPE_SECKILL;
            if (ticket != null && !isSeckill) {
                Integer quantity = preOrder.getQuantity() != null ? preOrder.getQuantity() : 1;
                boolean restored = ticketOrderService.restoreStockForExpiredOrder(ticketId, quantity);
                if (!restored) {
                    throw new IllegalStateException("普通票库存恢复失败 - tempId:" + tempId + ", ticketId:" + ticketId);
                }
            }
        }

        // 3. 释放预占座位（按 pre_order_id 条件更新）
        List<Seat> occupiedSeats = seatService.list(new QueryWrapper<Seat>()
                .eq("pre_order_id", tempId)
                .eq("status", SEAT_STATUS_LOCKED));
        List<Long> seatIds = occupiedSeats == null ? List.of() : occupiedSeats.stream()
                .map(Seat::getId)
                .filter(Objects::nonNull)
                .toList();
        if (!seatIds.isEmpty()) {
            boolean released = seatService.update()
                    .set("status", SEAT_STATUS_FREE)
                    .set("pre_order_id", null)
                    .in("id", seatIds)
                    .eq("pre_order_id", tempId)
                    .update();
            if (!released) {
                throw new IllegalStateException("座位释放失败 - tempId:" + tempId);
            }
        }

        log.info("[超时补偿] 第一阶段完成 - tempId:{}, ticketId:{}, 释放座位数:{}",
                tempId, ticketId, seatIds.size());
        return BeginResult.claimed(seatIds);
    }

    /**
     * 第二阶段收尾：删除取消处理中的预订单行。
     * 行已不存在时视为已完成，重复执行安全。
     *
     * @param tempId 预订单ID
     */
    public void completeCancel(String tempId) {
        boolean deleted = preOrderService.removeById(tempId);
        if (deleted) {
            log.info("[超时补偿] 预订单行已删除 - tempId:{}", tempId);
            return;
        }
        PreOrder remaining = preOrderService.getById(tempId);
        if (remaining != null) {
            throw new IllegalStateException("预订单删除失败 - tempId:" + tempId + ", status:" + remaining.getStatus());
        }
        log.info("[超时补偿] 预订单行已不存在，按幂等完成 - tempId:{}", tempId);
    }

    /**
     * 完整超时取消编排（MQ 延时消息与定时补偿共用同一入口）：
     * 1. 第一阶段事务：0→5 抢占、普通票库存回补、预占座位释放
     * 2. 秒杀票 Redis 库存按预订单ID幂等回滚
     * 3. 删除取消处理中预订单行
     *
     * @param preOrder 过期预订单
     * @return 释放的座位ID列表；预订单已被其它流程处理（支付/取消完成）时返回 null
     */
    public List<Long> cancelExpiredPreOrder(PreOrder preOrder) {
        BeginResult beginning = beginCancel(preOrder);
        if (!beginning.proceed()) {
            return null;
        }
        rollbackSeckillStockIdempotent(preOrder);
        completeCancel(preOrder.getTempId());
        return beginning.releasedSeatIds();
    }

    /**
     * 秒杀票 Redis 库存幂等回滚：
     * 仅处理秒杀票且库存键存在；Lua 内按 preOrderId 幂等键去重，重复消费/重试不会重复加库存
     */
    private void rollbackSeckillStockIdempotent(PreOrder preOrder) {
        String tempId = preOrder.getTempId();
        Long ticketId = preOrder.getTicketId();
        if (ticketId == null) {
            log.warn("[超时补偿] 无票种信息，跳过秒杀库存回滚 - tempId:{}", tempId);
            return;
        }
        Ticket ticket = ticketService.getById(ticketId);
        if (ticket == null) {
            log.warn("[超时补偿] 票种不存在，跳过秒杀库存回滚 - ticketId:{}", ticketId);
            return;
        }
        boolean isSeckill = ticket.getType() != null && ticket.getType() == TICKET_TYPE_SECKILL;
        if (!isSeckill) {
            return;
        }

        String stockKey = com.echo.utils.RedisConstants.SECKILL_STOCK_KEY + ticketId;
        if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(stockKey))) {
            log.warn("[超时补偿] 秒杀库存Key不存在，跳过回滚 - ticketId:{}, tempId:{}", ticketId, tempId);
            return;
        }

        Long userId = preOrder.getUserId();
        int quantity = preOrder.getQuantity() != null ? preOrder.getQuantity() : 1;
        List<String> keys = java.util.Arrays.asList(
                stockKey,
                com.echo.utils.RedisConstants.SECKILL_ORDER_KEY + ticketId,
                com.echo.utils.RedisConstants.PENDING_PRE_ORDER + tempId,
                "seckill:rollback:done:" + tempId,
                com.echo.utils.RedisConstants.Seckill.PENDING_KEY + ticketId
        );
        Long result = stringRedisTemplate.execute(
                seckillRollbackIdempotentScript,
                keys,
                String.valueOf(userId != null ? userId : 0),
                String.valueOf(quantity)
        );
        if (result == null) {
            throw new IllegalStateException("秒杀库存回滚脚本返回空结果 - tempId:" + tempId);
        }
        if (result == 0L) {
            log.info("[超时补偿] 秒杀库存回滚成功 - ticketId:{}, userId:{}, quantity:{}, tempId:{}",
                    ticketId, userId, quantity, tempId);
        } else if (result == 1L) {
            log.info("[超时补偿] 秒杀库存已回滚过，幂等命中 - tempId:{}", tempId);
        } else if (result == 2L) {
            log.warn("[超时补偿] 秒杀库存Key已不存在，跳过回滚 - ticketId:{}, tempId:{}", ticketId, tempId);
        } else {
            throw new IllegalStateException("秒杀库存回滚返回异常值:" + result + " - tempId:" + tempId);
        }
    }
}
