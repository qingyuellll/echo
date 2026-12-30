-- 秒杀孤儿记录回收：以购买标记是否仍存在作为唯一裁决依据，重复执行不会重复加库存
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 在途扣减ZSET (seckill:pending:{ticketId})
-- ARGV[1]: 用户ID
-- ARGV[2]: 回收数量
-- 返回值：0=本次完成回收；-1=库存Key不存在；-2=库存值非法；-3=购买标记已消失（幂等跳过）
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingKey = KEYS[3]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2]) or 1

if (redis.call("exists", stockKey) == 0) then
    return -1
end

local stockVal = redis.call("get", stockKey)
if (tonumber(stockVal) == nil) then
    return -2
end

if (redis.call("sismember", orderKey, userId) == 0) then
    redis.call("zrem", pendingKey, userId)
    return -3
end

redis.call("incrby", stockKey, quantity)
redis.call("srem", orderKey, userId)
redis.call("zrem", pendingKey, userId)
return 0
