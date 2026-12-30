package com.echo.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.echo.entity.PreOrder;
import com.echo.entity.SeckillTicket;
import com.echo.entity.TicketOrder;
import com.echo.mapper.PreOrderMapper;
import com.echo.mapper.SeckillTicketMapper;
import com.echo.mapper.TicketOrderMapper;
import com.echo.service.ISeckillTicketService;
import com.echo.utils.RedisConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀票服务实现类
 *
 * @author tulip
 */
@Slf4j
@Service
public class SeckillTicketServiceImpl extends ServiceImpl<SeckillTicketMapper, SeckillTicket> implements ISeckillTicketService {

    /** 重建已购集合时计入的订单状态：有效订单持有购买资格；已取消(4)与已退款(5)允许重新购买 */
    private static final List<Integer> ACTIVE_ORDER_STATUSES = Arrays.asList(0, 2, 3, 6, 7);

    /** 在途预订单状态：待支付(0)与取消处理中(5)占用的库存尚未在MySQL扣减，重建时从可用库存扣除 */
    private static final List<Integer> RESERVED_PREORDER_STATUSES = Arrays.asList(0, 5);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    private DefaultRedisScript<Long> seckillRebuildScript;

    @Resource
    private PreOrderMapper preOrderMapper;

    @Resource
    private TicketOrderMapper ticketOrderMapper;

    /**
     * 预热单个秒杀票到Redis（动态TTL策略）
     * <p>
     * 库存Key与已购集合Key都缺失时（Redis重启清空），从MySQL快照一次性重建：
     * <ul>
     *   <li>库存 = tb_seckill_ticket.stock（已扣除已支付与已退款）减去在途预订单占用数量；</li>
     *   <li>已购集合 = 有效订单用户 + 在途预订单用户，保证历史买家保留购买资格、待支付用户同时处在集合内；</li>
     *   <li>通过重建Lua原子写入：库存Key只在缺失时写入，已购集合对传入用户幂等SADD。</li>
     * </ul>
     * 仅缺失已购集合Key时补建集合；两Key都存在时只续期TTL，保留Redis当前计数与记录。
     *
     * @param ticketId 票种ID
     */
    public void preloadSeckillStock(Long ticketId) {
        try {
            SeckillTicket seckillTicket = this.getOne(
                new LambdaQueryWrapper<SeckillTicket>()
                    .eq(SeckillTicket::getTicketId, ticketId)
            );

            if (seckillTicket == null) {
                log.warn("[秒杀预热] 秒杀票不存在，ticketId:{}", ticketId);
                return;
            }

            if (seckillTicket.getStock() == null || seckillTicket.getStock() <= 0) {
                log.warn("[秒杀预热] 秒杀票库存为0或未设置，ticketId:{}", ticketId);
                return;
            }

            String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;
            String orderKey = RedisConstants.SECKILL_ORDER_KEY + ticketId;
            long dynamicTtlHours = calculateDynamicTtl(seckillTicket);
            long ttlSeconds = TimeUnit.HOURS.toSeconds(dynamicTtlHours);

            boolean stockExists = Boolean.TRUE.equals(stringRedisTemplate.hasKey(stockKey));
            boolean orderExists = Boolean.TRUE.equals(stringRedisTemplate.hasKey(orderKey));

            if (stockExists && orderExists) {
                stringRedisTemplate.expire(stockKey, dynamicTtlHours, TimeUnit.HOURS);
                stringRedisTemplate.expire(orderKey, dynamicTtlHours, TimeUnit.HOURS);
                log.debug("[秒杀预热] 库存Key与已购集合Key均存在，仅续期TTL - ticketId:{}, TTL:{}小时",
                        ticketId, dynamicTtlHours);
                return;
            }

            List<PreOrder> reservedPreOrders = queryReservedPreOrders(ticketId);
            List<String> buyerIds = collectBuyerIds(ticketId, reservedPreOrders);

            int redisStock = seckillTicket.getStock();
            if (!stockExists) {
                int reservedQuantity = reservedPreOrders.stream()
                        .mapToInt(p -> p.getQuantity() == null ? 0 : p.getQuantity())
                        .sum();
                redisStock = Math.max(0, seckillTicket.getStock() - reservedQuantity);
            }

            List<String> args = new ArrayList<>();
            args.add(String.valueOf(redisStock));
            args.add(String.valueOf(ttlSeconds));
            args.addAll(buyerIds);

            Long created = stringRedisTemplate.execute(
                    seckillRebuildScript,
                    Arrays.asList(stockKey, orderKey),
                    args.toArray(new Object[0]));

            log.warn("[秒杀预热-快照重建] ticketId:{}, DB剩余库存:{}, Redis写入库存:{}, 在途预订单用户:{}, 保留购买资格用户总数:{}, 库存Key新建:{}, TTL:{}小时",
                    ticketId, seckillTicket.getStock(), redisStock,
                    reservedPreOrders.stream().map(PreOrder::getUserId).distinct().count(),
                    buyerIds.size(),
                    created, dynamicTtlHours);

        } catch (Exception e) {
            log.error("[秒杀预热失败] ticketId:{}, error:{}", ticketId, e.getMessage(), e);
        }
    }

