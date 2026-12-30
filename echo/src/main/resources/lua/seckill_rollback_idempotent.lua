-- 秒杀库存幂等回滚：管道补偿、用户取消、超时取消与孤儿清理统一使用本脚本
-- 幂等凭证：KEYS[4] (seckill:rollback:done:{preOrderId})；购买标记存在性作为第二道裁决
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 待支付预订单缓存Key (pending:pre_order:{preOrderId})
-- KEYS[4]: 回滚幂等Key (seckill:rollback:done:{preOrderId})
-- KEYS[5]: 在途扣减ZSET (seckill:pending:{ticketId})，可选
-- ARGV[1]: 用户ID
-- ARGV[2]: 回滚数量
-- 返回值：
--   0 = 本次完成库存回补与标记清理
--   1 = 幂等命中（已回滚过，或购买标记已消失）
--   2 = 库存Key不存在（已结束/未预热，跳过回补并记录幂等）
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingOrderKey = KEYS[3]
local idemKey = KEYS[4]
local pendingKey = KEYS[5]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2]) or 1
local idemTtlSeconds = 2592000

if redis.call("exists", idemKey) == 1 then
    return 1
end

if redis.call("exists", stockKey) == 0 then
    redis.call("set", idemKey, "1", "EX", idemTtlSeconds)
    return 2
end

-- 购买标记是“本单仍占着库存”的凭据：标记已消失说明库存已归还或订单已成立，保持库存原值
if redis.call("sismember", orderKey, userId) == 0 then
    redis.call("del", pendingOrderKey)
    if pendingKey then
        redis.call("zrem", pendingKey, userId)
    end
    redis.call("set", idemKey, "1", "EX", idemTtlSeconds)
    return 1
end

redis.call("incrby", stockKey, quantity)
redis.call("srem", orderKey, userId)
redis.call("del", pendingOrderKey)
if pendingKey then
    redis.call("zrem", pendingKey, userId)
end
redis.call("set", idemKey, "1", "EX", idemTtlSeconds)
return 0
