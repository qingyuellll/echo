package com.echo.unit.utils;

import com.echo.utils.CacheClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CacheClient 互斥锁行为测试：验证 Redisson RLock 的等待、归属释放与异常路径
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CacheClient - Redisson 互斥锁缓存重建")
class CacheClientMutexLockTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock rLock;

    private CacheClient cacheClient;

    @BeforeEach
    void setUp() {
        cacheClient = new CacheClient(stringRedisTemplate, redissonClient);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    @DisplayName("缓存命中：直接返回且不获取互斥锁")
    void cacheHitSkipsMutexLock() throws InterruptedException {
        when(valueOperations.get("cache:show:1")).thenReturn("{\"id\":1}");

        String result = cacheClient.queryWithMutex(
                "cache:show:", 1L, String.class, id -> "db", 30L, 5L, TimeUnit.MINUTES);

        assertEquals("{\"id\":1}", result);
        verifyNoInteractions(redissonClient);
    }

    @Test
    @DisplayName("获取锁成功：回源DB、写缓存并释放当前线程持有的锁")
    void acquiredLockLoadsDbAndReleasesLock() throws InterruptedException {
        when(valueOperations.get("cache:show:2")).thenReturn(null);
        when(redissonClient.getLock("lock:show:2")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);

        String result = cacheClient.queryWithMutex(
                "cache:show:", 2L, String.class, id -> "{\"id\":2}", 30L, 5L, TimeUnit.MINUTES);

        assertEquals("{\"id\":2}", result);
        verify(rLock).unlock();
        verify(valueOperations).set(eq("cache:show:2"), eq("{\"id\":2}"), anyLong(), eq(TimeUnit.MINUTES));
    }

    @Test
    @DisplayName("等待锁超时：返回null、跳过DB回源且不调用解锁")
    void waitTimeoutReturnsNullAndSkipsDb() throws InterruptedException {
        when(valueOperations.get("cache:show:3")).thenReturn(null);
        when(redissonClient.getLock("lock:show:3")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenReturn(false);
        Function<Long, String> dbFallback = id -> "db";

        String result = cacheClient.queryWithMutex(
                "cache:show:", 3L, String.class, dbFallback, 30L, 5L, TimeUnit.MINUTES);

        assertNull(result);
        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("持锁期间锁归属丢失：跳过解锁，由归属校验保护新持有者")
    void ownershipLostSkipsUnlock() throws InterruptedException {
        when(valueOperations.get("cache:show:4")).thenReturn(null);
        when(redissonClient.getLock("lock:show:4")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(false);

        String result = cacheClient.queryWithMutex(
                "cache:show:", 4L, String.class, id -> "{\"id\":4}", 30L, 5L, TimeUnit.MINUTES);

        assertEquals("{\"id\":4}", result);
        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("等待锁被中断：向上抛出中断异常并跳过解锁")
    void interruptedWhileWaitingPropagatesInterrupt() throws InterruptedException {
        when(valueOperations.get("cache:show:5")).thenReturn(null);
        when(redissonClient.getLock("lock:show:5")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenThrow(new InterruptedException("interrupted"));

        assertThrows(InterruptedException.class, () ->
                cacheClient.queryWithMutex(
                        "cache:show:", 5L, String.class, id -> "db", 30L, 5L, TimeUnit.MINUTES));

        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("获取锁异常：降级返回null并跳过解锁")
    void lockAcquireExceptionFallsBackToNull() throws InterruptedException {
        when(valueOperations.get("cache:show:7")).thenReturn(null);
        when(redissonClient.getLock("lock:show:7")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenThrow(new RuntimeException("redis error"));

        String result = cacheClient.queryWithMutex(
                "cache:show:", 7L, String.class, id -> "db", 30L, 5L, TimeUnit.MINUTES);

        assertNull(result);
        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("持锁后二次检查命中缓存：直接复用缓存结果，跳过DB回源")
    void doubleCheckAfterLockReusesFilledCache() throws InterruptedException {
        when(valueOperations.get("cache:show:6")).thenReturn(null, "{\"id\":6,\"from\":\"other-thread\"}");
        when(redissonClient.getLock("lock:show:6")).thenReturn(rLock);
        when(rLock.tryLock(20L, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        AtomicInteger dbCalls = new AtomicInteger();

        String result = cacheClient.queryWithMutex(
                "cache:show:", 6L, String.class, id -> {
                    dbCalls.incrementAndGet();
                    return "{\"id\":6,\"from\":\"db\"}";
                }, 30L, 5L, TimeUnit.MINUTES);

        assertNotNull(result);
        assertTrue(result.contains("other-thread"));
        assertEquals(0, dbCalls.get());
        verify(rLock).unlock();
    }
}
