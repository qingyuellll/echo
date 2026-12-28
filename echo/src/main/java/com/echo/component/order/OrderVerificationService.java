package com.echo.component.order;

import com.echo.constants.AppMessages;
import com.echo.dto.OrderStatusDTO;
import com.echo.dto.Result;
import com.echo.entity.OperationLog;
import com.echo.entity.Show;
import com.echo.entity.Ticket;
import com.echo.entity.TicketOrder;
import com.echo.enums.NotificationType;
import com.echo.enums.OperationResultStatus;
import com.echo.enums.OrderStatus;
import com.echo.event.OrderStatusChangeEvent;
import com.echo.mapper.TicketOrderMapper;
import com.echo.service.IOperationLogService;
import com.echo.service.IShowService;
import com.echo.service.ITicketService;
import com.echo.statemachine.OrderStateMachine;
import com.echo.utils.OrderUtils;
import com.echo.utils.WebRequestUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.echo.utils.BusinessConstants.NOTIFICATION_VERIFICATION_SUCCESS_CONTENT;
import static com.echo.utils.BusinessConstants.NOTIFICATION_VERIFICATION_SUCCESS_TITLE;

/**
 * 订单核销协作者：核销码生成、现场核销（含状态机迁移与领域事件）、单票核销状态查询。
 * <p>
 * 从 TicketOrderServiceImpl 拆出，只负责核销相关流程。
 *
 * @author echo
 */
@Slf4j
@Component
public class OrderVerificationService {

    private static final String VERIFY_CODE_KEY = "verify:code:";
    private static final String VERIFY_USED_KEY = "verify:used:";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    @Resource
    private TicketOrderMapper ticketOrderMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ITicketService ticketService;

    @Resource
    private IShowService showService;

    @Resource
    private OrderStateMachine orderStateMachine;

    @Resource
    private ApplicationEventPublisher applicationEventPublisher;

    @Resource
    private IOperationLogService operationLogService;

    @Resource
    private OrderNotificationSender orderNotificationSender;

