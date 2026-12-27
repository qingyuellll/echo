package com.echo.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.echo.utils.RedisConstants.CACHE_NULL_TTL;

/**
 * Redis缓存客户端
 *
 * @author tulip
 */
@Slf4j
@Component
public class CacheClient {

    /** Redis字符串模板（Spring Data Redis） */
    private final StringRedisTemplate stringRedisTemplate;

    /** Redisson客户端：缓存重建互斥锁由其RLock承担，内置持有者标识与看门狗续期 */
    private final RedissonClient redissonClient;

    // ==================== 常量定义：连接池监控 ====================

    /** 连接池告警阈值（简化版，暂未使用） */
    private static final long REDIS_POOL_WARNING_THRESHOLD = 7;

    /** 连接池耗尽告警标记（volatile保证多线程可见性） */
    private static volatile boolean poolExhaustionAlerted = false;

    /** 告警状态重置定时任务线程池 */
    private static volatile ScheduledExecutorService alertResetExecutor;

    // ==================== 常量定义：互斥锁参数 ====================

    /**
     * 互斥锁等待时间（秒）：其他线程持有锁时最多等待这么久。
     * 锁的租约由 Redisson 看门狗自动续期（默认锁看门狗时间30秒，每10秒续期一次），
     * 业务重建耗时超过租约时锁持续有效，持有者完成重建后释放锁。
     */
    private static final long MUTEX_WAIT_SECONDS = 20L;

    // ==================== 常量定义：异步重建线程池 ====================

    /** 缓存重建线程池大小（用于逻辑过期的异步重建） */
    private static final int CACHE_REBUILD_THREAD_POOL_SIZE = 10;

    /** 缓存重建线程池 */
    private static final ExecutorService CACHE_REBUILD_EXECUTOR =
            Executors.newFixedThreadPool(CACHE_REBUILD_THREAD_POOL_SIZE);

    /** 告警重置间隔（分钟） */
    private static final long POOL_ALERT_RESET_MINUTES = 5L;

    // ==================== 构造函数 ====================

