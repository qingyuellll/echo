package com.echo.unit.mq;

import com.echo.component.OrderTimeoutCompensator;
import com.echo.component.ShowCacheInvalidator;
import com.echo.entity.PreOrder;
import com.echo.entity.Ticket;
import com.echo.mq.OrderTimeoutConsumer;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ITicketService;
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
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * OrderTimeoutConsumer 单元测试：验证异常分类、重试触发与幂等补偿衔接
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrderTimeoutConsumer - 超时取消重试与幂等")
class OrderTimeoutConsumerTest {

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private ISeatService seatService;

    @Mock
    private ITicketService ticketService;

    @Mock
    private OrderTimeoutCompensator orderTimeoutCompensator;

    @Mock
    private ShowCacheInvalidator showCacheInvalidator;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private DefaultRedisScript<Long> seckillRollbackIdempotentScript;

    @Mock
    private OrderMetricsService orderMetricsService;

    private OrderTimeoutConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new OrderTimeoutConsumer();
        ReflectionTestUtils.setField(consumer, "preOrderService", preOrderService);
        ReflectionTestUtils.setField(consumer, "seatService", seatService);
        ReflectionTestUtils.setField(consumer, "ticketService", ticketService);
        ReflectionTestUtils.setField(consumer, "orderTimeoutCompensator", orderTimeoutCompensator);
        ReflectionTestUtils.setField(consumer, "showCacheInvalidator", showCacheInvalidator);
        ReflectionTestUtils.setField(consumer, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(consumer, "seckillRollbackIdempotentScript", seckillRollbackIdempotentScript);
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
    @DisplayName("普通票超时：跳过Redis回滚，事务补偿成功后清理座位锁与缓存")
    void normalTicketTimeoutRunsTransactionalCompensation() {
        PreOrder preOrder = pendingPreOrder("TEMP_2", 10L, 20L, 2);
        Ticket ticket = new Ticket();
        ticket.setId(10L);
        ticket.setType(0);
        when(preOrderService.getById("TEMP_2")).thenReturn(preOrder);
        when(ticketService.getById(10L)).thenReturn(ticket);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenReturn(OrderTimeoutCompensator.BeginResult.claimed(List.of(101L)));

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_2\",\"orderId\":\"TEMP_2\",\"userId\":7,\"ticketId\":10}"));

        verify(orderTimeoutCompensator).completeCancel("TEMP_2");
        verify(seatService).releaseSeatLockIfOwned(10L, 101L, 7L);
        verify(stringRedisTemplate).delete(RedisConstants.PENDING_PRE_ORDER + "TEMP_2");
        verify(showCacheInvalidator).invalidateAllNow(20L);
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_2"), eq("成功"), anyLong());
    }

    @Test
    @DisplayName("秒杀票超时：Redis幂等回滚返回0后继续事务补偿")
    void seckillTicketRollsBackRedisThenCompensates() {
        PreOrder preOrder = pendingPreOrder("TEMP_3", 11L, 21L, 1);
        Ticket ticket = new Ticket();
        ticket.setId(11L);
        ticket.setType(1);
        when(preOrderService.getById("TEMP_3")).thenReturn(preOrder);
        when(ticketService.getById(11L)).thenReturn(ticket);
        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_STOCK_KEY + 11L)).thenReturn(true);
        when(stringRedisTemplate.execute(eq(seckillRollbackIdempotentScript), anyList(),
                eq("7"), eq("1"))).thenReturn(0L);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenReturn(OrderTimeoutCompensator.BeginResult.claimed(List.of()));

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_3\"}"));

        verify(stringRedisTemplate).execute(eq(seckillRollbackIdempotentScript), anyList(), eq("7"), eq("1"));
        verify(orderTimeoutCompensator).beginCancel(preOrder);
        verify(orderTimeoutCompensator).completeCancel("TEMP_3");
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_3"), eq("成功"), anyLong());
    }

    @Test
    @DisplayName("秒杀票重试：Lua返回幂等命中1时继续完成事务补偿")
    void seckillRetryIdempotentHitContinuesToCompensation() {
        PreOrder preOrder = pendingPreOrder("TEMP_4", 12L, 22L, 1);
        Ticket ticket = new Ticket();
        ticket.setId(12L);
        ticket.setType(1);
        when(preOrderService.getById("TEMP_4")).thenReturn(preOrder);
        when(ticketService.getById(12L)).thenReturn(ticket);
        when(stringRedisTemplate.hasKey(RedisConstants.SECKILL_STOCK_KEY + 12L)).thenReturn(true);
        when(stringRedisTemplate.execute(eq(seckillRollbackIdempotentScript), anyList(),
                eq("7"), eq("1"))).thenReturn(1L);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenReturn(OrderTimeoutCompensator.BeginResult.claimed(List.of()));

        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_4\"}")));

        verify(orderTimeoutCompensator).beginCancel(preOrder);
        verify(orderTimeoutCompensator).completeCancel("TEMP_4");
    }

    @Test
    @DisplayName("事务组件幂等拦截：确认消费成功并跳过提交后清理")
    void compensationReturnsNullIsAcknowledged() {
        PreOrder preOrder = pendingPreOrder("TEMP_5", 13L, 23L, 1);
        when(preOrderService.getById("TEMP_5")).thenReturn(preOrder);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenReturn(OrderTimeoutCompensator.BeginResult.done());

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_5\"}"));

        verify(orderTimeoutCompensator, never()).completeCancel(anyString());
        verify(showCacheInvalidator, never()).invalidateAllNow(anyLong());
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_5"), eq("幂等拦截"), anyLong());
    }

    @Test
    @DisplayName("事务组件补偿失败：抛出异常触发重试")
    void compensationFailureIsRethrown() {
        PreOrder preOrder = pendingPreOrder("TEMP_6", 14L, 24L, 1);
        when(preOrderService.getById("TEMP_6")).thenReturn(preOrder);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenThrow(new IllegalStateException("普通票库存恢复失败"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_6\"}")));

        assertTrue(ex.getCause() instanceof IllegalStateException);
        verify(orderMetricsService).recordOrderTimeoutFail(eq("TEMP_6"), contains("库存恢复失败"), anyLong());
    }

    @Test
    @DisplayName("取消处理中状态重试：续做Redis回滚与删行，跳过已完成的资源归还")
    void cancellingStatusResumesRemainingSteps() {
        PreOrder preOrder = pendingPreOrder("TEMP_8", 15L, 25L, 1);
        preOrder.setStatus(5);
        Ticket ticket = new Ticket();
        ticket.setId(15L);
        ticket.setType(0);
        when(preOrderService.getById("TEMP_8")).thenReturn(preOrder);
        when(ticketService.getById(15L)).thenReturn(ticket);
        when(orderTimeoutCompensator.beginCancel(preOrder))
                .thenReturn(OrderTimeoutCompensator.BeginResult.resume());

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_8\"}"));

        verify(orderTimeoutCompensator).completeCancel("TEMP_8");
        verify(showCacheInvalidator).invalidateAllNow(25L);
        verify(orderMetricsService).recordOrderTimeoutSuccess(eq("TEMP_8"), eq("成功"), anyLong());
    }

    @Test
    @DisplayName("非法参数异常：确认消费成功，不触发重试")
    void illegalArgumentIsAcknowledged() {
        when(preOrderService.getById("TEMP_7")).thenThrow(new IllegalArgumentException("bad param"));

        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_7\"}")));

        verify(orderMetricsService).recordOrderTimeoutFail(eq("TEMP_7"), anyString(), anyLong());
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
        message.setMsgId("timeout-msg");
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        return message;
    }
}
