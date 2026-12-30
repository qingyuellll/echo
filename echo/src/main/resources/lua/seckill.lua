-- 秒杀扣减：库存校验 + 一人一单 + 库存扣减 + 在途登记 在同一脚本内原子完成
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 在途扣减ZSET (seckill:pending:{ticketId})，score=扣减时刻毫秒，供对账按最小年龄筛选
-- ARGV[1]: userId（用户ID）
-- ARGV[2]: quantity（每人限购1张，业务规则固定为1）
-- 返回值：0=扣减成功；1=库存不足；2=重复购买；3=参数非法
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingKey = KEYS[3]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2])

if (not userId or userId == "") then
    return 3
end

-- 秒杀票每人限购1张：单次扣减数量固定为1，库存回补按1执行与扣减保持同一口径
if (quantity ~= 1) then
    return 3
end

local stock = redis.call("get", stockKey)
if (not stock or tonumber(stock) < quantity) then
    return 1
end

if (redis.call("sismember", orderKey, userId) == 1) then
    return 2
end

local newStock = redis.call("decrby", stockKey, quantity)

if (newStock < 0) then
    redis.call("incrby", stockKey, quantity)
    return 1
end

-- 同一槽位原子写入三个结果：库存扣减、购买标记、在途登记
redis.call("sadd", orderKey, userId)
local redisTime = redis.call("TIME")
local nowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
redis.call("zadd", pendingKey, nowMillis, userId)
redis.call("expire", pendingKey, 86400)

return 0