    /**
     * 构造函数（注入StringRedisTemplate与RedissonClient）
     *
     * @param stringRedisTemplate Redis字符串操作模板
     * @param redissonClient      Redisson客户端
     */
    public CacheClient(StringRedisTemplate stringRedisTemplate, RedissonClient redissonClient) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.redissonClient = redissonClient;
    }

    // =====================================================================
    //                    一、基础缓存写入方法
    // =====================================================================

    /**
     * 写入缓存(设置TTL)
     *
     * @param key   Redis Key
     * @param value 缓存对象
     * @param time  TTL数值
     * @param unit  时间单位
     */
    public void set(String key, Object value, Long time, TimeUnit unit) {
        try {
            stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
        } catch (Exception e) {
            // 缓存写入失败按降级处理：业务读取仍可回源数据库
            log.warn("[CacheClient] 缓存写入失败 - key:{}, error:{}", key, e.getMessage());
        }
    }

    /**
     * 写入缓存(逻辑过期模式)
     *
     * @param key   Redis Key
     * @param value 缓存对象
     * @param time  逻辑过期时间数值
     * @param unit  时间单位
     */
    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit) {
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData));
    }

    /**
     * 写入缓存(带随机过期时间,防止缓存雪崩)
     *
     * @param key         Redis Key
     * @param value       缓存对象
     * @param baseTtl     基础TTL数值
     * @param randomRange 随机范围
     * @param unit        时间单位
     */
    public void setWithRandomExpire(String key, Object value, Long baseTtl,
                                    Long randomRange, TimeUnit unit) {
        long actualTtl = calculateRandomTtl(baseTtl, randomRange);
        log.debug("[CacheClient] 设置随机过期 - key:{}, baseTtl:{}, range:{}, actualTtl:{}",
                key, baseTtl, randomRange, actualTtl);
        this.set(key, value, actualTtl, unit);
    }

    /**
     * 计算随机TTL（使用ThreadLocalRandom提升并发性能）
     *
     * @param baseTtl     基础TTL
     * @param randomRange 随机范围（±值）
     * @return 实际TTL = baseTtl + [-randomRange, randomRange]
     */
    private long calculateRandomTtl(long baseTtl, long randomRange) {
        if (randomRange <= 0) {
            return baseTtl;
        }
        long randomOffset = ThreadLocalRandom.current().nextLong(-randomRange, randomRange + 1);
        return baseTtl + randomOffset;
    }

    // =====================================================================
    //                  二、缓存查询策略方法
    // =====================================================================

    // ------------------- 2.1 穿透防护查询 -------------------

    /**
     * 带穿透防护的缓存查询（推荐用于可能不存在的数据）
     * <p>
     * 执行流程：
     * <ol>
     *   <li>查询Redis缓存</li>
     *   <li>命中有效数据 → 反序列化返回</li>
     *   <li>命中空值（""） → 返回null（防止穿透）</li>
     *   <li>未命中 → 查询数据库</li>
     *   <li>DB有数据 → 写入Redis + 返回</li>
     *   <li>DB无数据 → 缓存空值（短TTL）+ 返回null</li>
     * </ol>
     * <p>
     * 穿透防护原理：
     * 当DB中不存在该数据时，在Redis中缓存空字符串""并设置短TTL。
     * 下次请求相同Key时直接返回null，不再穿透到数据库。
     *
     * @param keyPrefix  Key前缀（如 "cache:show:"）
     * @param id         数据ID（如 1001）
     * @param type       返回值类型（如 Show.class）
     * @param dbFallback 数据库回源函数（如 this::getById）
     * @param time       缓存TTL数值
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     * @return 缓存数据或null（DB不存在时）
     */
    public <R, ID> R queryWithPassThrough(String keyPrefix, ID id, Class<R> type,
                                           Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        String key = buildCacheKey(keyPrefix, id);
        String json = queryFromRedis(key);

        if (isCacheHit(json)) {
            return deserializeJson(json, type);
        }

        if (isNullValueCached(json)) {
            return null;
        }

        return queryDbAndCache(key, id, type, dbFallback, time, unit);
    }

    // ------------------- 2.2 逻辑过期查询（热点Key） -------------------

    /**
     * 基于逻辑过期的缓存查询（适用于热点数据、读多写少场景）
     * <p>
     * 核心特点：
     * <ul>
     *   <li><b>Redis Key永不过期</b>（避免缓存失效瞬间大量请求打向DB）</li>
     *   <li><b>逻辑过期时间存储在Value内部</b></li>
     *   <li><b>过期后返回旧数据 + 异步后台重建</b>（用户零等待）</li>
     * </ul>
     * <p>
     * 执行流程：
     * <ol>
     *   <li>查询Redis → 未命中 → 查DB → 写入（逻辑过期格式）→ 返回</li>
     *   <li>查询Redis → 命中 → 检查逻辑过期时间</li>
     *   <li>未过期 → 直接返回最新数据</li>
     *   <li>已过期 → 返回旧数据 + 异步获取锁重建</li>
     * </ol>
     * <p>
     * 一致性保证：
     * <ul>
     *   <li>允许短期不一致（几秒到几分钟，取决于逻辑过期时间）</li>
     *   <li>适合读多写少场景（读写比 > 10:1）</li>
     *   <li>用户体验最优（响应时间 ≈ 0ms）</li>
     * </ul>
     *
     * @param keyPrefix  Key前缀
     * @param id         数据ID
     * @param type       返回值类型
     * @param dbFallback 数据库回源函数
     * @param time       逻辑过期时间数值
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     * @return 缓存数据（可能是过期数据）或null
     */
    public <R, ID> R queryWithLogicalExpire(String keyPrefix, ID id, Class<R> type,
                                             Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        String key = buildCacheKey(keyPrefix, id);
        String json = queryFromRedis(key);

        if (isCacheMiss(json)) {
            return handleFirstLoad(key, id, type, dbFallback, time, unit);
        }

        return handleLogicalExpireCheck(key, keyPrefix, id, json, type, dbFallback, time, unit);
    }

    // ------------------- 2.3 互斥锁查询（强一致性） -------------------

    /**
     * 基于互斥锁的缓存查询（适用于需要强一致性的场景）
     * <p>
     * 核心特点：
     * <ul>
     *   <li><b>分布式锁防止缓存击穿</b>（只有一个线程能重建缓存）</li>
     *   <li><b>持有者隔离</b>（Redisson RLock 为每次加锁生成唯一标识，解锁校验归属后删除）</li>
     *   <li><b>看门狗续期</b>（重建耗时超过锁租约时自动续期，锁持续归当前线程持有）</li>
     *   <li><b>随机TTL防雪崩</b>（baseTtl ± randomRange）</li>
     * </ul>
     * <p>
     * 执行流程：
     * <ol>
     *   <li>查询Redis缓存，命中有效数据或空值直接返回</li>
     *   <li>未命中 → 获取 Redisson RLock（最多等待 {@value #MUTEX_WAIT_SECONDS} 秒）</li>
     *   <li>获得锁后再次检查 Redis；其他线程已完成重建时直接复用结果</li>
     *   <li>确认仍未命中 → 查DB → 写缓存（随机TTL）→ 释放锁 → 返回</li>
     *   <li>等待锁超时 → 返回null，由调用方按系统繁忙降级</li>
     * </ol>
     *
     * @param keyPrefix   Key前缀（如 "cache:stock:"）
     * @param id          数据ID
     * @param type        返回值类型
     * @param dbFallback  数据库回源函数
     * @param baseTtl     基础TTL（如 1800L 配合 TimeUnit.SECONDS 表示30分钟）
     * @param randomRange 随机范围（如 5L 表示±5分钟，实际TTL ∈ [25,35]分钟）
     * @param unit        时间单位
     * @param <R>         返回值泛型
     * @param <ID>        ID泛型
     * @return 缓存数据或null（等待锁超时返回null）
     * @throws InterruptedException 等待锁期间线程被中断
     */
    public <R, ID> R queryWithMutex(String keyPrefix, ID id, Class<R> type,
                                     Function<ID, R> dbFallback,
                                     Long baseTtl, Long randomRange, TimeUnit unit) throws InterruptedException {
        String key = buildCacheKey(keyPrefix, id);
        String lockKey = buildLockKey(keyPrefix, id);

        String cachedJson = queryFromRedis(key);
        if (isCacheHit(cachedJson)) {
            return deserializeJson(cachedJson, type);
        }
        if (isNullValueCached(cachedJson)) {
            return null;
        }

        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            try {
                locked = lock.tryLock(MUTEX_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                log.warn("[互斥锁缓存] 获取锁异常，降级返回null - key:{}, error:{}", key, e.getMessage());
                return null;
            }
            if (!locked) {
                logWarnMutexWaitTimeout(key);
                return null;
            }
            return executeWithMutexProtection(key, id, type, dbFallback, baseTtl, randomRange, unit);
        } finally {
            releaseMutex(lock, locked, key);
        }
    }

    // =====================================================================
    //                   三、连接池保护与监控
    // =====================================================================

    /**
     * 带连接池保护的Redis操作执行器
     * <p>
     * 在执行Redis操作前后进行连接池状态监控，
     * 并对连接池耗尽异常提供友好的错误提示。
     *
     * @param redisOperation Redis操作（Supplier形式）
     * @param operationName  操作名称（用于日志）
     * @param <T>            返回值类型
     * @return 操作结果
     */
    public <T> T executeWithPoolProtection(Supplier<T> redisOperation, String operationName) {
        if (redisOperation == null) {
            log.warn("[CacheClient] Redis操作为空，跳过执行 - operation:{}", operationName);
            return null;
        }
        try {
            monitorRedisPool();
            return redisOperation.get();
        } catch (Exception e) {
            handlePoolExhaustion(e, operationName);
            throw e;
        }
    }

    // =====================================================================
    //                     四、私有辅助方法
    // =====================================================================

    // ------------------- 4.1 Key构建方法 -------------------

    /**
     * 构建缓存Key
     *
     * @param keyPrefix Key前缀
     * @param id        数据ID
     * @return 完整的Redis Key（如 "cache:show:1001"）
     */
    private String buildCacheKey(String keyPrefix, Object id) {
        return keyPrefix + id;
    }

    /**
     * 构建互斥锁Key
     * <p>
     * 将 "cache:" 替换为 "lock:" 以区分缓存Key和锁Key
     *
     * @param keyPrefix 缓存Key前缀
     * @param id        数据ID
     * @return 锁Key（如 "lock:show:1001"）
     */
    private String buildLockKey(String keyPrefix, Object id) {
        return keyPrefix.replace("cache:", "lock:") + id;
    }

    // ------------------- 4.2 Redis查询与反序列化 -------------------

    /**
     * 从Redis查询原始JSON字符串
     *
     * @param key Redis Key
     * @return JSON字符串或null（Key不存在时）
     */
    private String queryFromRedis(String key) {
        return stringRedisTemplate.opsForValue().get(key);
    }

    /**
     * 判断是否命中有效缓存（非空且非空白字符串）
     *
     * @param json Redis返回的JSON字符串
     * @return true=命中有效缓存
     */
    private boolean isCacheHit(String json) {
        return StrUtil.isNotBlank(json);
    }

    /**
     * 判断是否命中空值缓存（空字符串""，表示DB中不存在）
     *
     * @param json Redis返回的JSON字符串
     * @return true=命中空值缓存（防止穿透）
     */
    private boolean isNullValueCached(String json) {
        return json != null;
    }

    /**
     * 判断缓存是否完全未命中（Redis返回null）
     *
     * @param json Redis返回的JSON字符串
     * @return true=完全未命中
     */
    private boolean isCacheMiss(String json) {
        return StrUtil.isBlank(json);
    }

    /**
     * JSON反序列化为指定类型对象
     *
     * <T>         目标类型
     * @param json JSON字符串
     * @param type 目标类型Class
     * @return 反序列化后的对象
     */
    private <T> T deserializeJson(String json, Class<T> type) {
        return JSONUtil.toBean(json, type);
    }

    // ------------------- 4.3 数据库查询与缓存写入 -------------------

    /**
     * 查询数据库并写入缓存（穿透防护流程）
     *
     * @param key        Redis Key
     * @param id         数据ID
     * @param type       返回值类型
     * @param dbFallback DB回源函数
     * @param time       TTL
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     * @return DB查询结果或null
     */
    private <R, ID> R queryDbAndCache(String key, ID id, Class<R> type,
                                       Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        R r = dbFallback.apply(id);

        if (r == null) {
            cacheNullValue(key);
            return null;
        }

        this.set(key, r, time, unit);
        return r;
    }

    /**
     * 缓存空值（防止穿透）
     * <p>
     * 在Redis中写入空字符串""，设置短TTL（{@link RedisConstants#CACHE_NULL_TTL}）
     *
     * @param key Redis Key
     */
    private void cacheNullValue(String key) {
        stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.SECONDS);
    }

    // ------------------- 4.4 逻辑过期处理 -------------------

    /**
     * 处理首次加载（Redis完全未命中时的逻辑过期初始化）
     *
     * @param key        Redis Key
     * @param id         数据ID
     * @param type       返回值类型
     * @param dbFallback DB回源函数
     * @param time       逻辑过期时间
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     * @return DB查询结果或null
     */
    private <R, ID> R handleFirstLoad(String key, ID id, Class<R> type,
                                       Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        R r = dbFallback.apply(id);
        if (r == null) {
            return null;
        }
        this.setWithLogicalExpire(key, r, time, unit);
        return r;
    }

    /**
     * 处理逻辑过期检查（Redis已命中但可能已过期）
     *
     * @param key        Redis Key
     * @param keyPrefix  Key前缀（用于构建锁Key）
     * @param id         数据ID
     * @param json       Redis中的JSON数据
     * @param type       返回值类型
     * @param dbFallback DB回源函数
     * @param time       逻辑过期时间
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     * @return 缓存数据（可能过期）或null
     */
    private <R, ID> R handleLogicalExpireCheck(String key, String keyPrefix, ID id, String json,
                                               Class<R> type, Function<ID, R> dbFallback,
                                               Long time, TimeUnit unit) {
        RedisData redisData = parseRedisData(json);
        R r = extractDataFromRedisData(redisData, type);
        LocalDateTime expireTime = redisData.getExpireTime();

        if (isNotExpired(expireTime)) {
            return r;
        }

        triggerAsyncRebuild(key, keyPrefix, id, dbFallback, time, unit);
        return r;
    }

    /**
     * 解析RedisData结构
     *
     * @param json JSON字符串（RedisData格式）
     * @return RedisData对象
     */
    private RedisData parseRedisData(String json) {
        return JSONUtil.toBean(json, RedisData.class);
    }

    /**
     * 从RedisData中提取实际业务数据
     *
     * @param redisData RedisData对象
     * @param type      业务数据类型
     * @param <T>       数据类型泛型
     * @return 业务数据对象
     */
    private <T> T extractDataFromRedisData(RedisData redisData, Class<T> type) {
        return JSONUtil.toBean((JSONObject) redisData.getData(), type);
    }

    /**
     * 检查逻辑过期时间是否未到期
     *
     * @param expireTime 逻辑过期时间
     * @return true=未过期（数据仍然有效）
     */
    private boolean isNotExpired(LocalDateTime expireTime) {
        return expireTime.isAfter(LocalDateTime.now());
    }

    /**
     * 触发异步缓存重建（提交到线程池）
     * <p>
     * 异步任务内获取 Redisson RLock（非阻塞）→ 查DB → 写Redis → 释放锁；
     * 主线程立即返回旧数据。加锁与释放均在同一个工作线程内完成，满足 RLock 的线程归属要求。
     *
     * @param key        Redis Key
     * @param keyPrefix  Key前缀
     * @param id         数据ID
     * @param dbFallback DB回源函数
     * @param time       逻辑过期时间
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     */
    private <R, ID> void triggerAsyncRebuild(String key, String keyPrefix, ID id,
                                              Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        RLock lock = redissonClient.getLock(buildLockKey(keyPrefix, id));
        if (lock.isLocked()) {
            return;
        }
        CACHE_REBUILD_EXECUTOR.submit(() ->
                rebuildCacheAsync(lock, key, id, dbFallback, time, unit));
    }

    /**
     * 异步重建缓存的Runnable任务：持锁期间看门狗自动续期，重建完成后释放当前线程持有的锁
     *
     * @param lock       互斥锁
     * @param key        Redis Key
     * @param id         数据ID
     * @param dbFallback DB回源函数
     * @param time       逻辑过期时间
     * @param unit       时间单位
     * @param <R>        返回值泛型
     * @param <ID>       ID泛型
     */
    private <R, ID> void rebuildCacheAsync(RLock lock, String key, ID id,
                                           Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        boolean locked = false;
        try {
            locked = lock.tryLock(0, TimeUnit.SECONDS);
            if (!locked) {
                return;
            }
            R newData = dbFallback.apply(id);
            this.setWithLogicalExpire(key, newData, time, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[逻辑过期] 异步重建缓存被中断 - key:{}", key);
        } catch (Exception e) {
            log.error("[逻辑过期] 异步重建缓存失败 - key:{}, error:{}", key, e.getMessage(), e);
        } finally {
            releaseMutex(lock, locked, key);
        }
    }

    // ------------------- 4.5 互斥锁处理 -------------------

    /**
     * 获取锁成功后执行数据库查询和缓存写入（互斥锁流程的Step 2）
     * <p>
     * 持锁后先二次检查 Redis：其他线程在等待期间已完成重建时直接复用缓存结果。
     * 锁的释放在 queryWithMutex 的 finally 中执行。
     *
     * @param key         缓存Key
     * @param id          数据ID
     * @param type        返回值类型
     * @param dbFallback  DB回源函数
     * @param baseTtl     基础TTL
     * @param randomRange 随机范围
     * @param unit        时间单位
     * @param <R>         返回值泛型
     * @param <ID>        ID泛型
     * @return 查询结果
     */
    private <R, ID> R executeWithMutexProtection(String key, ID id, Class<R> type,
                                                  Function<ID, R> dbFallback,
                                                  Long baseTtl, Long randomRange, TimeUnit unit) {
        String json = queryFromRedis(key);
        if (isCacheHit(json)) {
            return deserializeJson(json, type);
        }
        if (isNullValueCached(json)) {
            return null;
        }

        R r = dbFallback.apply(id);

        if (r == null) {
            cacheNullValue(key);
            return null;
        }

        long expireTime = calculateRandomTtl(baseTtl.longValue(), randomRange.longValue());
        this.set(key, r, expireTime, unit);
        return r;
    }

    /**
     * 释放互斥锁：仅释放当前线程持有的锁，Redisson 解锁脚本按持有者标识校验归属
     *
     * @param lock   当前锁对象
     * @param locked 本次调用是否成功获取到锁
     * @param key    缓存Key（用于日志）
     */
    private void releaseMutex(RLock lock, boolean locked, String key) {
        if (!locked || !lock.isHeldByCurrentThread()) {
            return;
        }
        try {
            lock.unlock();
        } catch (Exception e) {
            log.warn("[互斥锁缓存] 释放锁异常 - key:{}, error:{}", key, e.getMessage());
        }
    }

    /**
     * 记录等待互斥锁超时的警告日志
     *
     * @param key 缓存Key
     */
    private void logWarnMutexWaitTimeout(String key) {
        log.warn("[互斥锁缓存] 等待锁超时，返回null - key:{}, waitSeconds:{}", key, MUTEX_WAIT_SECONDS);
    }

    // ------------------- 4.7 连接池监控 -------------------

    /**
     * 监控Redis连接池状态（简化版）
     * <p>
     * 当前实现仅记录调试日志，未来可扩展为：
     * <ul>
     *   <li>活跃连接数统计</li>
     *   <li>空闲连接数统计</li>
     *   <li>等待线程数统计</li>
     *   <li>连接池耗尽预警</li>
     * </ul>
     */
    private void monitorRedisPool() {
        try {
            logLettuceConnectionInfo();
            log.debug("[Redis连接池] 监控检查完成（简化版）");
        } catch (Exception e) {
            log.debug("[Redis连接池] 监控异常（可忽略）:{}", e.getMessage());
        }
    }

    /**
     * 记录Lettuce连接工厂信息（如果适用）
     */
    private void logLettuceConnectionInfo() {
        Object connectionFactory = stringRedisTemplate.getConnectionFactory();

        if (isLettuceConnectionFactory(connectionFactory)) {
            logLettuceShareMode(connectionFactory);
        }
    }

    /**
     * 判断是否为Lettuce连接工厂
     *
     * @param connectionFactory 连接工厂对象
     * @return true=Lettuce连接工厂
     */
    private boolean isLettuceConnectionFactory(Object connectionFactory) {
        return connectionFactory instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
    }

    /**
     * 记录Lettuce共享连接模式信息
     *
     * @param connectionFactory 连接工厂对象
     */
    private void logLettuceShareMode(Object connectionFactory) {
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory lettuceFactory =
                (org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory) connectionFactory;

        if (lettuceFactory.getShareNativeConnection()) {
            log.debug("[Redis连接池] Lettuce使用共享连接模式");
        }
    }

    /**
     * 处理连接池耗尽异常
     *
     * @param e             原始异常
     * @param operationName 操作名称
     */
    private void handlePoolExhaustion(Exception e, String operationName) {
        if (isPoolRelatedException(e)) {
            logErrorPoolExhausted(operationName, e);
            throw new RuntimeException("系统繁忙，请稍后再试（Redis连接池耗尽）", e);
        }
    }

    /**
     * 判断是否为连接池相关异常
     *
     * @param e 异常对象
     * @return true=连接池相关异常
     */
    private boolean isPoolRelatedException(Exception e) {
        return e.getMessage() != null && e.getMessage().contains("pool");
    }

    /**
     * 记录连接池耗尽错误日志
     *
     * @param operationName 操作名称
     * @param e             异常对象
     */
    private void logErrorPoolExhausted(String operationName, Exception e) {
        log.error("[Redis连接池] 获取连接失败，操作:{}, error:{}", operationName, e.getMessage());
    }

    // ------------------- 4.8 告警状态管理 -------------------

    /**
     * 调度告警状态重置任务（5分钟后重置告警标记）
     * <p>
     * 使用synchronized保证线程安全（双重检查锁定）
     */
    private synchronized void schedulePoolAlertReset() {
        if (shouldCreateAlertExecutor()) {
            createAndScheduleAlertExecutor();
        }
    }

    /**
     * 判断是否需要创建告警执行器
     *
     * @return true=需要创建
     */
    private boolean shouldCreateAlertExecutor() {
        return alertResetExecutor == null || alertResetExecutor.isShutdown();
    }

    /**
     * 创建告警执行器并调度重置任务
     */
    private void createAndScheduleAlertExecutor() {
        alertResetExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cache-pool-alert-reset");
            t.setDaemon(true);
            return t;
        });

        alertResetExecutor.schedule(() -> {
            poolExhaustionAlerted = false;
            log.info("[Redis连接池] 告警状态已重置");
        }, POOL_ALERT_RESET_MINUTES, TimeUnit.MINUTES);
    }

    // ------------------- 4.9 生命周期管理 -------------------

    /**
     * Spring容器销毁时清理资源
     * <p>
     * 优雅关闭告警重置线程池，避免资源泄漏
     */
    @PreDestroy
    public void destroy() {
        if (alertResetExecutor != null && !alertResetExecutor.isShutdown()) {
            alertResetExecutor.shutdown();
            try {
                if (!alertResetExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    alertResetExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                alertResetExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            log.info("[CacheClient] 告警重置线程池已关闭");
        }
    }
}
