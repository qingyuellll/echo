-- 秒杀库存幂等回滚：同一预订单的重复回滚只执行一次 INCRBY/SREM/DEL
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 待支付预订单缓存Key (pending:pre_order:{preOrderId})
-- KEYS[4]: 回滚幂等Key (seckill:rollback:done:{preOrderId})
-- ARGV[1]: 用户ID
-- ARGV[2]: 回滚数量
-- 返回值：0=本次完成回滚；1=之前已完成回滚（幂等命中）；2=库存Key不存在（已结束/未预热，跳过）

local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingOrderKey = KEYS[3]
local idemKey = KEYS[4]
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

redis.call("incrby", stockKey, quantity)
redis.call("srem", orderKey, userId)
redis.call("del", pendingOrderKey)
redis.call("set", idemKey, "1", "EX", idemTtlSeconds)
return 0