    /**
     * 查询占用Redis库存的在途预订单（按用户汇总数量）
     */
    private List<PreOrder> queryReservedPreOrders(Long ticketId) {
        List<PreOrder> rows = preOrderMapper.selectList(new QueryWrapper<PreOrder>()
                .select("user_id", "SUM(quantity) AS quantity")
                .eq("ticket_id", ticketId)
                .in("status", RESERVED_PREORDER_STATUSES)
                .groupBy("user_id"));
        return rows == null ? List.of() : rows;
    }

    /**
     * 汇总应写入已购集合的用户：有效订单用户与在途预订单用户取并集
     */
    private List<String> collectBuyerIds(Long ticketId, List<PreOrder> reservedPreOrders) {
        Set<String> buyerIds = new LinkedHashSet<>();
        for (PreOrder preOrder : reservedPreOrders) {
            if (preOrder.getUserId() != null) {
                buyerIds.add(String.valueOf(preOrder.getUserId()));
            }
        }
        List<TicketOrder> validOrders = ticketOrderMapper.selectList(new QueryWrapper<TicketOrder>()
                .select("user_id")
                .eq("ticket_id", ticketId)
                .in("status", ACTIVE_ORDER_STATUSES)
                .groupBy("user_id"));
        if (validOrders != null) {
            for (TicketOrder order : validOrders) {
                if (order.getUserId() != null) {
                    buyerIds.add(String.valueOf(order.getUserId()));
                }
            }
        }
        return new ArrayList<>(buyerIds);
    }

    /**
     * 动态计算库存键TTL（基于活动结束时间）
     *
     * 策略：
     * 1. 优先使用 endTime - now（活动剩余时间 + 缓冲区）
     * 2. 如果 endTime 为空或已过期，使用最小安全TTL（48小时）
     * 3. 确保TTL >= 48小时，避免频繁过期导致的热点问题
     *
     * @param seckillTicket 秒杀票实体
     * @return TTL（小时）
     */
    private long calculateDynamicTtl(SeckillTicket seckillTicket) {
        final long MIN_TTL_HOURS = 48L;  // 最小TTL保障
        final long BUFFER_HOURS = 6L;     // 活动结束后缓冲时间

        try {
            java.time.LocalDateTime endTime = seckillTicket.getEndTime();

            if (endTime != null) {
                long remainingMillis = java.time.Duration.between(java.time.LocalDateTime.now(), endTime).toMillis();
                long remainingHours = TimeUnit.MILLISECONDS.toHours(remainingMillis) + BUFFER_HOURS;

                if (remainingHours > MIN_TTL_HOURS) {
                    log.debug("[动态TTL计算] 基于活动结束时间，ticketId:{}, 剩余:{}小时, 最终TTL:{}小时",
                            seckillTicket.getTicketId(), remainingHours - BUFFER_HOURS, remainingHours);
                    return remainingHours;
                } else if (remainingHours > 0) {
                    log.info("[动态TTL计算] 活动即将结束，使用最小TTL保障，ticketId:{}, 剩余:{}小时, 最终TTL:{}小时",
                            seckillTicket.getTicketId(), remainingHours - BUFFER_HOURS, MIN_TTL_HOURS);
                    return MIN_TTL_HOURS;
                }
            }

            log.info("[动态TTL计算] 无法获取结束时间或活动已结束，使用默认TTL，ticketId:{}, TTL:{}小时",
                    seckillTicket.getTicketId(), MIN_TTL_HOURS);
            return MIN_TTL_HOURS;

        } catch (Exception e) {
            log.warn("[动态TTL计算] 异常，使用默认TTL，ticketId:{}, error:{}", seckillTicket.getTicketId(), e.getMessage());
            return MIN_TTL_HOURS;
        }
    }

    /**
     * 预热所有秒杀票到Redis（系统启动时调用）
     * <p>
     * 逐个委托给 {@link #preloadSeckillStock(Long)}：两个Key均缺失时从MySQL快照重建，
     * 已存在时只续期TTL并保留当前计数与已购记录。
     */
    public void preloadAllSeckillTickets() {
        try {
            List<SeckillTicket> allTickets = this.list(new LambdaQueryWrapper<>());

            if (allTickets == null || allTickets.isEmpty()) {
                log.info("[批量预热] 没有找到秒杀票");
                return;
            }

            int successCount = 0;
            for (SeckillTicket ticket : allTickets) {
                if (ticket.getTicketId() != null && ticket.getStock() != null && ticket.getStock() > 0) {
                    preloadSeckillStock(ticket.getTicketId());
                    successCount++;
                }
            }

            log.info("[批量预热完成] 总计:{}个秒杀票，已处理:{}个", allTickets.size(), successCount);

        } catch (Exception e) {
            log.error("[批量预热失败] error:{}", e.getMessage(), e);
        }
    }