    /**
     * 现场核销：校验核销码与演出时间窗，原子占用单票核销标记，走状态机迁移订单状态
     */
    public Result<?> verifyOrder(String verificationCode) {
        log.info("[核销] 开始处理核销请求，code:{}", OrderUtils.maskCode(verificationCode));

        if (verificationCode == null || verificationCode.trim().isEmpty()) {
            log.warn("[核销拒绝] 核销码为空");
            return Result.fail(AppMessages.ORDER_VERIFY_CODE_EMPTY);
        }

        if (verificationCode.length() != 8 || !verificationCode.matches("^[A-Z0-9]{8}$")) {
            log.warn("[核销拒绝] 核销码格式错误，length:{}, code:{}",
                    verificationCode.length(),
                    OrderUtils.maskCode(verificationCode));
            return Result.fail(AppMessages.ORDER_VERIFY_CODE_FORMAT_ERROR);
        }

        String redisValue = stringRedisTemplate.opsForValue().get(VERIFY_CODE_KEY + verificationCode);
        if (redisValue == null) {
            log.warn("[核销拒绝] 核销码无效，code:{}", OrderUtils.maskCode(verificationCode));
            return Result.fail(AppMessages.VERIFICATION_CODE_INVALID);
        }

        Long orderId;
        int ticketIndex = 0;

        try {
            String[] parts = redisValue.split(":");
            orderId = Long.valueOf(parts[0]);
            if (parts.length > 1) {
                ticketIndex = Integer.parseInt(parts[1]);
            }
        } catch (Exception e) {
            log.warn("[核销拒绝] Redis数据格式异常，redisValue:{}", redisValue);
            return Result.fail(AppMessages.ORDER_VERIFY_CODE_DATA_ERROR);
        }

        TicketOrder order = ticketOrderMapper.selectById(orderId);
        if (order == null) {
            log.warn("[核销拒绝] 订单不存在，orderId:{}", orderId);
            return Result.fail(AppMessages.ORDER_NOT_EXIST);
        }
        if (order.getStatus() == null || order.getStatus() != OrderStatus.PAID.getCode()) {
            log.warn("[核销拒绝] 订单状态异常，orderId:{}, status:{}", orderId, order.getStatus());
            return Result.fail(AppMessages.VERIFICATION_CODE_INVALID);
        }

        Ticket ticket = ticketService.getById(order.getTicketId());
        if (ticket == null) {
            log.warn("[核销拒绝] 票种不存在，ticketId:{}", order.getTicketId());
            return Result.fail("票种信息不存在");
        }

        Show show = showService.getById(ticket.getShowId());
        if (show != null) {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime openTime = show.getOpenTime();
            LocalDateTime endTime = show.getEndTime();

            log.info("[核销] 演出时间校验 - showId:{}, openTime:{}, endTime:{}, 当前时间:{}",
                    show.getId(), openTime, endTime, now);

            if (openTime != null && now.isBefore(openTime)) {
                long minutesUntilStart = java.time.Duration.between(now, openTime).toMinutes();
                log.warn("[核销拒绝] 演出未开始 - orderId:{}, showId:{}, 距离开始还有{}分钟",
                        orderId, show.getId(), minutesUntilStart);
                return Result.fail(String.format("演出尚未开始（%s后开场），暂不可核销",
                        formatDuration(minutesUntilStart)));
            }

            if (endTime != null && now.isAfter(endTime)) {
                log.warn("[核销拒绝] 演出已结束 - orderId:{}, showId:{}, endTime:{}, 当前时间:{}",
                        orderId, show.getId(), endTime, now);
                return Result.fail("演出已结束，无法核销");
            }

            log.info("[核销] 演出时间校验通过 - showId:{}, 演出进行中", show.getId());
        }

        String usedKey = VERIFY_USED_KEY + orderId + ":" + ticketIndex;
        LocalDateTime now = LocalDateTime.now();
        // SETNX 原子占位：并发核销同一张票时只有一个请求能占到 usedKey，其余请求直接返回"已核销"
        Boolean claimed = stringRedisTemplate.opsForValue()
                .setIfAbsent(usedKey, now.toString(), 30, TimeUnit.DAYS);
        if (!Boolean.TRUE.equals(claimed)) {
            String usedTimeStr = stringRedisTemplate.opsForValue().get(usedKey);
            if (usedTimeStr != null) {
                try {
                    LocalDateTime usedTime = LocalDateTime.parse(usedTimeStr);
                    log.warn("[核销拒绝] 该票已核销，orderId:{}, ticketIndex:{}, usedTime:{}",
                            orderId, ticketIndex, usedTime);
                } catch (Exception e) {
                    log.warn("[核销拒绝] 该票已核销（时间解析失败），orderId:{}, ticketIndex:{}", orderId, ticketIndex);
                }
            }
            return Result.fail(AppMessages.format(AppMessages.ORDER_VERIFY_CODE_USED, ticketIndex + 1));
        }

        String codeListJson = order.getVerificationCode();

        boolean isSingleTicketMode = true;
        List<String> allCodes = null;

        if (codeListJson != null && codeListJson.trim().startsWith("[")) {
            try {
                allCodes = com.alibaba.fastjson.JSON.parseArray(codeListJson, String.class);
                if (allCodes != null && !allCodes.isEmpty()) {
                    isSingleTicketMode = false;
                    log.debug("[核销] 检测到多票模式（JSON数组），总票数:{}", allCodes.size());
                }
            } catch (Exception e) {
                log.warn("[核销] JSON解析失败，回退到单票模式 - orderId:{}, error:{}", orderId, e.getMessage());
            }
        }

        if (isSingleTicketMode) {
            log.info("[核销] 单票核销模式（一子单一票）- orderId:{}, ticketIndex:{}", orderId, ticketIndex);

            order.setStatus(OrderStatus.USED.getCode());
            order.setUseTime(now);
            order.setUpdateTime(now);
            // 状态写入统一走状态机唯一入口：规则校验(仅已支付2可核销) + 条件更新(并发安全)
            Map<String, Object> verifyExtra = new HashMap<>();
            verifyExtra.put("use_time", now);
            verifyExtra.put("update_time", now);
            OrderStateMachine.TransitionContext verifyCtx =
                    OrderStateMachine.TransitionContext.of(
                            order.getUserId(), order.getTicketId(), order.getShowId(),
                            order.getQuantity(), "管理员核销");
            var verifyStateResult = orderStateMachine.applyTransition(
                    String.valueOf(orderId), OrderStatus.USED.getCode(), verifyExtra, verifyCtx);
            if (!verifyStateResult.isSuccess()) {
                stringRedisTemplate.delete(usedKey);
                log.warn("[核销失败] 状态机拦截 - orderId:{}, 原因:{}", orderId, verifyStateResult.getErrorMessage());
                return Result.fail(verifyStateResult.getErrorMessage());
            }

            log.info("[核销] 单张票核销完成，订单状态更新为已核销 - orderId:{}, 核销码:{}", orderId, OrderUtils.maskCode(verificationCode));

            try {
                OrderStatusChangeEvent verifyEvent = OrderStatusChangeEvent.verifyEvent(
                        String.valueOf(orderId),
                        order.getUserId(),
                        order.getTicketId(),
                        order.getShowId(),
                        OrderStatus.PAID.getCode(),
                        OrderStatusDTO.USED()
                );
                applicationEventPublisher.publishEvent(verifyEvent);
                log.info("[核销] 已发布 OrderVerifyEvent - orderId:{}, ticketId:{}", orderId, order.getTicketId());
            } catch (Exception eventEx) {
                log.warn("[核销] 发布领域事件失败（不影响主流程） - error:{}", eventEx.getMessage());
            }
        } else {
            log.info("[核销] 多票核销模式（整单多子单）- orderId:{}, 总票数:{}, 当前核销第{}张}",
                    orderId, allCodes.size(), ticketIndex + 1);

            List<String> verifyKeys = new ArrayList<>();
            for (int i = 0; i < allCodes.size(); i++) {
                verifyKeys.add(VERIFY_USED_KEY + orderId + ":" + i);
            }
            List<String> verifyResults = stringRedisTemplate.opsForValue().multiGet(verifyKeys);
            long verifiedCount = verifyResults.stream().filter(Objects::nonNull).count();

            if (verifiedCount >= allCodes.size()) {
                order.setStatus(OrderStatus.USED.getCode());
                order.setUseTime(now);
                order.setUpdateTime(now);
                Map<String, Object> verifyExtra = new HashMap<>();
                verifyExtra.put("use_time", now);
                verifyExtra.put("update_time", now);
                OrderStateMachine.TransitionContext verifyCtx =
                        OrderStateMachine.TransitionContext.of(
                                order.getUserId(), order.getTicketId(), order.getShowId(),
                                order.getQuantity(), "管理员核销(最后一张)");
                var verifyStateResult = orderStateMachine.applyTransition(
                        String.valueOf(orderId), OrderStatus.USED.getCode(), verifyExtra, verifyCtx);
                if (!verifyStateResult.isSuccess()) {
                    stringRedisTemplate.delete(usedKey);
                    log.warn("[核销失败] 状态机拦截 - orderId:{}, 原因:{}", orderId, verifyStateResult.getErrorMessage());
                    return Result.fail(verifyStateResult.getErrorMessage());
                }
                log.info("[核销] 所有票已核销完毕，订单状态更新为已核销 - orderId:{}, totalTickets:{}", orderId, allCodes.size());

                try {
                    OrderStatusChangeEvent verifyEvent = OrderStatusChangeEvent.verifyEvent(
                            String.valueOf(orderId),
                            order.getUserId(),
                            order.getTicketId(),
                            order.getShowId(),
                            2,
                            OrderStatusDTO.USED()
                    );
                    applicationEventPublisher.publishEvent(verifyEvent);
                    log.info("[核销] 已发布 OrderVerifyEvent（多票完成） - orderId:{}, ticketId:{}", orderId, order.getTicketId());
                } catch (Exception eventEx) {
                    log.warn("[核销] 发布领域事件失败（不影响主流程） - error:{}", eventEx.getMessage());
                }
            } else {
                log.info("[核销] 单张票核销成功 - orderId:{}, ticketIndex:{}, 进度:{}/{}",
                        orderId, ticketIndex, verifiedCount + 1, allCodes.size());
            }
        }

        try {
            OperationLog verifyLog = new OperationLog();
            verifyLog.setOperatorId(order.getUserId());
            verifyLog.setOperatorName("用户#" + order.getUserId());
            verifyLog.setOperationType("VERIFY_ORDER");
            verifyLog.setTargetType("order");
            verifyLog.setTargetIds(orderId + ":" + ticketIndex);
            verifyLog.setOperationDetail(String.format("核销订单 #%d 第%d张票，核销码：%s", orderId, ticketIndex + 1, OrderUtils.maskCode(verificationCode)));
            verifyLog.setResultStatus(OperationResultStatus.SUCCESS);
            verifyLog.setIpAddress(WebRequestUtils.getClientIp());
            operationLogService.save(verifyLog);
            log.info("[操作日志] [成功] 核销操作已记录 - orderId:{}, ticketIndex:{}", orderId, ticketIndex);
        } catch (Exception e) {
            log.error("[操作日志] [失败] 记录核销操作失败 - orderId:{}, error:{}", orderId, e.getMessage());
        }

        log.info("[核销成功] orderId:{}, userId:{}, ticketIndex:{}, code:{}", orderId, order.getUserId(), ticketIndex, OrderUtils.maskCode(verificationCode));
        orderNotificationSender.send(order.getUserId(), NotificationType.VERIFICATION_SUCCESS,
                NOTIFICATION_VERIFICATION_SUCCESS_TITLE, NOTIFICATION_VERIFICATION_SUCCESS_CONTENT, orderId);

        Map<String, Object> resultData = new HashMap<>();
        resultData.put("orderId", orderId);
        resultData.put("ticketIndex", ticketIndex);
        resultData.put("totalTickets", isSingleTicketMode ? 1 : (allCodes != null ? allCodes.size() : 1));

        return Result.ok(resultData);
    }

