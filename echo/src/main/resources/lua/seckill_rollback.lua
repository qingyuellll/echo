-- 秒杀写入管道补偿回滚：恢复库存、移除购买标记、清理在途登记与预订单缓存
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- KEYS[3]: 待支付预订单缓存Key (pending:pre_order:{preOrderId})
-- KEYS[4]: 在途扣减ZSET (seckill:pending:{ticketId})
-- ARGV[1]: 用户ID
-- ARGV[2]: 回滚数量
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local pendingOrderKey = KEYS[3]
local pendingKey = KEYS[4]
local userId = ARGV[1]
local quantity = tonumber(ARGV[2]) or 1

local currentStock = redis.call("incrby", stockKey, quantity)
if (not currentStock) then
    return -1
end

redis.call("srem", orderKey, userId)
redis.call("del", pendingOrderKey)
redis.call("zrem", pendingKey, userId)

return 0
