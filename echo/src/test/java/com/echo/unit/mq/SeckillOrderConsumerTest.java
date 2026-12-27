package com.echo.unit.mq;

import com.echo.entity.PreOrder;
import com.echo.mq.SeckillOrderConsumer;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * SeckillOrderConsumer 单元测试：验证可重试异常抛出与不可重试异常确认消费
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SeckillOrderConsumer - 异常分类与重试策略")
class SeckillOrderConsumerTest {

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private OrderMetricsService orderMetricsService;

    private SeckillOrderConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new SeckillOrderConsumer();
        ReflectionTestUtils.setField(consumer, "preOrderService", preOrderService);
        ReflectionTestUtils.setField(consumer, "orderMetricsService", orderMetricsService);
    }

    @Test
    @DisplayName("数据库瞬时异常：重新抛出触发MQ重试并记录失败指标")
    void transientDbFailureIsRethrownForRetry() {
        when(preOrderService.getById("TEMP_1"))
                .thenThrow(new DataAccessResourceFailureException("db timeout"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_1\",\"userId\":1,\"ticketId\":2}")));

        assertTrue(ex.getCause() instanceof DataAccessResourceFailureException);
        verify(orderMetricsService).recordSeckillOrderFail(eq("TEMP_1"), anyString(), anyLong());
        verify(orderMetricsService, never()).recordSeckillOrderSuccess(anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("非法参数异常：确认消费成功，不触发重试")
    void illegalArgumentIsAcknowledged() {
        when(preOrderService.getById("TEMP_2")).thenThrow(new IllegalArgumentException("bad param"));

        assertDoesNotThrow(() ->
                consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_2\",\"userId\":1,\"ticketId\":2}")));

        verify(orderMetricsService).recordSeckillOrderFail(eq("TEMP_2"), anyString(), anyLong());
    }

    @Test
    @DisplayName("消息体非JSON：确认消费成功，跳过数据库查询")
    void malformedPayloadIsAcknowledged() {
        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{not-json")));

        verifyNoInteractions(preOrderService);
        verify(orderMetricsService).recordSeckillOrderFail(eq("unknown"), anyString(), anyLong());
    }

    @Test
    @DisplayName("缺少tempId：确认消费成功，跳过数据库查询")
    void missingTempIdIsAcknowledged() {
        assertDoesNotThrow(() -> consumer.onMessage(rawMessage("{\"userId\":1,\"ticketId\":2}")));

        verifyNoInteractions(preOrderService);
        verify(orderMetricsService).recordSeckillOrderFail(eq("unknown"), contains("tempId"), anyLong());
    }

    @Test
    @DisplayName("空消息或空消息体：确认消费成功")
    void nullMessageIsAcknowledged() {
        assertDoesNotThrow(() -> consumer.onMessage(null));
        assertDoesNotThrow(() -> consumer.onMessage(new MessageExt()));

        verifyNoInteractions(preOrderService);
    }

    @Test
    @DisplayName("有效预订单：确认成功并记录成功指标")
    void validPreOrderRecordsSuccess() {
        PreOrder preOrder = new PreOrder();
        preOrder.setTempId("TEMP_3");
        preOrder.setUserId(1L);
        preOrder.setTicketId(2L);
        preOrder.setQuantity(1);
        preOrder.setStatus(0);
        when(preOrderService.getById("TEMP_3")).thenReturn(preOrder);

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_3\",\"userId\":1,\"ticketId\":2}"));

        verify(orderMetricsService).recordSeckillOrderSuccess(eq("TEMP_3"), eq("确认有效"), anyLong());
    }

    @Test
    @DisplayName("预订单不存在：确认消费成功")
    void missingPreOrderIsAcknowledged() {
        when(preOrderService.getById("TEMP_4")).thenReturn(null);

        consumer.onMessage(rawMessage("{\"tempId\":\"TEMP_4\",\"userId\":1,\"ticketId\":2}"));

        verify(orderMetricsService).recordSeckillOrderSuccess(eq("TEMP_4"), anyString(), anyLong());
    }

    private MessageExt rawMessage(String body) {
        MessageExt message = new MessageExt();
        message.setMsgId("msg-1");
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        return message;
    }
}
