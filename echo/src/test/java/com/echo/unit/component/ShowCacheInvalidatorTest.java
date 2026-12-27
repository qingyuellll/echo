package com.echo.unit.component;

import com.echo.component.ShowCacheInvalidator;
import com.echo.entity.Show;
import com.echo.message.CacheInvalidateMessage;
import com.echo.utils.MqConstants;
import com.echo.utils.RedisConstants;
import com.github.benmanes.caffeine.cache.Cache;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * ShowCacheInvalidator 单元测试：验证缓存失效与事务提交的时序关系
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShowCacheInvalidator - 提交后缓存失效")
class ShowCacheInvalidatorTest {

    @Mock
    private Cache<String, Show> showLocalCache;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    private ShowCacheInvalidator invalidator;

    @BeforeEach
    void setUp() {
        invalidator = new ShowCacheInvalidator();
        ReflectionTestUtils.setField(invalidator, "showLocalCache", showLocalCache);
        ReflectionTestUtils.setField(invalidator, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(invalidator, "rocketMQTemplate", rocketMQTemplate);
        ReflectionTestUtils.setField(invalidator, "doubleDeleteDelayLevel", 3);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @DisplayName("事务外调用：立即删除本地与Redis并发送即时+延时广播")
    void invalidateImmediatelyOutsideTransaction() {
        invalidator.invalidateAfterCommit(100L);

        verify(showLocalCache).invalidate("cache:show:100");
        verify(stringRedisTemplate).delete("cache:show:100");
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(CacheInvalidateMessage.class));
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(Message.class), eq(3000L), eq(3));
    }

    @Test
    @DisplayName("事务内调用：提交前保留缓存，afterCommit 执行完整失效链路")
    void invalidateOnlyAfterCommitInTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        invalidator.invalidateAfterCommit(200L);

        verifyNoInteractions(showLocalCache);
        verifyNoInteractions(stringRedisTemplate);
        verifyNoInteractions(rocketMQTemplate);

        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        assertFalse(synchronizations.isEmpty());
        synchronizations.forEach(TransactionSynchronization::afterCommit);

        verify(showLocalCache).invalidate("cache:show:200");
        verify(stringRedisTemplate).delete("cache:show:200");
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(CacheInvalidateMessage.class));
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(Message.class), eq(3000L), eq(3));
    }

    @Test
    @DisplayName("事务回滚：缓存失效链路保持静默")
    void skipInvalidationWhenTransactionRollsBack() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        invalidator.invalidateAfterCommit(300L);

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(showLocalCache, never()).invalidate(anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
        verifyNoInteractions(rocketMQTemplate);
    }

    @Test
    @DisplayName("Redis 删除异常：本地删除与即时/延时广播继续执行")
    void continueBroadcastWhenRedisDeleteFails() {
        doThrow(new RuntimeException("redis down")).when(stringRedisTemplate).delete("cache:show:400");

        invalidator.invalidateAfterCommit(400L);

        verify(showLocalCache).invalidate("cache:show:400");
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(CacheInvalidateMessage.class));
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(Message.class), eq(3000L), eq(3));
    }

    @Test
    @DisplayName("票种列表缓存：事务提交后删除票种Key并以票种前缀广播")
    void invalidateTicketCacheAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        invalidator.invalidateTicketAfterCommit(500L);

        verifyNoInteractions(showLocalCache);
        verifyNoInteractions(stringRedisTemplate);
        verifyNoInteractions(rocketMQTemplate);

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(showLocalCache, never()).invalidate(anyString());
        verify(stringRedisTemplate).delete(RedisConstants.CACHE_TICKET_KEY + 500L);
        ArgumentCaptor<CacheInvalidateMessage> captor = ArgumentCaptor.forClass(CacheInvalidateMessage.class);
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), captor.capture());
        assertEquals(RedisConstants.CACHE_TICKET_KEY, captor.getValue().getKeyPrefix());
        verify(rocketMQTemplate).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(Message.class), eq(3000L), eq(3));
    }

    @Test
    @DisplayName("全量失效：演出详情与票种列表四个缓存Key全部清理并发送四条广播")
    void invalidateAllNowCoversShowAndTicket() {
        invalidator.invalidateAllNow(600L);

        verify(showLocalCache).invalidate("cache:show:600");
        verify(stringRedisTemplate).delete("cache:show:600");
        verify(stringRedisTemplate).delete(RedisConstants.CACHE_TICKET_KEY + 600L);
        verify(rocketMQTemplate, times(2)).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(CacheInvalidateMessage.class));
        verify(rocketMQTemplate, times(2)).syncSend(eq(MqConstants.CACHE_INVALIDATE_TOPIC), any(Message.class), eq(3000L), eq(3));
    }
}
