-- 秒杀退款幂等回滚：同一幂等Key（订单号/预订单号）只执行一次 INCRBY/SREM
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 幂等Key (seckill:refund:done:{orderId} 或 seckill:rollback:done:{preOrderId})
-- ARGV[1]: 用户ID
-- ARGV[2]: 释放数量
-- 返回值：0=本次完成回滚；1=此前已完成回滚（幂等命中）；-1=库存Key不存在；-2=库存值非法

local stockKey = KEYS[1]
local orderKey = KEYS[2]
local idemKey = KEYS[3]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2]) or 1
local idemTtlSeconds = 2592000

if redis.call("exists", idemKey) == 1 then
    return 1
end

if redis.call("exists", stockKey) == 0 then
    return -1
end

local stockVal = redis.call("get", stockKey)
if tonumber(stockVal) == nil then
    return -2
end

redis.call("incrby", stockKey, quantity)
redis.call("srem", orderKey, userId)
redis.call("set", idemKey, "1", "EX", idemTtlSeconds)
return 0
