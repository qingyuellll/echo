package com.echo.task;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.echo.entity.PreOrder;
import com.echo.component.ShowCacheInvalidator;
import com.echo.entity.SeckillTicket;
import com.echo.entity.TicketOrder;
import com.echo.monitor.OrderMetricsService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ISeckillTicketService;
import com.echo.service.ITicketOrderService;
import com.echo.utils.DistributedLockUtils;
import com.echo.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 预订单超时补偿调度器(定时任务兜底机制)
 * <p>
 * 扫描并回滚被MQ遗漏的过期预订单，保证数据最终一致性
 *
 * @author tulip
 */
@Slf4j
@Component
public class PreOrderTimeoutScheduler {

    /** 单次处理最大预订单数(防止阻塞) */
    private static final int MAX_ORDERS_PER_RUN = 50;

    /** 分布式锁Key(预订单补偿) */
    private static final String COMPENSATION_LOCK_KEY = "preorder:compensation:lock";

    /** 处理中标记前缀 */
    private static final String PROCESSING_PREFIX_KEY = "preorder:processing:";

    /** 处理中标记TTL(秒) */
    private static final long PROCESSING_MARK_TTL_SECONDS = 60;

    /** 缓冲时间(秒)，避免与MQ正常处理冲突 */
    private static final int BUFFER_SECONDS = 30;

    /** 定时任务执行间隔(毫秒)-预订单补偿 */
    private static final long PRE_ORDER_SCHEDULE_INTERVAL_MS = 30000;

    /** 分布式锁Key(秒杀对账) */
    private static final String RECONCILE_LOCK_KEY = "seckill:reconcile:lock";

    /** 孤儿记录最小年龄(分钟)：在途扣减登记早于该阈值的记录才进入回查 */
    private static final int ORPHAN_AGE_MINUTES = 10;

    /** 单轮最多回查的在途候选数：限制每轮Redis扫描量与MySQL回查量 */
    private static final int MAX_CANDIDATES_PER_RUN = 200;

    /** 定时任务执行间隔(毫秒)-秒杀对账 */
    private static final long RECONCILE_SCHEDULE_INTERVAL_MS = 120000;

    /** 默认购买数量 */
    private static final int DEFAULT_QUANTITY = 1;

    /** 有主订单状态集合(用于孤儿检测)
     * <p>
     * 必须包含全部订单状态（含 5已退款/6退款中/7拒绝退款）：只要
     * tb_ticket_order 存在该用户该票的订单记录，Redis 已购标记就有主。
     * 退款(5)的 Redis 库存回补由退款链路自己执行（seckillRefundScript），
     * 若对账把已退款订单判为孤儿再 INCR 归还一次，就是双重归还导致超卖。
     * 对账只回收"从未形成订单"的真正孤儿。 */
    private static final List<Integer> VALID_ORDER_STATUSES = Arrays.asList(0, 1, 2, 3, 5, 6, 7);

    /** 预订单服务(查询/删除) */
    @Resource
    private IPreOrderService preOrderService;

    /** 票种订单服务(恢复库存/查询票种) */
    @Resource
    private ITicketOrderService ticketOrderService;

    /** 座位服务(释放超时订单遗留的座位归属锁) */
    @Resource
    private ISeatService seatService;

    /** 演出缓存失效器(清理票种/演出缓存) */
    @Resource
    private ShowCacheInvalidator showCacheInvalidator;

    /** 秒杀票服务(获取所有秒杀票列表) */
    @Resource
    private ISeckillTicketService seckillTicketService;

    /** Redis模板(分布式锁/缓存清理) */
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 订单指标监控服务(可选) */
    @Resource
    private OrderMetricsService orderMetricsService;

    @Resource
    private RedissonClient redissonClient;

    /** 超时取消编排组件（与 MQ 延时消费共用同一套 0→5 / 幂等回滚 / 删除逻辑） */
    @Resource
    private com.echo.component.OrderTimeoutCompensator orderTimeoutCompensator;

    /** 孤儿回收 Lua：库存Key不存在返回 -1；购买标记已消失返回 -3，重复执行保持库存原值 */
    @Resource
    private DefaultRedisScript<Long> seckillOrphanReclaimScript;

