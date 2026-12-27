package com.echo.unit.utils;

import com.echo.service.impl.SeatServiceImpl;
import com.echo.utils.SeatLockUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 座位锁归属校验与按用户原子释放测试
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SeatLockUtils + SeatServiceImpl - 座位锁归属释放")
class SeatLockOwnershipTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private DefaultRedisScript<Long> unlockSimpleScript;

    private SeatServiceImpl seatService;

    @BeforeEach
    void setUp() {
        seatService = new SeatServiceImpl();
        ReflectionTestUtils.setField(seatService, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(seatService, "unlockSimpleScript", unlockSimpleScript);
    }

    @Test
    @DisplayName("锁值格式：构建Key与生成用户令牌")
    void buildKeyAndToken() {
        assertEquals("lock:seat:10:20", SeatLockUtils.buildKey(10L, 20L));
        String token = SeatLockUtils.newToken(7L);
        assertTrue(token.startsWith("7:"));
        assertTrue(SeatLockUtils.isHeldByUser(token, 7L));
    }

    @Test
    @DisplayName("归属判断：兼容新格式用户前缀与旧格式纯用户ID")
    void holderOwnershipCheck() {
        assertTrue(SeatLockUtils.isHeldByUser("7:abc", 7L));
        assertTrue(SeatLockUtils.isHeldByUser("7", 7L));
        assertFalse(SeatLockUtils.isHeldByUser("70:abc", 7L));
        assertFalse(SeatLockUtils.isHeldByUser("8:abc", 7L));
        assertFalse(SeatLockUtils.isHeldByUser(null, 7L));
        assertFalse(SeatLockUtils.isHeldByUser("7:abc", null));
    }

    @Test
    @DisplayName("按归属用户释放：匹配时以读取到的完整锁值原子删除")
    void releaseWhenOwnedByUser() {
        String key = SeatLockUtils.buildKey(10L, 20L);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(key)).thenReturn("7:token-a");
        when(stringRedisTemplate.execute(eq(unlockSimpleScript),
                eq(Collections.singletonList(key)), eq("7:token-a"))).thenReturn(1L);

        boolean released = seatService.releaseSeatLockIfOwned(10L, 20L, 7L);

        assertTrue(released);
        verify(stringRedisTemplate).execute(eq(unlockSimpleScript),
                eq(Collections.singletonList(key)), eq("7:token-a"));
    }

    @Test
    @DisplayName("按归属用户释放：其他用户持有或锁不存在时跳过删除")
    void skipWhenOwnedByAnotherUser() {
        String key = SeatLockUtils.buildKey(10L, 20L);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(key)).thenReturn("8:token-b");

        boolean released = seatService.releaseSeatLockIfOwned(10L, 20L, 7L);

        assertFalse(released);
        verify(stringRedisTemplate, never()).execute(any(), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("按归属用户释放：比较删除未命中时返回false")
    void returnsFalseWhenCompareAndDeleteMisses() {
        String key = SeatLockUtils.buildKey(10L, 20L);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(key)).thenReturn("7:token-old");
        when(stringRedisTemplate.execute(eq(unlockSimpleScript),
                eq(Collections.singletonList(key)), eq("7:token-old"))).thenReturn(0L);

        boolean released = seatService.releaseSeatLockIfOwned(10L, 20L, 7L);

        assertFalse(released);
    }
}
