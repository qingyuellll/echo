package com.echo.event.listener;

import com.echo.component.ShowCacheInvalidator;
import com.echo.event.OrderStatusChangeEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 订单状态变更后的缓存失效监听器
 * <p>
 * 业务场景：
 * - 订单支付、退款、取消、超时、核销后，演出详情与票种列表中的已售数量和库存发生变化
 * - 需要让 Redis 缓存与各节点 Caffeine 本地缓存失效，下次查询回源最新数据
 * <p>
 * 时序约束：
 * - 发布方处于事务中时，事件在事务成功提交之后触发，消费到的事件对应已提交的数据库状态
 * - 发布方处于事务之外时，事件在发布时立即触发（fallbackExecution = true）
 * - 失效动作异步执行，订单主流程无需等待缓存清理完成
 * - 失效器统一执行本地删除、Redis 删除、即时广播与延时二次删除
 *
 * @see OrderStatusChangeEvent 订单状态变更领域事件
 * @see ShowCacheInvalidator 演出相关缓存失效器
 * @author echo
 * @version 3.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TicketSoldCountUpdater {

    /** 演出相关缓存失效器 */
    private final ShowCacheInvalidator showCacheInvalidator;

    /**
     * 事务提交后处理订单状态变更事件，执行缓存失效
     *
     * @param event 订单状态变更事件对象
     */
    @Async("cacheDeleteExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onOrderStatusChange(OrderStatusChangeEvent event) {
        String eventType = resolveEventTypeDescription(event.getEventType());
        handleCacheInvalidate(event, eventType);
    }

    /**
     * 根据事件类型代码转换为中文描述
     *
     * @param eventType 事件类型代码（PAY/REFUND/CANCEL/TIMEOUT/VERIFY等）
     * @return 中文描述字符串
     */
    private String resolveEventTypeDescription(String eventType) {
        if (eventType == null) {
            return "未知事件";
        }
        return switch (eventType) {
            case "PAY" -> "支付成功";
            case "REFUND" -> "退款成功";
            case "CANCEL" -> "订单取消";
            case "TIMEOUT" -> "超时取消";
            case "VERIFY" -> "核销入场";
            default -> "其他事件(" + eventType + ")";
        };
    }

    /**
     * 执行缓存失效的核心逻辑
     * <p>
     * 1. 校验 showId 参数有效性
     * 2. 失效演出详情与票种列表缓存（本地 Caffeine + Redis + 即时/延时广播）
     *
     * @param event     订单状态变更事件
     * @param eventType 事件类型的中文描述
     */
    private void handleCacheInvalidate(OrderStatusChangeEvent event, String eventType) {
        try {
            Long showId = event.getShowId();
            String orderId = event.getOrderId();

            if (showId == null || showId <= 0) {
                log.warn("[缓存失效-跳过] {}事件缺少有效showId，orderId:{}", eventType, orderId);
                return;
            }

            log.info("[缓存失效-开始] 事件类型:{}, orderId:{}, showId:{}", eventType, orderId, showId);

            showCacheInvalidator.invalidateAllNow(showId);

            log.info("[缓存失效-完成] 事件类型:{}, orderId:{}, showId:{}", eventType, orderId, showId);
        } catch (Exception e) {
            log.error("[缓存失效-异常] 事件类型:{}, orderId:{}, error:{}", eventType, event.getOrderId(), e.getMessage(), e);
        }
    }
}
