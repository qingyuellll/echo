package com.echo.unit.service.security.seckill;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.echo.entity.PreOrder;
import com.echo.entity.SeckillTicket;
import com.echo.entity.TicketOrder;
import com.echo.mapper.PreOrderMapper;
import com.echo.mapper.SeckillTicketMapper;
import com.echo.mapper.TicketOrderMapper;
import com.echo.service.impl.SeckillTicketServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SeckillTicketServiceImpl - 库存与已购集合快照重建")
class SeckillTicketRebuildTest {

    @Mock
    private SeckillTicketMapper seckillTicketMapper;

    @Mock
    private PreOrderMapper preOrderMapper;

    @Mock
    private TicketOrderMapper ticketOrderMapper;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private DefaultRedisScript<Long> seckillRebuildScript;

    private SeckillTicketServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SeckillTicketServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", seckillTicketMapper);
        ReflectionTestUtils.setField(service, "preOrderMapper", preOrderMapper);
        ReflectionTestUtils.setField(service, "ticketOrderMapper", ticketOrderMapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "seckillRebuildScript", seckillRebuildScript);

        SeckillTicket ticket = new SeckillTicket();
        ticket.setTicketId(100L);
        ticket.setStock(10);
        lenient().when(seckillTicketMapper.selectOne(any(Wrapper.class))).thenReturn(ticket);
    }

    @Test
    @DisplayName("两个Key均缺失：库存扣除在途预订单，已购集合写入有效订单用户与在途用户")
    void rebuildsBothKeysFromSnapshot() {
        when(stringRedisTemplate.hasKey("seckill:stock:100")).thenReturn(false);
        when(stringRedisTemplate.hasKey("seckill:order:100")).thenReturn(false);

        PreOrder reserved = new PreOrder();
        reserved.setUserId(7L);
        reserved.setQuantity(2);
        when(preOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(reserved));

        TicketOrder paidOrder = new TicketOrder();
        paidOrder.setUserId(8L);
        when(ticketOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(paidOrder));
        service.preloadSeckillStock(100L);

        verify(stringRedisTemplate).execute(
                eq(seckillRebuildScript),
                eq(List.of("seckill:stock:100", "seckill:order:100")),
                eq("8"),
                eq(String.valueOf(TimeUnit.HOURS.toSeconds(48L))),
                eq("7"),
                eq("8"));
    }

    @Test
    @DisplayName("两个Key均存在：只续期TTL，保留当前Redis库存与购买记录")
    void renewsTtlWhenBothKeysExist() {
        when(stringRedisTemplate.hasKey("seckill:stock:100")).thenReturn(true);
        when(stringRedisTemplate.hasKey("seckill:order:100")).thenReturn(true);

        service.preloadSeckillStock(100L);

        verify(stringRedisTemplate).expire("seckill:stock:100", 48L, TimeUnit.HOURS);
        verify(stringRedisTemplate).expire("seckill:order:100", 48L, TimeUnit.HOURS);
        verify(preOrderMapper, never()).selectList(any(Wrapper.class));
        verify(ticketOrderMapper, never()).selectList(any(Wrapper.class));
        verify(stringRedisTemplate, never()).execute(eq(seckillRebuildScript), any(List.class), any(Object[].class));
    }

    @Test
    @DisplayName("库存Key存在而已购集合Key缺失：补建已购集合并保留库存现值")
    void rebuildsMissingOrderSetOnly() {
        when(stringRedisTemplate.hasKey("seckill:stock:100")).thenReturn(true);
        when(stringRedisTemplate.hasKey("seckill:order:100")).thenReturn(false);
        when(preOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        TicketOrder paidOrder = new TicketOrder();
        paidOrder.setUserId(9L);
        when(ticketOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(paidOrder));
        service.preloadSeckillStock(100L);

        verify(stringRedisTemplate).execute(
                eq(seckillRebuildScript),
                eq(List.of("seckill:stock:100", "seckill:order:100")),
                eq("10"),
                eq(String.valueOf(TimeUnit.HOURS.toSeconds(48L))),
                eq("9"));
    }
}
