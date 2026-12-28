package com.echo.component.order;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.echo.constants.AppMessages;
import com.echo.dto.Result;
import com.echo.dto.UserDTO;
import com.echo.entity.PreOrder;
import com.echo.entity.Seat;
import com.echo.entity.Show;
import com.echo.entity.Ticket;
import com.echo.entity.TicketOrder;
import com.echo.entity.User;
import com.echo.enums.OrderStatus;
import com.echo.mapper.TicketOrderMapper;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.IShowService;
import com.echo.service.ITicketService;
import com.echo.service.IUserService;
import com.echo.utils.OrderUtils;
import com.echo.utils.RedisConstants;
import com.echo.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 订单查询与展示协作者：我的订单分页装配、订单详情（含待支付缓存订单）、金额快照解析。
 * <p>
 * 从 TicketOrderServiceImpl 拆出，只负责读路径与展示字段组装。
 *
 * @author echo
 */
@Slf4j
@Component
public class OrderQueryService {

    private static final String VERIFY_CODE_KEY = "verify:code:";

    @Resource
    private TicketOrderMapper ticketOrderMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ITicketService ticketService;

    @Resource
    private IShowService showService;

    @Resource
    private IUserService userService;

    @Resource
    private ISeatService seatService;

    @Resource
    private IPreOrderService preOrderService;

    @Resource
    private OrderVerificationService orderVerificationService;