    /**
     * 刷新指定秒杀票的Redis库存（管理员修改库存后调用）
     *
     * 核心策略：DB + Redis 双写保证一致性
     *
     * 执行流程：
     *   Step 1: 更新数据库库存（确保DB是权威数据源）
     *   Step 2: 同步Redis缓存（使用较长TTL避免频繁预热）
     *   Step 3: 记录操作日志（便于审计和问题排查）
     *
     * @param ticketId 票种ID
     * @param newStock 新库存数量
     */
    public void refreshSeckillStock(Long ticketId, Integer newStock) {
        try {
            String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;

            if (newStock == null || newStock < 0) {
                log.warn("[刷新库存] 无效库存值，ticketId:{}, newStock:{}", ticketId, newStock);
                return;
            }

            // Step 1: 更新数据库（双写策略：DB优先）
            SeckillTicket seckillTicket = this.getOne(
                new LambdaQueryWrapper<SeckillTicket>()
                    .eq(SeckillTicket::getTicketId, ticketId)
            );

            if (seckillTicket != null) {
                // 只有当DB中的库存与新值不同时才更新（避免无效写操作）
                if (!newStock.equals(seckillTicket.getStock())) {
                    Integer oldStock = seckillTicket.getStock();
                    seckillTicket.setStock(newStock);
                    boolean dbUpdated = this.updateById(seckillTicket);
                    if (dbUpdated) {
                        log.info("[刷新库存-DB更新成功] ticketId:{}, 旧库存:{} → 新库存:{}",
                                ticketId, oldStock, newStock);
                    } else {
                        log.error("[刷新库存-DB更新失败] ticketId:{}, newStock:{}", ticketId, newStock);
                        return;  // DB更新失败则不更新Redis，保持一致
                    }
                }
            }

            // Step 2: 同步Redis缓存（使用动态TTL）
            long dynamicTtlHours = (seckillTicket != null)
                    ? calculateDynamicTtl(seckillTicket)
                    : 48L;  // 默认48小时

            stringRedisTemplate.opsForValue().set(
                stockKey,
                newStock.toString(),
                dynamicTtlHours,
                TimeUnit.HOURS
            );

            log.info("[刷新库存成功] ticketId:{}, 新库存:{}, TTL:{}小时, key:{}, DB+Redis双写完成",
                    ticketId, newStock, dynamicTtlHours, stockKey);

        } catch (Exception e) {
            log.error("[刷新库存失败] ticketId:{}, error:{}", ticketId, e.getMessage(), e);
        }
    }

    /**
     * 仅同步Redis缓存（DB已由调用方更新）
     *
     * 使用场景：
     * - AdminServiceImpl.updateSeckillTicket() 中，DB已通过updateById()更新
     * - 其他已知DB已是最新的场景
     *
     * 与 refreshSeckillStock() 的区别：
     * - refreshSeckillStock(): DB + Redis 双写（完整一致性保证）
     * - refreshSeckillStockToRedis(): 仅更新Redis（DB已由外部更新）
     *
     * @param ticketId 票种ID
     * @param newStock 新库存数量（应与DB中的值一致）
     */
    public void refreshSeckillStockToRedis(Long ticketId, Integer newStock) {
        try {
            String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;

            if (newStock == null || newStock < 0) {
                log.warn("[刷新Redis库存] 无效库存值, ticketId:{}, newStock:{}", ticketId, newStock);
                return;
            }

            SeckillTicket seckillTicket = this.getOne(
                new LambdaQueryWrapper<SeckillTicket>()
                    .eq(SeckillTicket::getTicketId, ticketId)
            );

            long dynamicTtlHours = (seckillTicket != null)
                    ? calculateDynamicTtl(seckillTicket)
                    : 48L;

            stringRedisTemplate.opsForValue().set(
                stockKey,
                newStock.toString(),
                dynamicTtlHours,
                TimeUnit.HOURS
            );

            log.info("[刷新Redis库存成功] ticketId:{}, 新库存:{}, TTL:{}小时, key:{}",
                    ticketId, newStock, dynamicTtlHours, stockKey);

        } catch (Exception e) {
            log.error("[刷新Redis库存失败] ticketId:{}, error:{}", ticketId, e.getMessage(), e);
        }
    }

    /**
     * 获取Redis中当前库存（用于调试和管理）
     *
     * @param ticketId 票种ID
     * @return 当前Redis库存，如果不存在返回null
     */
    public Integer getRedisStock(Long ticketId) {
        try {
            String stockKey = RedisConstants.SECKILL_STOCK_KEY + ticketId;
            String stockStr = stringRedisTemplate.opsForValue().get(stockKey);

            if (stockStr == null) {
                return null;
            }

            return Integer.parseInt(stockStr);
        } catch (NumberFormatException e) {
            log.error("[获取Redis库存] 格式错误，ticketId:{}", ticketId);
            return null;
        }
    }
}