    public Result<?> checkVerificationStatus(Long orderId, Integer ticketIndex) {
        log.info("[核销状态检查] 开始，orderId:{}, ticketIndex:{}", orderId, ticketIndex);

        if (orderId == null || ticketIndex == null) {
            log.warn("[核销状态检查] 参数为空");
            return Result.fail(AppMessages.REVIEW_PARAM_EMPTY);
        }

        try {
            TicketOrder order = ticketOrderMapper.selectById(orderId);
            if (order == null) {
                log.warn("[核销状态检查] 订单不存在，orderId:{}", orderId);
                return Result.fail(AppMessages.ORDER_NOT_EXIST);
            }

            String usedKey = VERIFY_USED_KEY + orderId + ":" + ticketIndex;
            Boolean hasUsed = stringRedisTemplate.hasKey(usedKey);
            boolean isUsed = Boolean.TRUE.equals(hasUsed);

            Map<String, Object> result = new HashMap<>();
            result.put("used", isUsed);
            if (isUsed) {
                String useTimeStr = stringRedisTemplate.opsForValue().get(usedKey);
                result.put("useTime", useTimeStr != null ? useTimeStr : "");
            }

            log.info("[核销状态检查] 完成，orderId:{}, ticketIndex:{}, used:{}", orderId, ticketIndex, hasUsed);
            return Result.ok(result);
        } catch (Exception e) {
            log.error("[核销状态检查] 异常，orderId:{}, ticketIndex:{}, error:{}", orderId, ticketIndex, e.getMessage(), e);
            return Result.fail(AppMessages.ORDER_VERIFY_STATUS_QUERY_FAIL);
        }
    }