    /**
     * 查询当前用户订单列表（分页，含票种、演出、座位与核销码补全）
     */
    public Result<?> queryMyOrders(Integer status, Integer current, Integer size) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail(AppMessages.PERMISSION_USER_LOGIN_REQUIRED);
        }
        Long userId = user.getId();

        int pageSize = (size != null && size > 0) ? size : 10;
        QueryWrapper<TicketOrder> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId)
                .eq(status != null && status >= 0, "status", status)
                .orderByDesc("create_time");
        Page<TicketOrder> page = ticketOrderMapper.selectPage(
                new Page<>(current != null ? current : 1, pageSize), queryWrapper);

        List<TicketOrder> records = page.getRecords();
        if (records.isEmpty()) {
            return Result.ok(page);
        }

        List<Long> ticketIds = records.stream()
                .map(TicketOrder::getTicketId)
                .toList();
        Map<Long, Ticket> ticketMap = ticketService.listByIds(ticketIds).stream()
                .collect(Collectors.toMap(Ticket::getId, Function.identity()));

        List<Long> showIds = ticketMap.values().stream()
                .map(Ticket::getShowId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, Show> showMap = showIds.isEmpty() ? Collections.emptyMap()
                : showService.listByIds(showIds).stream()
                        .collect(Collectors.toMap(Show::getId, Function.identity()));

        User currentUser = userService.getById(userId);
        String userName = currentUser != null ? currentUser.getNickName() : null;

        // 批量查询本页订单的座位，消除逐个订单查询的 N+1 问题
        List<Long> seatOrderIds = records.stream()
                .filter(o -> {
                    Ticket t = ticketMap.get(o.getTicketId());
                    return t != null && Boolean.TRUE.equals(t.getHasSeats());
                })
                .map(TicketOrder::getId)
                .filter(Objects::nonNull)
                .toList();
        Map<Long, List<Seat>> seatsByOrderId = new HashMap<>();
        boolean batchSeatQueryFailed = false;
        if (!seatOrderIds.isEmpty()) {
            try {
                for (Seat seat : seatService.list(new QueryWrapper<Seat>().in("order_id", seatOrderIds))) {
                    if (seat.getOrderId() != null) {
                        seatsByOrderId.computeIfAbsent(seat.getOrderId(), k -> new ArrayList<>()).add(seat);
                    }
                }
            } catch (Exception e) {
                batchSeatQueryFailed = true;
                log.warn("[订单列表] 批量查询座位失败，回退逐单查询, error:{}", e.getMessage());
            }
        }

        for (TicketOrder order : records) {
            order.setUserName(userName);

            Ticket ticket = ticketMap.get(order.getTicketId());
            if (ticket != null) {
                order.setTicketTitle(ticket.getTitle());
                order.setShowId(ticket.getShowId());

                int quantity = order.getQuantity() != null ? order.getQuantity() : 1;
                long unitPrice = resolveUnitPrice(order, ticket);
                long usedDiscount = order.getPointsDiscount() != null ? order.getPointsDiscount() : 0L;
                long totalPrice = Math.max(0L, unitPrice * quantity - usedDiscount);

                order.setPayValue(totalPrice);
                order.setActualValue(resolveActualValue(order, ticket));

                Show show = showMap.get(ticket.getShowId());
                if (show != null) {
                    order.setShowName(show.getName());
                }

                if (ticket.getHasSeats() != null && ticket.getHasSeats()) {
                    try {
                        List<Seat> orderSeats;
                        if (batchSeatQueryFailed) {
                            orderSeats = seatService.list(new QueryWrapper<Seat>().eq("order_id", order.getId()));
                        } else {
                            orderSeats = seatsByOrderId.getOrDefault(order.getId(), Collections.emptyList());
                        }

                        if (!orderSeats.isEmpty()) {
                            List<Map<String, Object>> seatInfoList = new ArrayList<>();
                            for (Seat seat : orderSeats) {
                                Map<String, Object> seatInfo = new HashMap<>();
                                seatInfo.put("id", seat.getId());
                                seatInfo.put("area", seat.getArea());
                                seatInfo.put("rowNum", seat.getRowNum());
                                seatInfo.put("colNum", seat.getColNum());
                                seatInfo.put("seatLabel", getSeatLabel(seat));
                                seatInfoList.add(seatInfo);
                            }
                            order.setSeatInfoList(seatInfoList);
                            log.debug("[订单列表] orderId:{}, 座位数量:{}", order.getId(), orderSeats.size());
                        }
                    } catch (Exception e) {
                        log.warn("[订单列表] 查询座位信息失败，orderId:{}, error:{}", order.getId(), e.getMessage());
                    }
                }

                log.debug("[订单列表] orderId:{}, quantity:{}, unitPrice:{}, totalPrice:{}",
                        order.getId(), quantity, unitPrice, totalPrice);

                if (OrderStatus.isPostPayment(order.getStatus())) {
                    if (order.getVerificationCode() == null || order.getVerificationCode().isEmpty()) {
                        log.warn("[订单列表] [警告] 订单已支付但无核销码，开始自动修复 - orderId:{}", order.getId());
                        try {
                            String newCode = orderVerificationService.generateVerificationCode();
                            order.setVerificationCode(newCode);
                            boolean updateSuccess = ticketOrderMapper.updateById(order) > 0;

                            if (updateSuccess) {
                                stringRedisTemplate.opsForValue().set(
                                        VERIFY_CODE_KEY + newCode,
                                        order.getId().toString() + ":0",
                                        30,
                                        TimeUnit.DAYS
                                );
                                log.info("[订单列表] [成功] 自动修复成功 - orderId:{}, 新核销码:{}", order.getId(), OrderUtils.maskCode(newCode));
                            }
                        } catch (Exception e) {
                            log.error("[订单列表] [失败] 自动修复失败 - orderId:{}, error:{}", order.getId(), e.getMessage());
                        }
                    } else {
                        log.debug("[订单列表] 核销码 - orderId:{}, code:{}", order.getId(), OrderUtils.maskCode(order.getVerificationCode()));
                    }
                }
            }
        }

        page.setRecords(records);
        return Result.ok(page);
    }

    /**
     * 用户查询单个订单（正式订单或 TEMP_ 待支付预订单）
     */
    public Result<?> getOrderById(String orderId) {
        log.info("[查询订单] 开始查询订单详情，orderId:{}", orderId);

        UserDTO user = UserHolder.getUser();
        if (user == null) {
            log.warn("[查询拒绝] 用户未登录");
            return Result.fail(AppMessages.PERMISSION_USER_LOGIN_REQUIRED);
        }

        if (orderId.startsWith("TEMP_")) {
            return queryPendingOrderFromCache(orderId, user.getId());
        }

        Long numericOrderId;
        try {
            numericOrderId = Long.parseLong(orderId);
        } catch (NumberFormatException e) {
            log.error("[查询订单] 订单ID格式错误，既不是TEMP_前缀也不是数字，orderId:{}", orderId);
            return Result.fail(AppMessages.ORDER_NOT_EXIST_OR_EXPIRED);
        }

        TicketOrder order = ticketOrderMapper.selectById(numericOrderId);
        if (order == null) {
            log.warn("[查询失败] 订单不存在，orderId:{}", orderId);
            log.info("[查询订单] 订单可能正在MQ处理中，返回'处理中'状态，建议前端1-2秒后重试");

            Map<String, Object> pendingResult = new HashMap<>();
            pendingResult.put("id", orderId);
            pendingResult.put("status", 0);
            pendingResult.put("message", "订单正在处理中，请稍后刷新查看");
            pendingResult.put("retryAfter", 1000);
            return Result.ok(pendingResult);
        }

        if (!order.getUserId().equals(user.getId())) {
            log.warn("[查询拒绝] 无权查看他人订单，orderId:{}, userId:{}", orderId, user.getId());
            return Result.fail(AppMessages.ORDER_NO_PERMISSION);
        }

        Ticket ticket = ticketService.getById(order.getTicketId());
        if (ticket != null) {
            Map<String, Object> orderDetail = new HashMap<>();
            orderDetail.put("id", order.getId());
            orderDetail.put("userId", order.getUserId());
            orderDetail.put("ticketId", order.getTicketId());
            orderDetail.put("status", order.getStatus());
            orderDetail.put("createTime", order.getCreateTime());
            orderDetail.put("payTime", order.getPayTime());
            orderDetail.put("ticketTitle", ticket.getTitle());

            int quantity = order.getQuantity() != null ? order.getQuantity() : 1;
            long unitPrice = resolveUnitPrice(order, ticket);
            long pointsDiscount = order.getPointsDiscount() != null ? order.getPointsDiscount() : 0L;
            long totalPrice = Math.max(0L, unitPrice * quantity - pointsDiscount);
            orderDetail.put("quantity", quantity);
            orderDetail.put("unitPrice", unitPrice);
            orderDetail.put("payValue", totalPrice);

            if (OrderStatus.isPostPayment(order.getStatus())) {
                if (order.getVerificationCode() != null && !order.getVerificationCode().isEmpty()) {
                    orderDetail.put("verificationCode", order.getVerificationCode());
                    log.info("[查询订单] [成功] 返回核销码 - orderId:{}, code:{}", orderId, OrderUtils.maskCode(order.getVerificationCode()));
                } else {
                    log.warn("[查询订单] [警告] 订单已支付但无核销码，开始自动修复 - orderId:{}, status:{}", orderId, order.getStatus());
                    try {
                        String newCode = orderVerificationService.generateVerificationCode();
                        order.setVerificationCode(newCode);
                        boolean updateSuccess = ticketOrderMapper.updateById(order) > 0;

                        if (updateSuccess) {
                            stringRedisTemplate.opsForValue().set(
                                    VERIFY_CODE_KEY + newCode,
                                    orderId + ":0",
                                    30,
                                    TimeUnit.DAYS
                            );
                            orderDetail.put("verificationCode", newCode);
                            log.info("[查询订单] [成功] 自动修复成功 - orderId:{}, 新核销码:{}", orderId, OrderUtils.maskCode(newCode));
                        } else {
                            log.error("[查询订单] [失败] 自动修复失败（数据库保存失败） - orderId:{}", orderId);
                        }
                    } catch (Exception e) {
                        log.error("[查询订单] [异常] 自动修复异常 - orderId:{}, error:{}", orderId, e.getMessage(), e);
                    }
                }
            }

            if (ticket.getHasSeats() != null && ticket.getHasSeats()) {
                try {
                    List<Seat> seatsForOrder = seatService.list(new QueryWrapper<Seat>().eq("order_id", order.getId()));
                    if (!seatsForOrder.isEmpty()) {
                        List<Map<String, Object>> seatInfoListForDetail = new ArrayList<>();
                        for (Seat seat : seatsForOrder) {
                            Map<String, Object> seatInfo = new HashMap<>();
                            seatInfo.put("id", seat.getId());
                            seatInfo.put("area", seat.getArea());
                            seatInfo.put("rowNum", seat.getRowNum());
                            seatInfo.put("colNum", seat.getColNum());
                            seatInfo.put("seatLabel", getSeatLabel(seat));
                            seatInfoListForDetail.add(seatInfo);
                        }
                        orderDetail.put("seatInfoList", seatInfoListForDetail);
                        log.debug("[查询订单详情] orderId:{}, 座位数量:{}", orderId, seatsForOrder.size());
                    }
                } catch (Exception e) {
                    log.warn("[查询订单详情] 查询座位信息失败，orderId:{}, error:{}", orderId, e.getMessage());
                }
            }

            log.info("[查询成功] orderId:{}, 状态:{}, 数量:{}, 总价:{}",
                    orderId, order.getStatus(), quantity, totalPrice);
            return Result.ok(orderDetail);
        }

        log.info("[查询成功] orderId:{}, 状态:{}", order.getStatus());
        return Result.ok(order);
    }

    /**
     * 成交单价：优先读取订单快照 pay_value，历史未回填/为 0 时回落票种当前价
     */
    public long resolveUnitPrice(TicketOrder order, Ticket ticket) {
        if (order != null && order.getPayValue() != null && order.getPayValue() > 0) {
            return order.getPayValue();
        }
        return ticket != null && ticket.getPayValue() != null ? ticket.getPayValue() : 0L;
    }

    /**
     * 原价单价：优先读取订单快照 actual_value，缺失时回落票种当前价
     */
    public Long resolveActualValue(TicketOrder order, Ticket ticket) {
        if (order != null && order.getActualValue() != null && order.getActualValue() > 0) {
            return order.getActualValue();
        }
        return ticket != null ? ticket.getActualValue() : 0L;
    }

    private long resolveCachedUnitPrice(Map<String, Object> cachedOrder, Ticket ticket) {
        Object cachedPay = cachedOrder != null ? cachedOrder.get("payValue") : null;
        if (cachedPay instanceof Number number && number.longValue() > 0) {
            return number.longValue();
        }
        return ticket != null && ticket.getPayValue() != null ? ticket.getPayValue() : 0L;
    }

    private Result<?> queryPendingOrderFromCache(String tempId, Long userId) {
        log.info("[查询预订单] 从Redis缓存查询预订单，tempId:{}", tempId);

        String pendingKey = RedisConstants.PENDING_PRE_ORDER + tempId;
        try {
            PreOrder preOrder = preOrderService.getById(tempId);
            String cachedJson = stringRedisTemplate.opsForValue().get(pendingKey);

            if (cachedJson == null || cachedJson.isEmpty()) {
                if (preOrder == null) {
                    log.warn("[查询预订单] 缓存和DB均未找到预订单，tempId:{}", tempId);
                    return Result.fail(AppMessages.ORDER_NOT_EXIST_OR_EXPIRED);
                }
            }

            Map<String, Object> cachedOrder = cachedJson != null && !cachedJson.isEmpty()
                    ? com.alibaba.fastjson.JSON.parseObject(cachedJson, Map.class)
                    : new HashMap<>();

            Long cachedUserId = preOrder != null ? preOrder.getUserId()
                    : ((Number) cachedOrder.get("userId")).longValue();

            if (!cachedUserId.equals(userId)) {
                log.warn("[查询拒绝] 无权查看他人预订单，tempId:{}, cachedUserId:{}, currentUserId:{}",
                        tempId, cachedUserId, userId);
                return Result.fail(AppMessages.ORDER_NO_PERMISSION);
            }

            Long ticketId = preOrder != null ? preOrder.getTicketId()
                    : ((Number) cachedOrder.get("ticketId")).longValue();
            Ticket ticket = ticketService.getById(ticketId);

            Map<String, Object> orderDetail = new HashMap<>();
            orderDetail.put("id", tempId);
            orderDetail.put("userId", cachedUserId);
            orderDetail.put("ticketId", ticketId);
            Integer status = cachedOrder.get("status") != null ?
                    ((Number) cachedOrder.get("status")).intValue() : 0;
            if (preOrder != null && preOrder.getStatus() != null) {
                status = preOrder.getStatus();
            }
            orderDetail.put("status", status);
            orderDetail.put("createTime", cachedOrder.get("createTime"));
            orderDetail.put("pending", true);

            if (ticket != null) {
                orderDetail.put("ticketTitle", ticket.getTitle());
                orderDetail.put("showName", getShowName(ticket.getShowId()));
            }
            int quantity = preOrder != null && preOrder.getQuantity() != null ? preOrder.getQuantity() : 1;
            if (preOrder == null && cachedOrder.get("quantity") != null) {
                quantity = ((Number) cachedOrder.get("quantity")).intValue();
            }
            long frozenUnitPrice = preOrder != null && preOrder.getPayValue() != null
                    ? preOrder.getPayValue()
                    : (ticket != null && ticket.getPayValue() != null ? ticket.getPayValue() : 0L);
            long totalPrice = frozenUnitPrice * quantity;
            orderDetail.put("quantity", quantity);
            orderDetail.put("unitPrice", frozenUnitPrice);
            orderDetail.put("payValue", totalPrice);

            log.info("[查询成功（预订单）] tempId:{}, 状态:待支付, 冻结单价:{}", tempId, frozenUnitPrice);
            return Result.ok(orderDetail);
        } catch (Exception e) {
            log.error("[查询预订单] 缓存读取异常，tempId:{}, error:{}", tempId, e.getMessage(), e);
            return Result.fail(AppMessages.ORDER_NOT_EXIST_OR_EXPIRED);
        }
    }

    public String getSeatLabel(Seat seat) {
        if (seat == null) return "未知座位";

        StringBuilder label = new StringBuilder();
        if (seat.getArea() != null && !seat.getArea().isEmpty()) {
            label.append(seat.getArea()).append("-");
        }
        if (seat.getRowNum() != null && seat.getRowNum() > 0) {
            int rowNum = seat.getRowNum();
            if (rowNum <= 26) {
                label.append((char) (64 + rowNum)).append("排-");
            } else {
                label.append(rowNum).append("排-");
            }
        }
        if (seat.getColNum() != null && seat.getColNum() > 0) {
            label.append(seat.getColNum()).append("座");
        }
        return !label.isEmpty() ? label.toString() : "座位#" + seat.getId();
    }

    private String getShowName(Long showId) {
        if (showId == null) return "未知演出";
        try {
            Show show = showService.getById(showId);
            return show != null ? show.getName() : "未知演出";
        } catch (Exception e) {
            log.warn("[获取演出名] 查询失败，showId:{}, error:{}", showId, e.getMessage());
            return "未知演出";
        }
    }
}
