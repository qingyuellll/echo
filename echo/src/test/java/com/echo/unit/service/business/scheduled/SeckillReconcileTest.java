package com.echo.unit.service.business.scheduled;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.echo.entity.PreOrder;
import com.echo.entity.SeckillTicket;
import com.echo.entity.TicketOrder;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeckillTicketService;
import com.echo.service.ITicketOrderService;
import com.echo.task.PreOrderTimeoutScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PreOrderTimeoutScheduler - 秒杀对账按最小年龄与批量回查")
class SeckillReconcileTest {

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock rLock;

    @Mock
    private ISeckillTicketService seckillTicketService;

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private ITicketOrderService ticketOrderService;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ZSetOperations<String, String> zSetOperations;

    @Mock
    private OrderMetricsService orderMetricsService;

    @Mock
    private DefaultRedisScript<Long> seckillOrphanReclaimScript;

    private PreOrderTimeoutScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        scheduler = new PreOrderTimeoutScheduler();
        ReflectionTestUtils.setField(scheduler, "redissonClient", redissonClient);
        ReflectionTestUtils.setField(scheduler, "seckillTicketService", seckillTicketService);
        ReflectionTestUtils.setField(scheduler, "preOrderService", preOrderService);
        ReflectionTestUtils.setField(scheduler, "ticketOrderService", ticketOrderService);
        ReflectionTestUtils.setField(scheduler, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(scheduler, "orderMetricsService", orderMetricsService);
        ReflectionTestUtils.setField(scheduler, "seckillOrphanReclaimScript", seckillOrphanReclaimScript);

        lenient().when(redissonClient.getLock(any())).thenReturn(rLock);
        lenient().when(rLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
        lenient().when(rLock.isHeldByCurrentThread()).thenReturn(true);
        lenient().when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOperations);

        SeckillTicket ticket = new SeckillTicket();
        ticket.setTicketId(100L);
        lenient().when(seckillTicketService.list()).thenReturn(List.of(ticket));
    }

    @Test
    @DisplayName("仅扫描早于最小年龄阈值的在途成员：最近扣减记录不进入MySQL回查")
    void recentMembersAreSkippedByAgeWindow() {
        when(zSetOperations.rangeByScore(eq("seckill:pending:100"), eq(0d), anyDouble(), eq(0L), eq(200L)))
                .thenReturn(Set.of());

        scheduler.reconcileSeckillRedisOrphans();

        verify(preOrderService, never()).list(any(QueryWrapper.class));
        verify(ticketOrderService, never()).list(any(QueryWrapper.class));
        verify(stringRedisTemplate, never()).execute(eq(seckillOrphanReclaimScript), anyList(), any(), any());
    }

    @Test
    @DisplayName("批次内两个候选只发起两条批量SQL，已落库成员从在途集合清理")
    void batchQueriesAndCleansSettledMembers() {
        when(zSetOperations.rangeByScore(eq("seckill:pending:100"), eq(0d), anyDouble(), eq(0L), eq(200L)))
                .thenReturn(new LinkedHashSet<>(List.of("7", "8")));
        PreOrder preOrder = new PreOrder();
        preOrder.setUserId(7L);
        TicketOrder ticketOrder = new TicketOrder();
        ticketOrder.setUserId(8L);
        when(preOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(preOrder));
        when(ticketOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(ticketOrder));

        scheduler.reconcileSeckillRedisOrphans();

        verify(preOrderService, times(1)).list(any(QueryWrapper.class));
        verify(ticketOrderService, times(1)).list(any(QueryWrapper.class));
        verify(zSetOperations).remove(eq("seckill:pending:100"), eq("7"), eq("8"));
        verify(stringRedisTemplate, never()).execute(eq(seckillOrphanReclaimScript), anyList(), any(), any());
    }

    @Test
    @DisplayName("确认孤儿：调用幂等回收脚本并统计回滚成功")
    void agedOrphanIsReclaimedByAtomicScript() {
        when(zSetOperations.rangeByScore(eq("seckill:pending:100"), eq(0d), anyDouble(), eq(0L), eq(200L)))
                .thenReturn(Set.of("9"));
        when(preOrderService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(ticketOrderService.list(any(QueryWrapper.class))).thenReturn(List.of());
        when(stringRedisTemplate.execute(eq(seckillOrphanReclaimScript), anyList(), eq("9"), eq("1")))
                .thenReturn(0L);

        scheduler.reconcileSeckillRedisOrphans();

        verify(stringRedisTemplate).execute(
                eq(seckillOrphanReclaimScript),
                eq(List.of("seckill:stock:100", "seckill:order:100", "seckill:pending:100")),
                eq("9"), eq("1"));
    }
}
