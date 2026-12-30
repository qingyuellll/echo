local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingKey = KEYS[3]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2])

if (not quantity or quantity <= 0 or quantity > 99) then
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

-- 同一槽位原子写入三个结果：库存扣减、购买标记、在途登记（score=扣减时刻，供对账按最小年龄筛选）
redis.call("sadd", orderKey, userId)
local redisTime = redis.call("TIME")
local nowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
redis.call("zadd", pendingKey, nowMillis, userId)
redis.call("expire", pendingKey, 86400)

return 0
