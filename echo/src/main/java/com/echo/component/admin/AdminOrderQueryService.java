package com.echo.component.admin;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.echo.constants.AppMessages;
import com.echo.dto.PageResult;
import com.echo.dto.PageQuery;
import com.echo.dto.Result;
import com.echo.entity.SeckillTicket;
import com.echo.entity.Show;
import com.echo.entity.Ticket;
import com.echo.entity.TicketOrder;
import com.echo.entity.User;
import com.echo.enums.OrderStatus;
import com.echo.service.ISeckillTicketService;
import com.echo.service.IShowService;
import com.echo.service.ITicketOrderService;
import com.echo.service.ITicketService;
import com.echo.service.IUserService;
import com.echo.utils.OrderUtils;
import com.echo.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 管理端订单查询协作者：订单列表缓存分页、订单详情装配、订单导出与仪表盘统计。
 * <p>
 * 从 AdminServiceImpl 拆出，管理端服务仅负责入口鉴权与事务编排。
 *
 * @author echo
 */
@Slf4j
@Component
public class AdminOrderQueryService {

    @Resource
    private ITicketOrderService ticketOrderService;

    @Resource
    private ITicketService ticketService;

    @Resource
    private ISeckillTicketService seckillTicketService;

    @Resource
    private IUserService userService;

    @Resource
    private IShowService showService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private boolean isAdmin() {
        return UserHolder.getAdmin() != null;
    }

    public Result<?> listOrders(Integer status, String keyword, String userName, PageQuery pageQuery) {
        if (!isAdmin()) {
            return Result.fail(AppMessages.PERMISSION_ADMIN_REQUIRED);
        }

        // 缓存键必须覆盖所有影响结果的查询维度（含每页条数），
        // 否则先以 size=10 落缓存后，size=50 的请求会拿到同一份结果
        String cacheKey = String.format("admin:orders:%d:%s:%d:%d:%s:%s",
                status != null ? status : -1,
                keyword != null ? keyword : "",
                pageQuery.getCurrent(),
                pageQuery.getSize(),
                pageQuery.getSortBy() != null ? pageQuery.getSortBy() : "",
                pageQuery.getSortOrder() != null ? pageQuery.getSortOrder() : "");

        try {
            String cachedJson = stringRedisTemplate.opsForValue().get(cacheKey);
            if (cachedJson != null && !cachedJson.isEmpty()) {
                log.debug("[管理] 从缓存获取订单列表，key:{}", cacheKey);
                return Result.ok(com.alibaba.fastjson.JSON.parseObject(cachedJson, Map.class));
            }
        } catch (Exception e) {
            log.warn("[管理] 缓存读取失败，将查询数据库，error:{}", e.getMessage());
        }

        QueryWrapper<TicketOrder> wrapper = new QueryWrapper<>();
        if (status != null) {
            wrapper.eq("status", status);
        }
        if (keyword != null && !keyword.isBlank()) {
            try {
                wrapper.eq("id", Long.valueOf(keyword))
                        .or()
                        .eq("user_id", Long.valueOf(keyword));
            } catch (NumberFormatException ignored) {
            }
        }
        if (userName != null && !userName.isBlank()) {
            QueryWrapper<User> userQuery = new QueryWrapper<>();
            userQuery.like("nick_name", userName);
            List<User> users = userService.list(userQuery);
            if (!users.isEmpty()) {
                List<Long> userIds = users.stream().map(User::getId).toList();
                wrapper.in("user_id", userIds);
            } else {
                wrapper.apply("1=0");
            }
        }

        String sortBy = pageQuery.getSortBy();
        String sortOrder = pageQuery.getSortOrder();

        if (sortBy != null && !sortBy.isBlank()) {
            boolean asc = "asc".equalsIgnoreCase(sortOrder);
            switch (sortBy) {
                case "id":
                    wrapper.orderBy(true, asc, "id");
                    break;
                case "userId":
                    wrapper.orderBy(true, asc, "user_id");
                    break;
                case "status":
                    wrapper.orderBy(true, asc, "status");
                    break;
                case "createTime":
                    wrapper.orderBy(true, asc, "create_time");
                    break;
                case "payTime":
                    wrapper.orderBy(true, asc, "pay_time");
                    break;
                default:
                    wrapper.orderByDesc("create_time");
                    break;
            }
        } else {
            wrapper.orderByDesc("create_time");
        }

        Page<TicketOrder> page = ticketOrderService.page(pageQuery.toTypedPage(), wrapper);
        List<Map<String, Object>> enrichedRecords = enrichOrderRecords(page.getRecords());

        PageResult<Map<String, Object>> result =
                PageResult.of(enrichedRecords, page.getTotal(), (int) page.getCurrent(), (int) page.getSize());

        try {
            stringRedisTemplate.opsForValue().set(cacheKey,
                    com.alibaba.fastjson.JSON.toJSONString(result),
                    3, TimeUnit.MINUTES);
            log.debug("[管理] 订单列表已缓存，key:{}, TTL:3分钟", cacheKey);
        } catch (Exception e) {
            log.warn("[管理] 缓存写入失败，不影响业务，error:{}", e.getMessage());
        }

        return Result.ok(result);
    }

