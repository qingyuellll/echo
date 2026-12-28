package com.echo.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.echo.constants.AppMessages;
import com.echo.dto.Result;
import com.echo.dto.SeatBatchCreateDTO;
import com.echo.dto.UserDTO;
import com.echo.entity.Seat;
import com.echo.mapper.SeatMapper;
import com.echo.service.ISeatService;
import com.echo.utils.RedisConstants;
import com.echo.utils.SeatLockUtils;
import com.echo.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 座位服务实现类
 *
 * @author tulip
 */
@SuppressWarnings("unchecked")
@Slf4j
@Service
public class SeatServiceImpl extends ServiceImpl<SeatMapper, Seat> implements ISeatService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 字符串锁专用释放脚本：lockSeat 用 setIfAbsent 写入的是 string 类型，
     * 必须配对 unlock_simple.lua（GET+DEL）。此前误用哈希版 unlock.lua
     * （HEXISTS/HINCRBY）导致 WRONGTYPE → 释放座位接口报"系统繁忙"。
     */
    @Resource
    private DefaultRedisScript<Long> unlockSimpleScript;

    @Override
    public Result<?> querySeatsByTicket(Long ticketId) {
        QueryWrapper<Seat> wrapper = new QueryWrapper<>();
        wrapper.eq("ticket_id", ticketId)
               .orderByAsc("area")
               .orderByAsc("row_num")
               .orderByAsc("col_num");
        List<Seat> seats = list(wrapper);
        return Result.ok(seats);
    }

    @Resource
    private com.echo.service.ITicketService ticketService;

    @Override
    public Result<?> lockSeat(Long ticketId, Long seatId) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail(AppMessages.PERMISSION_USER_LOGIN_REQUIRED);
        }

        //并发安全检查：锁定座位前验证票种状态（关键！）
        log.info("[锁座] 开始验证票种状态，ticketId:{}", ticketId);
        boolean isTicketActive = ticketService.isTicketActiveForPurchase(ticketId);
        if (!isTicketActive) {
            log.warn("[锁座] 票种不可售卖，拒绝锁座请求！ticketId:{}, userId:{}",
                    ticketId, user.getId());

            // 查询具体原因用于返回友好提示
            com.echo.dto.Result<?> statusResult = ticketService.checkTicketStatus(ticketId);
            if (statusResult != null && statusResult.getData() != null) {
                java.util.Map<String, Object> statusInfo =
                        (java.util.Map<String, Object>) statusResult.getData();
                Integer status = (Integer) statusInfo.get("status");

                if (status == null || status != 1) {
                    return Result.fail(AppMessages.TICKET_OFFLINE_ERROR);  // 已下架或停用
                } else {
                    Boolean isSeckill = (Boolean) statusInfo.get("isSeckill");
                    if (Boolean.TRUE.equals(isSeckill)) {
                        return Result.fail(AppMessages.TICKET_SECKILL_NOT_STARTED_ERROR);  // 秒杀未开始/已结束
                    }
                }
            }

            return Result.fail(AppMessages.TICKET_STATUS_INVALID);  // 其他异常情况
        }
        log.info("[锁座] 票种状态验证通过，ticketId:{}, userId:{}", ticketId, user.getId());

        String lockKey = SeatLockUtils.buildKey(ticketId, seatId);
        String lockToken = SeatLockUtils.newToken(user.getId());
        boolean lockOwned = false;

        try {
            // 先抢占 Redis 分布式锁：锁值为"用户ID:唯一令牌"，既标记座位归属，也区分同一用户的每次加锁
            Boolean locked = stringRedisTemplate.opsForValue()
                    .setIfAbsent(lockKey, lockToken, RedisConstants.LOCK_SEAT_TTL, TimeUnit.SECONDS);

            if (!Boolean.TRUE.equals(locked)) {
                // 锁已被持有：当前用户已占用该座位时按幂等成功返回
                String lockHolder = stringRedisTemplate.opsForValue().get(lockKey);
                if (SeatLockUtils.isHeldByUser(lockHolder, user.getId())) {
                    log.info("[锁座] 用户已锁定该座位，seatId:{}", seatId);
                    return Result.ok();
                }
                return Result.fail(AppMessages.SEAT_LOCKED);
            }
            lockOwned = true;

            // 获得 Redis 锁后，再验证座位状态（TOCTOU 窗口在锁保护下无害）
            Seat seat = getById(seatId);
            if (seat == null) {
                // 座位不存在，释放本次持有的锁并返回
                releaseLockIfOwned(lockKey, lockToken);
                return Result.fail(AppMessages.SEAT_NOT_FOUND);
            }
            if (!seat.getTicketId().equals(ticketId)) {
                releaseLockIfOwned(lockKey, lockToken);
                return Result.fail(AppMessages.SEAT_NOT_FOUND);
            }
            if (seat.getStatus() == 2) {
                // 座位已售，释放本次持有的锁并返回
                releaseLockIfOwned(lockKey, lockToken);
                return Result.fail(AppMessages.SEAT_SOLD);
            }
            if (seat.getStatus() == 1) {
                // 座位处于锁定态：可能已绑定某个预订单，或仅被 Redis 选座锁占用；
                // 同一用户的重复锁座已在上方 Redis 锁幂等分支返回，此处均视为已被占用
                releaseLockIfOwned(lockKey, lockToken);
                return Result.fail(AppMessages.SEAT_LOCKED);
            }

            // CAS 将空闲座位(0)置为锁定态(1)；并发下只有一个请求能成功
            boolean lockedInDb = update()
                    .set("status", 1)
                    .set("order_id", null)
                    .set("pre_order_id", null)
                    .eq("id", seatId)
                    .eq("status", 0)
                    .update();
            if (!lockedInDb) {
                releaseLockIfOwned(lockKey, lockToken);
                return Result.fail(AppMessages.SEAT_LOCKED);
            }
            seat.setStatus(1);
            seat.setOrderId(null);
            seat.setPreOrderId(null);
            log.info("[锁座成功] ticketId:{}, seatId:{}, userId:{}, 区域:{}, {}排{}座",
                    ticketId, seatId, user.getId(), seat.getArea(), seat.getRowNum(), seat.getColNum());
            return Result.ok(seat);

        } catch (Exception e) {
            // 异常路径仅释放本次加锁持有的令牌，锁已过期并被接管时自动跳过删除
            if (lockOwned) {
                releaseLockIfOwned(lockKey, lockToken);
            }
            log.error("[锁座失败] ticketId:{}, seatId:{}, userId:{}, error:{}", ticketId, seatId, user.getId(), e.getMessage(), e);
            return Result.fail(AppMessages.SEAT_LOCK_FAIL);
        }
    }

    @Override
    public Result<?> releaseSeat(Long ticketId, Long seatId) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail(AppMessages.PERMISSION_USER_LOGIN_REQUIRED);
        }

        Seat seat = getById(seatId);
        if (seat == null) {
            return Result.fail(AppMessages.SEAT_NOT_FOUND);
        }
        if (seat.getTicketId() == null || !seat.getTicketId().equals(ticketId)) {
            log.warn("[释放座位] 座位与票种不匹配 - ticketId:{}, seatId:{}", ticketId, seatId);
            return Result.fail(AppMessages.SEAT_NOT_FOUND);
        }
        if (seat.getPreOrderId() != null) {
            // 座位已绑定预订单，只能由取消/超时/退款链路释放，选座页释放不得破坏已下单预占
            log.warn("[释放座位] 座位已关联预订单，拒绝释放 - seatId:{}, preOrderId:{}", seatId, seat.getPreOrderId());
            return Result.fail("座位已关联订单，无法释放");
        }

        String lockKey = SeatLockUtils.buildKey(ticketId, seatId);
        if (!releaseSeatLockByUser(lockKey, user.getId())) {
            return Result.fail(AppMessages.SEAT_NOT_LOCKED);
        }

        // CAS 释放：仅当座位仍为锁定态且未被预订单绑定成功
        boolean updated = update()
                .set("status", 0)
                .set("order_id", null)
                .set("pre_order_id", null)
                .eq("id", seatId)
                .eq("status", 1)
                .isNull("pre_order_id")
                .update();
        if (!updated) {
            log.warn("[释放座位] 座位状态已变化，CAS 释放未命中 - seatId:{}, userId:{}", seatId, user.getId());
            return Result.fail(AppMessages.SEAT_NOT_LOCKED);
        }

        log.info("[释放座位] ticketId:{}, seatId:{}, userId:{}, 已清理preOrderId", ticketId, seatId, user.getId());
        return Result.ok();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result<?> batchCreateSeats(Long ticketId, SeatBatchCreateDTO dto) {
        if (dto == null || dto.getAreas() == null || dto.getAreas().isEmpty()) {
            return Result.fail(AppMessages.SEAT_AREA_CONFIG_EMPTY);
        }

        QueryWrapper<Seat> wrapper = new QueryWrapper<>();
        wrapper.eq("ticket_id", ticketId);
        long existingCount = count(wrapper);

        if (existingCount > 0) {
            // 任意非空闲座位（已锁定选座中 / 已绑定预订单 / 已售）都引用着进行中的选座或订单，
            // 重建会删除这些座位行导致锁座与订单数据悬空，因此全部拦截
            QueryWrapper<Seat> occupiedSeatCheck = new QueryWrapper<>();
            occupiedSeatCheck.eq("ticket_id", ticketId)
                    .ne("status", 0);  // 非 0 即非空闲

            long occupiedSeatCount = count(occupiedSeatCheck);

            if (occupiedSeatCount > 0) {
                log.warn("[批量创建座位-安全拦截] 票种存在{}个非空闲座位，禁止重建 - ticketId:{}",
                        occupiedSeatCount, ticketId);
                return Result.fail(
                        String.format("该票种已有 %d 个非空闲座位（已锁定或已售出），为保护选座与订单数据，禁止重新生成座位。请等待锁座释放或订单结束后再操作。",
                                occupiedSeatCount)
                );
            }

            log.info("[批量创建座位] 安全检查通过（全部座位空闲），删除旧座位数据，ticketId:{}, 删除数量:{}",
                    ticketId, existingCount);
            remove(wrapper);
        }

        List<Seat> seatList = buildSeatList(ticketId, dto);

        int totalSeats = seatList.size();
        saveBatch(seatList);
        log.info("[批量创建座位] ticketId:{}, 共{}个区域, 生成{}个座位, 详情:{}",
                ticketId, dto.getAreas().size(), totalSeats,
                dto.getAreas().stream()
                        .map(a -> a.getName() + "(" + a.getRows() + "排×" + a.getCols() + "座)")
                        .reduce((a, b) -> a + ", " + b).orElse(""));

        return Result.ok(Map.of("ticketId", ticketId, "totalSeats", totalSeats));
    }

    /**
     * 按持有用户原子释放座位锁：读取当前锁值校验归属用户，再以完整锁值做 compare-and-delete。
     * 读取与删除之间锁被其他用户接管时比对失败，保护新持有者的锁。
     */
    @Override
    public boolean releaseSeatLockIfOwned(Long ticketId, Long seatId, Long userId) {
        if (ticketId == null || seatId == null || userId == null) {
            return false;
        }
        return releaseSeatLockByUser(SeatLockUtils.buildKey(ticketId, seatId), userId);
    }

    /**
     * 按本次加锁令牌释放锁：锁值匹配才删除，锁已被新持有者接管时保持现状
     */
    private void releaseLockIfOwned(String lockKey, String lockToken) {
        try {
            stringRedisTemplate.execute(
                    unlockSimpleScript,
                    Collections.singletonList(lockKey),
                    lockToken);
        } catch (Exception e) {
            log.warn("[锁座-释放Redis锁失败] lockKey:{}, error:{}", lockKey, e.getMessage());
        }
    }

    /**
     * 读取锁值并校验归属用户后原子释放
     */
    private boolean releaseSeatLockByUser(String lockKey, Long userId) {
        try {
            String lockHolder = stringRedisTemplate.opsForValue().get(lockKey);
            if (!SeatLockUtils.isHeldByUser(lockHolder, userId)) {
                return false;
            }
            Long result = stringRedisTemplate.execute(
                    unlockSimpleScript,
                    Collections.singletonList(lockKey),
                    lockHolder);
            return result != null && result > 0;
        } catch (Exception e) {
            log.warn("[座位锁] 按用户释放座位锁异常 - lockKey:{}, error:{}", lockKey, e.getMessage());
            return false;
        }
    }

    /**
     * 根据区域配置构建座位列表
     */
    private List<Seat> buildSeatList(Long ticketId, SeatBatchCreateDTO dto) {
        List<Seat> seatList = new ArrayList<>();
        for (SeatBatchCreateDTO.AreaConfig area : dto.getAreas()) {
            int startRow = area.getStartRow();
            for (int row = 0; row < area.getRows(); row++) {
                for (int col = 1; col <= area.getCols(); col++) {
                    Seat seat = new Seat();
                    seat.setTicketId(ticketId);
                    seat.setArea(area.getName());
                    seat.setRowNum(startRow + row);
                    seat.setColNum(col);
                    seat.setStatus(0);
                    seatList.add(seat);
                }
            }
        }
        return seatList;
    }
}
