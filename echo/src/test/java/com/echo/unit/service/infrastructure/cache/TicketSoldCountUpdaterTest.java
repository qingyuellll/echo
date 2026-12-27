package com.echo.unit.service.infrastructure.cache;

import com.echo.component.ShowCacheInvalidator;
import com.echo.event.OrderStatusChangeEvent;
import com.echo.event.listener.TicketSoldCountUpdater;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * TicketSoldCountUpdater 单元测试：验证事务提交后监听与缓存失效委托
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TicketSoldCountUpdater - 订单事件后缓存失效")
class TicketSoldCountUpdaterTest {

    @Mock
    private ShowCacheInvalidator showCacheInvalidator;

    @Test
    @DisplayName("监听注解：事务提交后执行并支持无事务回退")
    void listensAfterCommitWithFallback() throws NoSuchMethodException {
        Method method = TicketSoldCountUpdater.class
                .getMethod("onOrderStatusChange", OrderStatusChangeEvent.class);
        TransactionalEventListener annotation = method.getAnnotation(TransactionalEventListener.class);

        assertEquals(TransactionPhase.AFTER_COMMIT, annotation.phase());
        assertTrue(annotation.fallbackExecution());
    }

    @Test
    @DisplayName("携带 showId 的事件：失效演出详情与票种列表缓存")
    void invalidateShowAndTicketCachesWhenShowIdPresent() {
        TicketSoldCountUpdater updater = new TicketSoldCountUpdater(showCacheInvalidator);
        OrderStatusChangeEvent event = OrderStatusChangeEvent.payEvent(
                "ORDER-1", 1L, 2L, 3L, 0, com.echo.dto.OrderStatusDTO.PAID(), "支付成功");

        updater.onOrderStatusChange(event);

        verify(showCacheInvalidator).invalidateAllNow(3L);
    }

    @Test
    @DisplayName("缺少 showId 的事件：跳过缓存失效")
    void skipWhenShowIdMissing() {
        TicketSoldCountUpdater updater = new TicketSoldCountUpdater(showCacheInvalidator);
        OrderStatusChangeEvent event = OrderStatusChangeEvent.builder()
                .eventId("EVT-1")
                .orderId("ORDER-2")
                .eventType(OrderStatusChangeEvent.EVENT_CANCEL)
                .build();

        updater.onOrderStatusChange(event);

        verifyNoInteractions(showCacheInvalidator);
    }
}
