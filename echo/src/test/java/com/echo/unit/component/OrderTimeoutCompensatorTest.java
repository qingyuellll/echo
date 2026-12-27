package com.echo.unit.component;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.echo.component.OrderTimeoutCompensator;
import com.echo.entity.PreOrder;
import com.echo.entity.Seat;
import com.echo.entity.Ticket;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ITicketOrderService;
import com.echo.service.ITicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OrderTimeoutCompensator 单元测试：验证两阶段幂等补偿
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrderTimeoutCompensator - 两阶段幂等补偿")
@SuppressWarnings("unchecked")
class OrderTimeoutCompensatorTest {

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private ITicketService ticketService;

    @Mock
    private ITicketOrderService ticketOrderService;

    @Mock
    private ISeatService seatService;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private TransactionStatus transactionStatus;

    private OrderTimeoutCompensator compensator;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        compensator = new OrderTimeoutCompensator(
                preOrderService, ticketService, ticketOrderService, seatService, transactionManager);
        compensator.initTransactionTemplate();
    }

    @Test
    @DisplayName("已取消且行不存在：返回done，不归还资源")
    void alreadyHandledReturnsDone() {
        PreOrder preOrder = preOrder("TEMP_A", 10L, 2);
        UpdateChainWrapper<PreOrder> updateChain = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        when(preOrderService.update()).thenReturn(updateChain);
        when(updateChain.update()).thenReturn(false);
        when(preOrderService.getById("TEMP_A")).thenReturn(null);

        OrderTimeoutCompensator.BeginResult result = compensator.beginCancel(preOrder);

        assertFalse(result.proceed());
        verify(ticketOrderService, never()).restoreStockForExpiredOrder(any(), any());
        verify(transactionManager).commit(transactionStatus);
    }

    @Test
    @DisplayName("状态5续做：返回resume，跳过已完成资源归还")
    void cancellingStatusReturnsResume() {
        PreOrder preOrder = preOrder("TEMP_B", 10L, 2);
        PreOrder latest = preOrder("TEMP_B", 10L, 2);
        latest.setStatus(5);
        UpdateChainWrapper<PreOrder> updateChain = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        when(preOrderService.update()).thenReturn(updateChain);
        when(updateChain.update()).thenReturn(false);
        when(preOrderService.getById("TEMP_B")).thenReturn(latest);

        OrderTimeoutCompensator.BeginResult result = compensator.beginCancel(preOrder);

        assertTrue(result.proceed());
        assertTrue(result.releasedSeatIds().isEmpty());
        verify(ticketOrderService, never()).restoreStockForExpiredOrder(any(), any());
        verify(seatService, never()).list(any(QueryWrapper.class));
    }

    @Test
    @DisplayName("普通票首次抢占：0→5并恢复MySQL库存")
    void normalTicketClaimsAndRestoresStock() {
        PreOrder preOrder = preOrder("TEMP_C", 10L, 2);
        Ticket ticket = new Ticket();
        ticket.setId(10L);
        ticket.setType(0);
        UpdateChainWrapper<PreOrder> updateChain = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        when(preOrderService.update()).thenReturn(updateChain);
        when(updateChain.update()).thenReturn(true);
        when(ticketService.getById(10L)).thenReturn(ticket);
        when(ticketOrderService.restoreStockForExpiredOrder(10L, 2)).thenReturn(true);
        when(seatService.list(any(QueryWrapper.class))).thenReturn(List.of());

        OrderTimeoutCompensator.BeginResult result = compensator.beginCancel(preOrder);

        assertTrue(result.proceed());
        assertTrue(result.releasedSeatIds().isEmpty());
        verify(ticketOrderService).restoreStockForExpiredOrder(10L, 2);
        verify(preOrderService, never()).removeById(anyString());
        verify(transactionManager).commit(transactionStatus);
    }

    @Test
    @DisplayName("秒杀票首次抢占：跳过MySQL库存恢复并释放座位")
    void seckillTicketReleasesSeats() {
        PreOrder preOrder = preOrder("TEMP_D", 11L, 1);
        Ticket ticket = new Ticket();
        ticket.setId(11L);
        ticket.setType(1);
        Seat seat = new Seat();
        seat.setId(101L);
        UpdateChainWrapper<PreOrder> preUpdate = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        UpdateChainWrapper<Seat> seatUpdate = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        when(preOrderService.update()).thenReturn(preUpdate);
        when(preUpdate.update()).thenReturn(true);
        when(ticketService.getById(11L)).thenReturn(ticket);
        when(seatService.list(any(QueryWrapper.class))).thenReturn(List.of(seat));
        when(seatService.update()).thenReturn(seatUpdate);
        when(seatUpdate.update()).thenReturn(true);

        OrderTimeoutCompensator.BeginResult result = compensator.beginCancel(preOrder);

        assertTrue(result.proceed());
        assertEquals(List.of(101L), result.releasedSeatIds());
        verify(ticketOrderService, never()).restoreStockForExpiredOrder(any(), any());
        verify(transactionManager).commit(transactionStatus);
    }

    @Test
    @DisplayName("普通票库存恢复失败：抛出异常并回滚事务")
    void stockRestoreFailureRollsBack() {
        PreOrder preOrder = preOrder("TEMP_E", 12L, 1);
        Ticket ticket = new Ticket();
        ticket.setId(12L);
        ticket.setType(0);
        UpdateChainWrapper<PreOrder> updateChain = mock(UpdateChainWrapper.class, Answers.RETURNS_SELF);
        when(preOrderService.update()).thenReturn(updateChain);
        when(updateChain.update()).thenReturn(true);
        when(ticketService.getById(12L)).thenReturn(ticket);
        when(ticketOrderService.restoreStockForExpiredOrder(12L, 1)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> compensator.beginCancel(preOrder));

        verify(transactionManager).rollback(transactionStatus);
    }

    @Test
    @DisplayName("收尾删除：行存在则删除")
    void completeCancelDeletesRow() {
        when(preOrderService.removeById("TEMP_F")).thenReturn(true);

        compensator.completeCancel("TEMP_F");

        verify(preOrderService).removeById("TEMP_F");
    }

    @Test
    @DisplayName("收尾删除：行已不存在按幂等完成")
    void completeCancelIsIdempotentWhenRowGone() {
        when(preOrderService.removeById("TEMP_G")).thenReturn(false);
        when(preOrderService.getById("TEMP_G")).thenReturn(null);

        compensator.completeCancel("TEMP_G");

        verify(preOrderService).removeById("TEMP_G");
    }

    @Test
    @DisplayName("收尾删除：删除返回false且行仍存在时抛出异常触发重试")
    void completeCancelThrowsWhenRowRemains() {
        PreOrder remaining = preOrder("TEMP_H", 13L, 1);
        remaining.setStatus(5);
        when(preOrderService.removeById("TEMP_H")).thenReturn(false);
        when(preOrderService.getById("TEMP_H")).thenReturn(remaining);

        assertThrows(IllegalStateException.class, () -> compensator.completeCancel("TEMP_H"));
    }

    private PreOrder preOrder(String tempId, Long ticketId, Integer quantity) {
        PreOrder preOrder = new PreOrder();
        preOrder.setTempId(tempId);
        preOrder.setUserId(7L);
        preOrder.setTicketId(ticketId);
        preOrder.setQuantity(quantity);
        preOrder.setStatus(0);
        return preOrder;
    }
}
