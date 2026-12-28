package com.echo.unit.mq;

import com.echo.component.OrderTimeoutCompensator;
import com.echo.component.ShowCacheInvalidator;
import com.echo.entity.PreOrder;
import com.echo.mq.OrderTimeoutConsumer;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.utils.RedisConstants;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * OrderTimeoutConsumer 单元测试：验证异常分类、重试触发与统一超时取消编排的衔接
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrderTimeoutConsumer - 超时取消重试与幂等")
class OrderTimeoutConsumerTest {

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private ISeatService seatService;

    @Mock
    private OrderTimeoutCompensator orderTimeoutCompensator;

    @Mock
    private ShowCacheInvalidator showCacheInvalidator;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private OrderMetricsService orderMetricsService;

    private OrderTimeoutConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new OrderTimeoutConsumer();
        ReflectionTestUtils.setField(consumer, "preOrderService", preOrderService);
        ReflectionTestUtils.setField(consumer, "seatService", seatService);
        ReflectionTestUtils.setField(consumer, "orderTimeoutCompensator", orderTimeoutCompensator);
        ReflectionTestUtils.setField(consumer, "showCacheInvalidator", showCacheInvalidator);
        ReflectionTestUtils.setField(consumer, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(consumer, "orderMetricsService", orderMetricsService);
    }

    @Test
    @DisplayName("消息体非法：确认消费成功并记录失败指标")
    void malformedPayloadIsAcknowledged() {
        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{bad-json")));

        verifyNoInteractions(preOrderService, orderTimeoutCompensator);
        verify(orderMetricsService).recordOrderTimeoutFail(eq("unknown"), anyString(), anyLong());
    }

    @Test
    @DisplayName("缺少tempId与orderId：确认消费成功")
    void missingIdentifiersIsAcknowledged() {
        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{\"userId\":1}")));

        verifyNoInteractions(preOrderService, orderTimeoutCompensator);
        verify(orderMetricsService).recordOrderTimeoutFail(eq("unknown"), contains("tempId"), anyLong());
    }

    @Test
    @DisplayName("数据库瞬时异常：抛出异常触发MQ重试")
    void transientDbFailureIsRethrown() {
        when(preOrderService.getById("TEMP_1"))
                .thenThrow(new DataAccessResourceFailureException("db timeout"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_1\",\"orderId\":\"TEMP_1\"}")));

        assertTrue(ex.getCause() instanceof DataAccessResourceFailureException);
        verify(orderMetricsService).recordOrderTimeoutFail(eq("TEMP_1"), anyString(), anyLong());
    }

    @Test
    @DisplayName("超时取消成功：统一编排组件执行后清理座位锁与缓存")
    void timeoutCancellationRunsUnifiedOrchestration() {
        PreOrder preOrder = pendingPreOrder("TEMP_2", 10L, 20L, 2);
        when(preOrderService.getById("TEMP_2")).thenReturn(preOrder);
        when(orderTimeoutCompensator.cancelExpiredPreOrder(preOrder)).thenReturn(List.of(101L));

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_2\",\"orderId\":\"TEMP_2\",\"userId\":7,\"ticketId\":10}"));

        verify(orderTimeoutCompensator).cancelExpiredPreOrder(preOrder);
        verify(seatService).releaseSeatLockIfOwned(10L, 101L, 7L);
        verify(stringRedisTemplate).delete(RedisConstants.PENDING_PRE_ORDER + "TEMP_2");
        verify(showCacheInvalidator).invalidateAllNow(20L);
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_2"), eq("成功"), anyLong());
    }

    @Test
    @DisplayName("取消处理中状态(5)：编排组件续做完成，消费成功")
    void cancellingStatusResumesRemainingSteps() {
        PreOrder preOrder = pendingPreOrder("TEMP_8", 15L, 25L, 1);
        preOrder.setStatus(5);
        when(preOrderService.getById("TEMP_8")).thenReturn(preOrder);
        when(orderTimeoutCompensator.cancelExpiredPreOrder(preOrder)).thenReturn(List.of());

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_8\"}"));

        verify(orderTimeoutCompensator).cancelExpiredPreOrder(preOrder);
        verify(showCacheInvalidator).invalidateAllNow(25L);
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_8"), eq("成功"), anyLong());
    }

    @Test
    @DisplayName("编排组件幂等拦截：确认消费成功并跳过提交后清理")
    void compensationReturnsNullIsAcknowledged() {
        PreOrder preOrder = pendingPreOrder("TEMP_5", 13L, 23L, 1);
        when(preOrderService.getById("TEMP_5")).thenReturn(preOrder);
        when(orderTimeoutCompensator.cancelExpiredPreOrder(preOrder)).thenReturn(null);

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_5\"}"));

        verify(orderTimeoutCompensator).cancelExpiredPreOrder(preOrder);
        verify(showCacheInvalidator, never()).invalidateAllNow(anyLong());
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_5"), eq("幂等拦截"), anyLong());
    }

    @Test
    @DisplayName("编排组件补偿失败：抛出异常触发重试")
    void compensationFailureIsRethrown() {
        PreOrder preOrder = pendingPreOrder("TEMP_6", 14L, 24L, 1);
        when(preOrderService.getById("TEMP_6")).thenReturn(preOrder);
        when(orderTimeoutCompensator.cancelExpiredPreOrder(preOrder))
                .thenThrow(new IllegalStateException("普通票库存恢复失败"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_6\"}")));

        assertTrue(ex.getCause() instanceof IllegalStateException);
        verify(orderMetricsService).recordOrderTimeoutFail(eq("TEMP_6"), contains("库存恢复失败"), anyLong());
    }

    @Test
    @DisplayName("非法参数异常：确认消费成功，不触发重试")
    void illegalArgumentIsAcknowledged() {
        when(preOrderService.getById("TEMP_7")).thenThrow(new IllegalArgumentException("bad param"));

        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_7\"}")));

        verify(orderMetricsService).recordOrderTimeoutFail(eq("TEMP_7"), anyString(), anyLong());
    }

    @Test
    @DisplayName("延迟消息早于预订单过期时间到达：暂不取消，交由兜底调度稍后处理")
    void earlyDelayMessageBeforeExpireTimeIsNotCancelled() {
        PreOrder preOrder = pendingPreOrder("TEMP_EARLY", 10L, 25L, 1);
        preOrder.setExpireTime(java.time.LocalDateTime.now().plusMinutes(4));
        when(preOrderService.getById("TEMP_EARLY")).thenReturn(preOrder);

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_EARLY\"}"));

        verify(orderTimeoutCompensator, never()).cancelExpiredPreOrder(any());
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_EARLY"), eq("订单不存在或已处理"), anyLong());
    }

    private PreOrder pendingPreOrder(String tempId, Long ticketId, Long showId, Integer quantity) {
        PreOrder preOrder = new PreOrder();
        preOrder.setTempId(tempId);
        preOrder.setUserId(7L);
        preOrder.setTicketId(ticketId);
        preOrder.setShowId(showId);
        preOrder.setQuantity(quantity);
        preOrder.setStatus(0);
        return preOrder;
    }

    private MessageExt rawMessage(String body) {
        MessageExt message = new MessageExt();
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        return message;
    }
}