    /** 总扫描数 */
    private long totalScannedCount = 0L;

    /** 总处理数 */
    private long totalProcessedCount = 0L;

    /** 总成功数 */
    private long totalSuccessCount = 0L;

    /** 总失败数 */
    private long totalFailedCount = 0L;

    /** 上次执行时间 */
    private LocalDateTime lastExecuteTime = null;

    /**
     * 定时扫描并处理过期预订单(每30秒)
     * <p>
     * 执行流程：
     * 1. 获取分布式锁(防止与MQ消费者并发)
     * 2. 查询过期预订单(status=0且expireTime<now-30s)
     * 3. 逐个设置处理标记并回滚
     * 4. 释放锁并记录统计
     */
    @Scheduled(fixedRate = PRE_ORDER_SCHEDULE_INTERVAL_MS)
    public void processExpiredPreOrders() {
        long startTime = System.currentTimeMillis();
        TaskStatistics stats = new TaskStatistics();

        RLock lock = DistributedLockUtils.tryLock(redissonClient, COMPENSATION_LOCK_KEY);

        try {
            if (lock == null) {
                log.debug("[预订单补偿] 未获取到分布式锁，跳过");
                return;
            }

            log.info("[预订单补偿] 已获取分布式锁，开始扫描");

            List<PreOrder> expiredOrders = queryExpiredPreOrders();
            if (expiredOrders.isEmpty()) {
                log.info("[预订单补偿] 当前无过期预订单");
                return;
            }

            stats.scannedCount = expiredOrders.size();
            log.info("[预订单补偿] 发现{}个过期预订单", stats.scannedCount);

            for (PreOrder preOrder : expiredOrders) {
                processSingleExpiredOrder(preOrder, stats);
            }

        } catch (Exception e) {
            log.error("[预订单补偿] 执行异常:{}", e.getMessage(), e);
        } finally {
            DistributedLockUtils.unlock(lock);
            updateStatistics(stats, startTime);
            logTaskSummary(stats, startTime);
        }
    }

    /**
     * 查询过期预订单列表
     *
     * @return 过期预订单列表(可能为空)
     */
    private List<PreOrder> queryExpiredPreOrders() {
        LocalDateTime bufferTime = LocalDateTime.now().minusSeconds(BUFFER_SECONDS);

        // 0=待支付（超时未付）；5=取消处理中（上轮取消在第一阶段后中断，需要续做收尾并删除预订单）
        return preOrderService.list(
                new QueryWrapper<PreOrder>()
                        .in("status", 0, 5)
                        .lt("expire_time", bufferTime)
                        .last("LIMIT " + MAX_ORDERS_PER_RUN)
        );
    }

    /**
     * 处理单个过期预订单
     *
     * @param preOrder 过期预订单
     * @param stats   统计信息
     */
    private void processSingleExpiredOrder(PreOrder preOrder, TaskStatistics stats) {
        stats.processedCount++;
        String tempId = preOrder.getTempId();

        try {
            if (!markAsProcessing(tempId)) {
                log.info("[预订单补偿] 跳过正在处理 - tempId:{}", tempId);
                return;
            }

            boolean success = rollbackExpiredPreOrder(preOrder);
            clearProcessingMark(tempId);

            if (success) {
                stats.successCount++;
            } else {
                stats.failedCount++;
            }

        } catch (Exception e) {
            stats.failedCount++;
            clearProcessingMark(tempId);
            log.error("[预订单补偿] 处理异常 - tempId:{}, error:{}", tempId, e.getMessage(), e);
        }
    }

