package com.echo.utils;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Redis 非阻塞 SCAN 工具类：替代会阻塞 Redis 主线程的 KEYS * 命令。
 */
public final class RedisScanUtils {

    private static final int DEFAULT_BATCH_COUNT = 200;

    private RedisScanUtils() {
    }

    /**
     * 按通配模式扫描匹配的 Key。扫描失败向上抛出异常，由调用方决定降级策略（不自动降级到 KEYS）。
     */
    public static Set<String> scan(StringRedisTemplate redisTemplate, String pattern) {
        if (redisTemplate == null || pattern == null || pattern.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> keys = redisTemplate.execute((RedisCallback<Set<String>>) connection -> {
            Set<String> result = new HashSet<>();
            ScanOptions options = ScanOptions.scanOptions()
                    .match(pattern)
                    .count(DEFAULT_BATCH_COUNT)
                    .build();
            Cursor<byte[]> cursor = connection.scan(options);
            try {
                while (cursor.hasNext()) {
                    byte[] key = cursor.next();
                    if (key != null) {
                        result.add(new String(key, StandardCharsets.UTF_8));
                    }
                }
            } finally {
                cursor.close();
            }
            return result;
        });
        return keys != null ? keys : Collections.emptySet();
    }

}
