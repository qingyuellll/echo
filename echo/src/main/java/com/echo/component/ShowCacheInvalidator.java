package com.echo.component;

import com.echo.entity.Show;
import com.echo.message.CacheInvalidateMessage;
import com.echo.utils.MqConstants;
import com.echo.utils.RedisConstants;
import com.github.benmanes.caffeine.cache.Cache;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.Resource;

/**
 * 演出相关缓存失效器（演出详情 + 票种列表）
 * <p>
 * 写操作提交之后再失效缓存，缓存失效动作与数据库提交保持因果顺序：
 * 1. 事务提交后新值对所有连接可见，此时删除缓存，回源查询必然读到新值；
 * 2. 本节点先同步删除 Caffeine 与 Redis，写节点上的读取立即回到最新数据；
 * 3. 即时广播通知全部节点删除本地缓存与 Redis；
 * 4. 延时广播在并发读写窗口之后执行第二次删除，清理窗口内被旧值回填的缓存。
 * <p>
 * 事务之外调用时直接执行失效，语义与提交后一致。
 *
 * @author echo
 */
@Slf4j
@Component
public class ShowCacheInvalidator {

    /** Caffeine 演出本地缓存 */
    @Resource
    private Cache<String, Show> showLocalCache;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private RocketMQTemplate rocketMQTemplate;

    /**
     * 延时二次删除使用的 RocketMQ 延时级别。
     * RocketMQ 固定 18 个级别，3 对应 10 秒，覆盖常规主从复制与并发读写窗口；
     * 极端延迟场景由演出缓存 TTL 兜底。
     */
    @Value("${echo.cache.double-delete-delay-level:3}")
    private int doubleDeleteDelayLevel;

    // =====================================================================
    // 一、入口方法：按受影响缓存范围选择，事务内自动延迟到提交后执行
    // =====================================================================

    /**
     * 演出详情缓存失效：写操作提交后执行。
     *
     * @param showId 演出ID
     */
    public void invalidateAfterCommit(Long showId) {
        registerAfterCommit("演出详情缓存", showId, () -> invalidateNow(showId));
    }

    /**
     * 票种列表缓存失效：写操作提交后执行。
     *
     * @param showId 演出ID
     */
    public void invalidateTicketAfterCommit(Long showId) {
        registerAfterCommit("票种列表缓存", showId, () -> invalidateTicketNow(showId));
    }

    /**
     * 演出详情与票种列表缓存一起失效：写操作提交后执行。
     *
     * @param showId 演出ID
     */
    public void invalidateAllAfterCommit(Long showId) {
        registerAfterCommit("演出详情与票种列表缓存", showId, () -> invalidateAllNow(showId));
    }

    /**
     * 立即失效演出详情缓存。
     *
     * @param showId 演出ID
     */
    public void invalidateNow(Long showId) {
        if (isInvalidId(showId)) {
            return;
        }
        String cacheKey = RedisConstants.CACHE_SHOW_KEY + showId;
        evictLocal(cacheKey);
        evictRedis(cacheKey, showId);
        broadcast(RedisConstants.CACHE_SHOW_KEY, cacheKey, showId, false);
        broadcast(RedisConstants.CACHE_SHOW_KEY, cacheKey, showId, true);
    }

    /**
     * 立即失效票种列表缓存。
     *
     * @param showId 演出ID
     */
    public void invalidateTicketNow(Long showId) {
        if (isInvalidId(showId)) {
            return;
        }
        String cacheKey = RedisConstants.CACHE_TICKET_KEY + showId;
        evictRedis(cacheKey, showId);
        broadcast(RedisConstants.CACHE_TICKET_KEY, cacheKey, showId, false);
        broadcast(RedisConstants.CACHE_TICKET_KEY, cacheKey, showId, true);
    }

    /**
     * 立即失效演出详情与票种列表缓存。
     *
     * @param showId 演出ID
     */
    public void invalidateAllNow(Long showId) {
        if (isInvalidId(showId)) {
            return;
        }
        invalidateNow(showId);
        invalidateTicketNow(showId);
    }

    // =====================================================================
    // 二、提交后调度
    // =====================================================================

    /**
     * 存在活跃事务时把失效动作注册到 afterCommit；事务回滚时回调不执行，旧缓存保持有效。
     * 事务之外调用时立即执行。
     */
    private void registerAfterCommit(String scope, Long showId, Runnable action) {
        if (isInvalidId(showId)) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
            log.debug("[缓存失效] 已注册事务提交后回调，scope:{}，showId:{}", scope, showId);
            return;
        }
        action.run();
    }

    // =====================================================================
    // 三、失效执行细节
    // =====================================================================

    private boolean isInvalidId(Long showId) {
        return showId == null || showId <= 0;
    }

    /**
     * 删除本节点 Caffeine 缓存
     */
    private void evictLocal(String cacheKey) {
        try {
            showLocalCache.invalidate(cacheKey);
            log.debug("[缓存失效] 本节点Caffeine已删除，key:{}", cacheKey);
        } catch (Exception e) {
            log.error("[缓存失效] 删除本节点Caffeine失败，key:{}, error:{}", cacheKey, e.getMessage(), e);
        }
    }

    /**
     * 删除 Redis 缓存
     */
    private void evictRedis(String cacheKey, Long showId) {
        try {
            stringRedisTemplate.delete(cacheKey);
            log.debug("[缓存失效] Redis已删除，key:{}", cacheKey);
        } catch (Exception e) {
            log.error("[缓存失效] 删除Redis失败，showId:{}, error:{}", showId, e.getMessage(), e);
        }
    }

    /**
     * 广播缓存失效消息
     *
     * @param keyPrefix 缓存Key前缀，决定监听器处理范围
     * @param delayed   true=延时二次删除，false=即时删除
     */
    private void broadcast(String keyPrefix, String cacheKey, Long showId, boolean delayed) {
        CacheInvalidateMessage message = CacheInvalidateMessage.of(keyPrefix, showId);
        try {
            if (delayed) {
                rocketMQTemplate.syncSend(MqConstants.CACHE_INVALIDATE_TOPIC,
                        MessageBuilder.withPayload(message).build(),
                        3000, doubleDeleteDelayLevel);
                log.info("[缓存失效] 延时广播已发送，delayLevel:{}，key:{}", doubleDeleteDelayLevel, cacheKey);
            } else {
                rocketMQTemplate.syncSend(MqConstants.CACHE_INVALIDATE_TOPIC, message);
                log.info("[缓存失效] 即时广播已发送，key:{}", cacheKey);
            }
        } catch (Exception e) {
            log.error("[缓存失效] 广播发送失败，delayed:{}, key:{}, error:{}",
                    delayed, cacheKey, e.getMessage(), e);
        }
    }
}