    /**
     * 生成 8 位核销码（字母与数字交替），Redis 查重 10 次后走时间戳/UUID 兜底
     */
    public String generateVerificationCode() {
        final String DIGITS = "0123456789";
        final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
        final int MAX_RETRY = 10;

        for (int retry = 0; retry < MAX_RETRY; retry++) {
            StringBuilder code = new StringBuilder(8);
            for (int i = 0; i < 8; i++) {
                if (i % 2 == 0) {
                    code.append(LETTERS.charAt(SECURE_RANDOM.nextInt(LETTERS.length())));
                } else {
                    code.append(DIGITS.charAt(SECURE_RANDOM.nextInt(DIGITS.length())));
                }
            }

            String generatedCode = code.toString();
            String existingOrderId = stringRedisTemplate.opsForValue().get(VERIFY_CODE_KEY + generatedCode);
            if (existingOrderId == null) {
                log.debug("[核销码生成] 成功 - code:{}, 重试次数:{}", OrderUtils.maskCode(generatedCode), retry);
                return generatedCode;
            }

            log.warn("[核销码生成] 碰撞重试 - code:{}, 已存在orderId:{}, 第{}/{}次重试",
                    OrderUtils.maskCode(generatedCode), existingOrderId, retry + 1, MAX_RETRY);
        }

        String timestamp = String.valueOf(System.currentTimeMillis());
        String randomPart = String.valueOf(SECURE_RANDOM.nextInt(10000));
        String fallbackCode = (timestamp + randomPart).substring(0, 8).toUpperCase();
        log.warn("[核销码生成] 使用时间戳兜底方案 - code:{}（已重试{}次）", OrderUtils.maskCode(fallbackCode), MAX_RETRY);

        String existingOrderId = stringRedisTemplate.opsForValue().get(VERIFY_CODE_KEY + fallbackCode);
        if (existingOrderId != null) {
            fallbackCode = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
            log.error("[核销码生成] 极端情况使用UUID兜底 - code:{}", OrderUtils.maskCode(fallbackCode));
        }
        return fallbackCode;
    }

    private String formatDuration(long totalMinutes) {
        if (totalMinutes < 60) {
            return totalMinutes + "分钟";
        }
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (minutes == 0) {
            return hours + "小时";
        }
        return hours + "小时" + minutes + "分钟";
    }
}