    public Result<?> getOrderDetail(Long orderId) {
        if (!isAdmin()) {
            return Result.fail(AppMessages.PERMISSION_ADMIN_REQUIRED);
        }

        TicketOrder order = ticketOrderService.getById(orderId);
        if (order == null) {
            log.warn("[管理] 订单详情查询失败，订单不存在，orderId:{}", orderId);
            return Result.fail(AppMessages.ORDER_NOT_EXIST);
        }

        Map<String, Object> detail = enrichOrderRecords(List.of(order)).get(0);
        log.info("[管理] 订单详情查询成功，orderId:{}, userId:{}", orderId, order.getUserId());
        return Result.ok(detail);
    }

    public Result<?> dashboard() {
        if (!isAdmin()) {
            return Result.fail(AppMessages.PERMISSION_ADMIN_REQUIRED);
        }

        Map<String, Object> baseStats = getBaseStatistics();
        long todayOrderCount = getTodayOrderCount();
        List<Map<String, Object>> topShows = getTopShowsBySales();

        Map<String, Object> result = new HashMap<>(baseStats);
        result.put("todayOrderCount", todayOrderCount);
        result.put("topShows", topShows);
        return Result.ok(result);
    }

    public Result<?> exportOrders(Integer status) {
        if (!isAdmin()) {
            return Result.fail(AppMessages.PERMISSION_ADMIN_REQUIRED);
        }

        final int MAX_EXPORT_LIMIT = 10000;

        QueryWrapper<TicketOrder> query = new QueryWrapper<>();
        if (status != null) {
            query.eq("status", status);
        }
        query.orderByDesc("create_time");

        long totalCount = ticketOrderService.count(query);

        if (totalCount > MAX_EXPORT_LIMIT) {
            log.warn("[管理] [导出限制] 订单总数{}超过最大导出限制{}，已自动截断",
                    totalCount, MAX_EXPORT_LIMIT);

            Map<String, Object> limitWarning = new HashMap<>();
            limitWarning.put("success", true);
            limitWarning.put("message", String.format(
                    "订单总数 %d 条超过单次导出上限 %d 条，已自动截断为最近 %d 条数据。如需导出全部数据，请按状态分批导出。",
                    totalCount, MAX_EXPORT_LIMIT, MAX_EXPORT_LIMIT));
            limitWarning.put("total_count", totalCount);
            limitWarning.put("exported_count", MAX_EXPORT_LIMIT);
            limitWarning.put("limit_reached", true);

            Page<TicketOrder> page = new Page<>(1, MAX_EXPORT_LIMIT);
            Page<TicketOrder> orderPage = ticketOrderService.page(page, query);
            limitWarning.put("data", buildCsvContent(orderPage.getRecords()));
            return Result.ok(limitWarning);
        }

        List<TicketOrder> orders = ticketOrderService.list(query);
        log.info("[管理] 导出订单数据，共{}条（未超限）", orders.size());
        return Result.ok(buildCsvContent(orders));
    }

