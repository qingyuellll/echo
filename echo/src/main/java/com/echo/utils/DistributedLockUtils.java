package com.echo.utils;

import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.TimeUnit;

/**
 * Redisson 分布式锁辅助工具
 * <p>
 * 统一非阻塞加锁、归属校验释放与事务后释放三类操作：
 * 1. 锁持有者标识由 Redisson 生成并在解锁脚本内校验，锁过期后被新持有者接管时旧持有者释放动作自动失效；
 * 2. 锁租约由看门狗自动续期，业务执行耗时超过初始租约时锁继续归当前线程持有；
 * 3. 事务内加锁的场景在事务完成（提交或回滚）后再释放，保证后续请求读到已提交数据。
 *
 * @author echo
 */
@Slf4j
public final class DistributedLockUtils {

    private DistributedLockUtils() {
    }

    /**
     * 非阻塞获取分布式锁。
     * 获取成功返回锁对象，锁被其他线程持有或获取异常时返回 null。
     *
     * @param redissonClient Redisson客户端
     * @param lockKey        锁Key
     * @return 已持有的锁对象；null 表示本次未获取到锁
     */
    public static RLock tryLock(RedissonClient redissonClient, String lockKey) {
        RLock lock = redissonClient.getLock(lockKey);
        try {
            return lock.tryLock(0, TimeUnit.SECONDS) ? lock : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.warn("[分布式锁] 获取锁异常 - lockKey:{}, error:{}", lockKey, e.getMessage());
            return null;
        }
    }

    /**
     * 释放当前线程持有的锁。
     * 锁归属丢失时跳过解锁，保护新持有者的锁。
     *
     * @param lock 锁对象
     */
    public static void unlock(RLock lock) {
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[分布式锁] 释放锁异常 - lockKey:{}, error:{}", lock.getName(), e.getMessage());
        }
    }

    /**
     * 事务内加锁的操作在事务完成后释放锁；事务之外调用时立即释放。
     * 事务提交后释放保证下一个请求获取锁时能看到已提交的数据。
     *
     * @param lock 锁对象
     */
    public static void unlockAfterTransaction(RLock lock) {
        if (lock == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    unlock(lock);
                }
            });
            return;
        }
        unlock(lock);
    }
}
