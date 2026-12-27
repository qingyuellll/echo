package com.echo.unit.utils;

import com.echo.utils.DistributedLockUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DistributedLockUtils 单元测试：验证锁获取、归属释放与事务后释放
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DistributedLockUtils - Redisson 锁辅助工具")
class DistributedLockUtilsTest {

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock rLock;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(redissonClient.getLock("lock:test")).thenReturn(rLock);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @DisplayName("获取锁成功：返回锁对象")
    void tryLockReturnsLockWhenAcquired() throws InterruptedException {
        when(rLock.tryLock(0, TimeUnit.SECONDS)).thenReturn(true);

        RLock acquired = DistributedLockUtils.tryLock(redissonClient, "lock:test");

        assertSame(rLock, acquired);
    }

    @Test
    @DisplayName("锁被占用：返回null")
    void tryLockReturnsNullWhenOccupied() throws InterruptedException {
        when(rLock.tryLock(0, TimeUnit.SECONDS)).thenReturn(false);

        RLock acquired = DistributedLockUtils.tryLock(redissonClient, "lock:test");

        assertNull(acquired);
    }

    @Test
    @DisplayName("获取锁中断：返回null并恢复中断标记")
    void tryLockRestoresInterruptFlag() throws InterruptedException {
        when(rLock.tryLock(0, TimeUnit.SECONDS)).thenThrow(new InterruptedException("interrupted"));

        RLock acquired = DistributedLockUtils.tryLock(redissonClient, "lock:test");

        assertNull(acquired);
        assertTrue(Thread.currentThread().isInterrupted());
        Thread.interrupted();
    }

    @Test
    @DisplayName("释放锁：仅在当前线程持有时调用unlock")
    void unlockOnlyWhenHeldByCurrentThread() {
        when(rLock.isHeldByCurrentThread()).thenReturn(true);

        DistributedLockUtils.unlock(rLock);

        verify(rLock).unlock();
    }

    @Test
    @DisplayName("归属丢失：跳过unlock保护新持有者")
    void unlockSkippedWhenOwnershipLost() {
        when(rLock.isHeldByCurrentThread()).thenReturn(false);

        DistributedLockUtils.unlock(rLock);

        verify(rLock, never()).unlock();
    }

    @Test
    @DisplayName("事务内加锁：事务完成后再释放")
    void unlockDeferredUntilTransactionCompletion() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);

        DistributedLockUtils.unlockAfterTransaction(rLock);

        verify(rLock, never()).unlock();
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        verify(rLock).unlock();
    }

    @Test
    @DisplayName("事务外加锁：立即释放")
    void unlockImmediatelyOutsideTransaction() {
        when(rLock.isHeldByCurrentThread()).thenReturn(true);

        DistributedLockUtils.unlockAfterTransaction(rLock);

        verify(rLock).unlock();
    }
}