    /**
     * 将订单实体装配为管理端展示结构（合并用户、票种、演出信息，并按状态输出核销码）
     */
    private List<Map<String, Object>> enrichOrderRecords(List<TicketOrder> orders) {
        List<Long> userIds = orders.stream()
                .map(TicketOrder::getUserId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, User> userMap = userIds.isEmpty() ? Collections.emptyMap()
                : userService.listByIds(userIds).stream()
                        .collect(Collectors.toMap(User::getId, u -> u));

        List<Long> ticketIds = orders.stream()
                .map(TicketOrder::getTicketId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, Ticket> ticketMap = ticketIds.isEmpty() ? Collections.emptyMap()
                : ticketService.listByIds(ticketIds).stream()
                        .collect(Collectors.toMap(Ticket::getId, t -> t));
        Map<Long, SeckillTicket> seckillTicketMap = ticketIds.isEmpty() ? Collections.emptyMap()
                : seckillTicketService.listByIds(ticketIds).stream()
                        .collect(Collectors.toMap(SeckillTicket::getTicketId, st -> st));

        Set<Long> showIdSet = new HashSet<>();
        ticketMap.values().forEach(t -> { if (t.getShowId() != null) { showIdSet.add(t.getShowId()); } });
        seckillTicketMap.values().forEach(st -> {
            Ticket linked = ticketMap.get(st.getTicketId());
            if (linked != null && linked.getShowId() != null) { showIdSet.add(linked.getShowId()); }
        });
        Map<Long, Show> showMap = showIdSet.isEmpty() ? Collections.emptyMap()
                : showService.listByIds(showIdSet).stream()
                        .collect(Collectors.toMap(Show::getId, s -> s));

        return orders.stream().map(order -> {
            Map<String, Object> map = new HashMap<>();
            map.put("id", order.getId());
            map.put("userId", order.getUserId());
            map.put("ticketId", order.getTicketId());
            map.put("payType", order.getPayType());
            map.put("status", order.getStatus());
            map.put("createTime", order.getCreateTime());
            map.put("payTime", order.getPayTime());
            map.put("useTime", order.getUseTime());
            map.put("refundTime", order.getRefundTime());

            if (OrderStatus.isPostPayment(order.getStatus()) && order.getVerificationCode() != null) {
                map.put("verificationCode", order.getVerificationCode());
                log.debug("[管理端] 订单核销码 - orderId:{}, code:{}", order.getId(), OrderUtils.maskCode(order.getVerificationCode()));
            }

            User user = userMap.get(order.getUserId());
            map.put("userName", user != null ? user.getNickName() : "未知用户");

            try {
                Ticket ticket = ticketMap.get(order.getTicketId());
                // 金额口径与用户端一致：payValue=实付总额（快照单价×数量-积分抵扣），actualValue=原价总额
                int quantity = order.getQuantity() != null ? order.getQuantity() : 1;
                long pointsDiscount = order.getPointsDiscount() != null ? order.getPointsDiscount() : 0L;
                long unitPrice;
                long actualUnitPrice;
                if (ticket != null) {
                    map.put("ticketTitle", ticket.getTitle());
                    unitPrice = order.getPayValue() != null && order.getPayValue() > 0
                            ? order.getPayValue() : (ticket.getPayValue() != null ? ticket.getPayValue() : 0L);
                    actualUnitPrice = order.getActualValue() != null && order.getActualValue() > 0
                            ? order.getActualValue() : (ticket.getActualValue() != null ? ticket.getActualValue() : 0L);
                    Show show = showMap.get(ticket.getShowId());
                    map.put("showName", show != null ? show.getName() : "");
                } else {
                    SeckillTicket seckillTicket = seckillTicketMap.get(order.getTicketId());
                    Ticket seckillLinkedTicket = seckillTicket != null ? ticketMap.get(seckillTicket.getTicketId()) : null;
                    if (seckillLinkedTicket != null) {
                        map.put("ticketTitle", seckillLinkedTicket.getTitle());
                        unitPrice = order.getPayValue() != null && order.getPayValue() > 0
                                ? order.getPayValue() : (seckillLinkedTicket.getPayValue() != null ? seckillLinkedTicket.getPayValue() : 0L);
                        actualUnitPrice = order.getActualValue() != null && order.getActualValue() > 0
                                ? order.getActualValue() : (seckillLinkedTicket.getActualValue() != null ? seckillLinkedTicket.getActualValue() : 0L);
                        Show show = showMap.get(seckillLinkedTicket.getShowId());
                        map.put("showName", show != null ? show.getName() : "");
                    } else {
                        map.put("ticketTitle", seckillTicket != null ? "秒杀票" : "未知票种");
                        unitPrice = order.getPayValue() != null ? order.getPayValue() : 0L;
                        actualUnitPrice = order.getActualValue() != null ? order.getActualValue() : 0L;
                        map.put("showName", "");
                    }
                }
                map.put("quantity", quantity);
                map.put("unitPrice", unitPrice);
                map.put("usePoints", order.getUsePoints() != null ? order.getUsePoints() : 0);
                map.put("pointsDiscount", pointsDiscount);
                map.put("payValue", Math.max(0L, unitPrice * quantity - pointsDiscount));
                map.put("actualValue", actualUnitPrice * quantity);
            } catch (Exception e) {
                map.put("ticketTitle", "未知票种");
                map.put("payValue", 0);
                map.put("actualValue", 0);
                map.put("showName", "");
            }

            return map;
        }).toList();
    }

    private Map<String, Object> getBaseStatistics() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("showCount", showService.count());
        stats.put("ticketCount", ticketService.count());
        stats.put("orderCount", ticketOrderService.count());
        stats.put("userCount", userService.count());
        return stats;
    }

    private long getTodayOrderCount() {
        QueryWrapper<TicketOrder> todayQuery = new QueryWrapper<>();
        todayQuery.ge("create_time", LocalDateTime.now().withHour(0).withMinute(0).withSecond(0));
        return ticketOrderService.count(todayQuery);
    }

    private List<Map<String, Object>> getTopShowsBySales() {
        QueryWrapper<TicketOrder> queryWrapper = new QueryWrapper<>();
        queryWrapper.in("status", 2, 3)
                .select("ticket_id, COUNT(*) as sales_count")
                .groupBy("ticket_id")
                .orderByDesc("sales_count")
                .last("LIMIT 10");

        List<Map<String, Object>> dbResult = ticketOrderService.listMaps(queryWrapper);

        return dbResult.stream().map(row -> {
            Map<String, Object> map = new HashMap<>();
            Object ticketIdObj = row.get("ticket_id");
            Long ticketId = ticketIdObj instanceof Number ? ((Number) ticketIdObj).longValue() : null;

            map.put("ticketId", ticketId);
            map.put("count", row.get("sales_count"));

            if (ticketId != null) {
                try {
                    Ticket ticket = ticketService.getById(ticketId);
                    if (ticket != null) {
                        map.put("ticketTitle", ticket.getTitle());
                        Show show = showService.getById(ticket.getShowId());
                        map.put("showName", show != null ? show.getName() : "未知演出");
                    } else {
                        map.put("ticketTitle", "未知票种");
                        map.put("showName", "未知演出");
                    }
                } catch (Exception ex) {
                    map.put("ticketTitle", "未知票种");
                    map.put("showName", "未知演出");
                }
            } else {
                map.put("ticketTitle", "未知票种");
                map.put("showName", "未知演出");
            }

            return map;
        }).toList();
    }

    private String buildCsvContent(List<TicketOrder> orders) {
        StringBuilder sb = new StringBuilder();
        sb.append("订单ID,用户ID,票种ID,支付方式,状态,创建时间,支付时间,核销时间,退款时间\n");

        for (TicketOrder o : orders) {
            sb.append(o.getId()).append(",")
                    .append(o.getUserId()).append(",")
                    .append(o.getTicketId()).append(",")
                    .append(o.getPayType() != null ? o.getPayType() : "").append(",")
                    .append(o.getStatus() != null ? o.getStatus() : "").append(",")
                    .append(o.getCreateTime() != null ? o.getCreateTime() : "").append(",")
                    .append(o.getPayTime() != null ? o.getPayTime() : "").append(",")
                    .append(o.getUseTime() != null ? o.getUseTime() : "").append(",")
                    .append(o.getRefundTime() != null ? o.getRefundTime() : "").append("\n");
        }

        return sb.toString();
    }
}
