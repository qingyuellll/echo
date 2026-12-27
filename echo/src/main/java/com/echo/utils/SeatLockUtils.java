package com.echo.utils;

import java.util.UUID;

/**
 * 座位锁辅助工具
 * <p>
 * 座位锁值格式为"用户ID:随机令牌"，同时承担两项职责：
 * 1. 用户ID前缀标识座位当前归属用户；
 * 2. 随机令牌区分同一用户的每次加锁操作，释放时按完整令牌校验。
 *
 * @author echo
 */
public final class SeatLockUtils {

    private SeatLockUtils() {
    }

    /**
     * 构建座位锁Key
     */
    public static String buildKey(Long ticketId, Long seatId) {
        return RedisConstants.LOCK_SEAT_KEY + ticketId + ":" + seatId;
    }

    /**
     * 生成一次加锁使用的唯一令牌
     */
    public static String newToken(Long userId) {
        return userId + ":" + UUID.randomUUID();
    }

    /**
     * 判断锁值归属的用户是否为指定用户，兼容旧格式纯用户ID
     */
    public static boolean isHeldByUser(String lockHolder, Long userId) {
        if (lockHolder == null || userId == null) {
            return false;
        }
        String userIdStr = userId.toString();
        return lockHolder.equals(userIdStr) || lockHolder.startsWith(userIdStr + ":");
    }
}