    /**
     * 标记预订单为处理中(防重复处理)
     *
     * @param tempId 预订单ID
     * @return true=标记成功, false=已被其他线程标记
     */
    private boolean markAsProcessing(String tempId) {
        String processingKey = PROCESSING_PREFIX_KEY + tempId;
        Boolean marked = stringRedisTemplate.opsForValue()
                .setIfAbsent(processingKey, "compensating", PROCESSING_MARK_TTL_SECONDS, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(marked);
    }

    /**
     * 清理处理中标记
     *
     * @param tempId 预订单ID
     */
    private void clearProcessingMark(String tempId) {
        try {
            stringRedisTemplate.delete(PROCESSING_PREFIX_KEY + tempId);
        } catch (Exception e) {
            log.warn("[预订单补偿] 清理标记异常 - tempId:{}, error:{}", tempId, e.getMessage());
        }
    }

    /**
     * 回滚单个过期预订单：委托给 OrderTimeoutCompensator 执行与 MQ 消费者完全一致的两阶段取消
     * （0→5 抢占 → 普通票库存回补/预占座位释放 → 秒杀 Redis 幂等回滚 → 删除预订单行）
     *
     * @param preOrder 过期预订单
     * @return true=回滚成功, false=回滚失败(下一轮重试)或已被其他流程处理
     */
    private boolean rollbackExpiredPreOrder(PreOrder preOrder) {
        String tempId = preOrder.getTempId();
        Long ticketId = preOrder.getTicketId();
        logInfoRollbackStart(preOrder);

        try {
            java.util.List<Long> releasedSeatIds = orderTimeoutCompensator.cancelExpiredPreOrder(preOrder);
            if (releasedSeatIds == null) {
                log.info("[预订单补偿] 预订单已被其他执行方处理，跳过 - tempId:{}", tempId);
                return false;
            }
            clearRedisCache(tempId);
            cleanupAfterCancel(preOrder, releasedSeatIds);
            logInfoRollbackSuccess(tempId, preOrder.getUserId(), ticketId);
            return true;
        } catch (Exception e) {
            log.error("[预订单补偿] 回滚异常 - tempId:{}, error:{}", tempId, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 记录回滚开始日志
     */
    private void logInfoRollbackStart(PreOrder preOrder) {
        log.info("[预订单补偿-开始] tempId:{}, userId:{}, ticketId:{}, 数量:{}, 过期时间:{}",
                preOrder.getTempId(),
                preOrder.getUserId(),
                preOrder.getTicketId(),
                preOrder.getQuantity() != null ? preOrder.getQuantity() : DEFAULT_QUANTITY,
                preOrder.getExpireTime());
    }

    /**
     * 取消成功后的软清理：释放座位归属锁并失效演出/票种缓存，
     * 与 MQ 消费路径保持一致；清理失败仅记录日志，由锁TTL与缓存TTL兜底
     */
    private void cleanupAfterCancel(PreOrder preOrder, java.util.List<Long> releasedSeatIds) {
        Long userId = preOrder.getUserId();
        Long ticketId = preOrder.getTicketId();
        if (releasedSeatIds != null) {
            for (Long seatId : releasedSeatIds) {
                try {
                    seatService.releaseSeatLockIfOwned(ticketId, seatId, userId);
                } catch (Exception e) {
                    log.warn("[预订单补偿] 释放座位锁失败 - seatId:{}, tempId:{}, error:{}",
                            seatId, preOrder.getTempId(), e.getMessage());
                }
            }
        }
        if (preOrder.getShowId() != null) {
            try {
                showCacheInvalidator.invalidateAllNow(preOrder.getShowId());
            } catch (Exception e) {
                log.warn("[预订单补偿] 失效演出缓存失败 - showId:{}, error:{}",
                        preOrder.getShowId(), e.getMessage());
            }
        }
    }

    /**
     * 记录回滚成功日志
     */
    private void logInfoRollbackSuccess(String tempId, Long userId, Long ticketId) {
        log.info("[预订单补偿-成功] 预订单已完整回滚 - tempId:{}, userId:{}, ticketId:{}", tempId, userId, ticketId);
    }

    /**
     * 清理Redis缓存
     *
     * @param tempId 预订单ID
     */
    private void clearRedisCache(String tempId) {
        try {
            String cacheKey = RedisConstants.PENDING_PRE_ORDER + tempId;
            stringRedisTemplate.delete(cacheKey);
            log.debug("[预订单补偿] Redis缓存已清理 - key:{}", cacheKey);
        } catch (Exception e) {
            log.warn("[预订单补偿] Redis缓存清理失败 - error:{}", e.getMessage());
        }
    }

    /**
     * 更新累计统计信息
     *
     * @param stats     本轮统计
     * @param startTime 开始时间
     */
    private void updateStatistics(TaskStatistics stats, long startTime) {
        lastExecuteTime = LocalDateTime.now();
        totalScannedCount += stats.scannedCount;
        totalProcessedCount += stats.processedCount;
        totalSuccessCount += stats.successCount;
        totalFailedCount += stats.failedCount;

        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordPreOrderCompensationStats(
                    stats.scannedCount,
                    stats.processedCount,
                    stats.successCount,
                    stats.failedCount,
                    duration
            );
        } catch (Exception ignored) {
        }
    }

    /**
     * 记录任务执行摘要日志
     *
     * @param stats     统计信息
     * @param startTime 开始时间
     */
    private void logTaskSummary(TaskStatistics stats, long startTime) {
        if (stats.processedCount > 0) {
            long costTime = System.currentTimeMillis() - startTime;
            log.info("[预订单补偿-本轮完成] 扫描:{}, 处理:{}, 成功:{}, 失败:{}, 耗时:{}ms",
                    stats.scannedCount, stats.processedCount, stats.successCount, stats.failedCount, costTime);

            double successRate = stats.processedCount > 0 ?
                    (double) stats.successCount / stats.processedCount * 100 : 0;
            log.info("[预订单补偿-累计统计] 总扫描:{}, 总处理:{}, 总成功:{}, 总失败:{}, 成功率:{:.1f}%",
                    totalScannedCount, totalProcessedCount, totalSuccessCount, totalFailedCount, successRate);
        }
    }

    /**
     * 秒杀Redis-MySQL对账(每2分钟)
     * <p>
     * 发现并回滚孤儿记录(Redis有但MySQL无的记录)
     */
    @Scheduled(fixedRate = RECONCILE_SCHEDULE_INTERVAL_MS)
    public void reconcileSeckillRedisOrphans() {
        long startTime = System.currentTimeMillis();
        RLock lock = DistributedLockUtils.tryLock(redissonClient, RECONCILE_LOCK_KEY);

        try {
            if (lock == null) {
                log.debug("[秒杀对账] 未获取到分布式锁，跳过");
                return;
            }

            List<SeckillTicket> seckillTickets = seckillTicketService.list();
            if (seckillTickets == null || seckillTickets.isEmpty()) {
                return;
            }

            long cutoffMillis = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(ORPHAN_AGE_MINUTES);
            ReconcileStats stats = new ReconcileStats();
            for (SeckillTicket st : seckillTickets) {
                if (stats.totalCandidates >= MAX_CANDIDATES_PER_RUN) {
                    log.warn("[秒杀对账] 本轮回查已达上限{}，剩余记录下一轮处理", MAX_CANDIDATES_PER_RUN);
                    break;
                }
                if (st.getTicketId() == null) {
                    continue;
                }
                reconcileSingleTicket(st.getTicketId(), cutoffMillis, stats);
            }
            logReconcileSummary(stats);

        } catch (Exception e) {
            log.error("[秒杀对账] 执行异常:{}", e.getMessage(), e);
        } finally {
            DistributedLockUtils.unlock(lock);
            recordReconcileMetrics(startTime);
        }
    }

    /**
     * 对账单个秒杀票：读取在途扣减集合中登记时间早于最小年龄的成员，批量回查MySQL
     * <p>
     * 每批候选只发起 2 条批量 SQL（预订单、正式订单各一条），Redis读取量与MySQL查询量都由
     * MAX_CANDIDATES_PER_RUN 封顶，与已购集合总量无关。
     *
     * @param ticketId     票种ID
     * @param cutoffMillis 进入回查的时间上限（当前时间减最小年龄）
     * @param stats        统计信息
     */
    private void reconcileSingleTicket(Long ticketId, long cutoffMillis, ReconcileStats stats) {
        String pendingKey = RedisConstants.Seckill.PENDING_KEY + ticketId;
        int remainingBudget = MAX_CANDIDATES_PER_RUN - stats.totalCandidates;
        if (remainingBudget <= 0) {
            return;
        }

        Set<String> rawMembers;
        try {
            rawMembers = stringRedisTemplate.opsForZSet()
                    .rangeByScore(pendingKey, 0, cutoffMillis, 0, remainingBudget);
        } catch (Exception e) {
            log.error("[秒杀对账] 读取在途集合失败 - ticketId:{}, error:{}", ticketId, e.getMessage());
            return;
        }
        if (rawMembers == null || rawMembers.isEmpty()) {
            return;
        }

        List<Long> candidateUserIds = new ArrayList<>();
        for (String member : rawMembers) {
            Long userId = parseUserId(member, ticketId);
            if (userId != null) {
                candidateUserIds.add(userId);
            }
        }
        if (candidateUserIds.isEmpty()) {
            return;
        }
        stats.totalCandidates += candidateUserIds.size();

        Set<Long> coveredUserIds = new HashSet<>();
        coveredUserIds.addAll(queryUserIdsWithActivePreOrder(ticketId, candidateUserIds));
        coveredUserIds.addAll(queryUserIdsWithActiveTicketOrder(ticketId, candidateUserIds));

        List<String> settledMembers = new ArrayList<>();
        for (Long userId : candidateUserIds) {
            if (coveredUserIds.contains(userId)) {
                settledMembers.add(String.valueOf(userId));
                continue;
            }
            stats.totalOrphansFound++;
            log.warn("[秒杀对账] 发现孤儿记录 - ticketId:{}, userId:{}", ticketId, userId);
            rollbackOrphanRecord(ticketId, String.valueOf(userId), userId, pendingKey, stats);
        }

        if (!settledMembers.isEmpty()) {
            try {
                stringRedisTemplate.opsForZSet().remove(pendingKey, settledMembers.toArray(new Object[0]));
            } catch (Exception e) {
                log.warn("[秒杀对账] 清理已落库成员失败 - ticketId:{}, count:{}, error:{}",
                        ticketId, settledMembers.size(), e.getMessage());
            }
        }
    }

    /**
     * 批量查询仍有在途预订单（待支付/取消处理中）的用户
     */
    private Set<Long> queryUserIdsWithActivePreOrder(Long ticketId, List<Long> userIds) {
        List<PreOrder> rows = preOrderService.list(new QueryWrapper<PreOrder>()
                .select("user_id")
                .eq("ticket_id", ticketId)
                .in("user_id", userIds)
                .in("status", 0, 5)
                .groupBy("user_id"));
        return rows == null ? Collections.emptySet() : rows.stream()
                .map(PreOrder::getUserId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * 批量查询已形成正式订单的用户
     */
    private Set<Long> queryUserIdsWithActiveTicketOrder(Long ticketId, List<Long> userIds) {
        List<TicketOrder> rows = ticketOrderService.list(new QueryWrapper<TicketOrder>()
                .select("user_id")
                .eq("ticket_id", ticketId)
                .in("user_id", userIds)
                .in("status", VALID_ORDER_STATUSES)
                .groupBy("user_id"));
        return rows == null ? Collections.emptySet() : rows.stream()
                .map(TicketOrder::getUserId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * 解析用户ID
     *
     * @param userIdStr 用户ID字符串
     * @param ticketId  票种ID(用于日志)
     * @return 用户ID，解析失败返回null
     */
    private Long parseUserId(String userIdStr, Long ticketId) {
        // 预热逻辑用该占位成员确保秒杀订单集合存在，不是真实用户，静默跳过
        if ("__INITIALIZED__".equals(userIdStr)) {
            return null;
        }
        try {
            return Long.valueOf(userIdStr);
        } catch (NumberFormatException e) {
            log.warn("[秒杀对账] 非法userId - ticketId:{}, value:{}", ticketId, userIdStr);
            return null;
        }
    }

    /**
     * 回滚孤儿记录：Lua以购买标记是否存在为唯一裁决，重复执行保持库存原值
     *
     * @param ticketId   票种ID
     * @param userIdStr  用户ID字符串
     * @param userId     用户ID
     * @param pendingKey 在途扣减集合Key
     * @param stats      统计信息
     */
    private void rollbackOrphanRecord(Long ticketId, String userIdStr, Long userId,
                                      String pendingKey, ReconcileStats stats) {
        try {
            String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;
            String orderKey = RedisConstants.SECKILL_ORDER_KEY + ticketId;

            Long result = stringRedisTemplate.execute(
                    seckillOrphanReclaimScript,
                    Arrays.asList(stockKey, orderKey, pendingKey),
                    userIdStr,
                    "1"
            );

            if (result != null && result == 0L) {
                stats.totalOrphansRolledBack++;
                log.info("[秒杀对账] 孤儿已回滚 - ticketId:{}, userId:{}", ticketId, userId);
            } else {
                log.warn("[秒杀对账] 孤儿回滚跳过（库存Key缺失/数据异常/购买标记已消失） - ticketId:{}, userId:{}, result:{}",
                        ticketId, userId, result);
            }
        } catch (Exception e) {
            log.error("[秒杀对账] 回滚失败 - ticketId:{}, userId:{}, error:{}", ticketId, userId, e.getMessage());
        }
    }

    /**
     * 记录对账摘要日志
     *
     * @param stats 统计信息
     */
    private void logReconcileSummary(ReconcileStats stats) {
        if (stats.totalOrphansFound > 0) {
            log.info("[秒杀对账-完成] 回查候选:{}, 发现孤儿:{}, 回滚成功:{}",
                    stats.totalCandidates, stats.totalOrphansFound, stats.totalOrphansRolledBack);
        } else {
            log.debug("[秒杀对账] 本轮回查候选:{}，未发现孤儿", stats.totalCandidates);
        }
    }

    /**
     * 记录对账监控指标
     *
     * @param startTime 开始时间
     */
    private void recordReconcileMetrics(long startTime) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            orderMetricsService.recordSeckillReconcileDuration(duration);
        } catch (Exception ignored) {
        }
    }

    /**
     * 获取调度器运行状态(用于监控接口)
     *
     * @return 状态统计Map
     */
    public Map<String, Object> getSchedulerStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("totalScannedCount", totalScannedCount);
        status.put("totalProcessedCount", totalProcessedCount);
        status.put("totalSuccessCount", totalSuccessCount);
        status.put("totalFailedCount", totalFailedCount);
        status.put("lastExecuteTime", lastExecuteTime != null ? lastExecuteTime.toString() : "从未执行");
        status.put("maxOrdersPerRun", MAX_ORDERS_PER_RUN);

        double successRate = totalProcessedCount > 0 ?
                Math.round((double) totalSuccessCount / totalProcessedCount * 10000) / 100.0 : 0;
        status.put("successRate", successRate);

        return status;
    }

    /**
     * 手动触发补偿任务(用于管理接口)
     *
     * @return 执行结果Map
     */
    public Map<String, Object> manualTrigger() {
        Map<String, Object> result = new HashMap<>();
        result.put("triggerTime", LocalDateTime.now().toString());
        result.put("taskType", "PRE_ORDER_TIMEOUT_COMPENSATE");

        long startTime = System.currentTimeMillis();

        try {
            processExpiredPreOrders();
            result.put("status", "SUCCESS");
            result.put("message", "手动触发成功");
        } catch (Exception e) {
            result.put("status", "FAILED");
            result.put("message", "执行异常：" + e.getMessage());
            log.error("[预订单补偿-手动触发失败] error:{}", e.getMessage(), e);
        }

        result.put("costTime", System.currentTimeMillis() - startTime);
        result.put("statistics", getSchedulerStatus());

        return result;
    }

    /**
     * 任务统计信息(内部使用)
     */
    private static class TaskStatistics {
        int scannedCount = 0;
        int processedCount = 0;
        int successCount = 0;
        int failedCount = 0;
    }

    /**
     * 对账统计信息(内部使用)
     */
    private static class ReconcileStats {
        int totalCandidates = 0;
        int totalOrphansFound = 0;
        int totalOrphansRolledBack = 0;
    }
}
