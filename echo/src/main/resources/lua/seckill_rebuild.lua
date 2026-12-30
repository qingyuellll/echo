-- 秒杀缓存重建：从MySQL快照一次性恢复库存Key与已购集合Key
-- KEYS[1]: 秒杀库存Key (seckill:stock:{ticketId})
-- KEYS[2]: 已购用户集合Key (seckill:order:{ticketId})
-- ARGV[1]: 可用于Redis的库存数（DB剩余库存 - 在途预订单占用）
-- ARGV[2]: 过期时间（秒）
-- ARGV[3..]: 已占购买资格的用户ID列表（有效订单用户 + 在途预订单用户）
-- 说明：
--   * 库存Key只在缺失时写入，迟到执行不会覆盖正在扣减的计数器
--   * 已购集合对传入用户执行幂等SADD：Key缺失时顺带建立占位成员；Key已被并发请求先建立时补回历史买家
-- 返回值：库存Key本次是否新建（1=新建，0=已存在）
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local stockValue = ARGV[1]
local ttlSeconds = tonumber(ARGV[2])

local stockCreated = 0
if (redis.call("exists", stockKey) == 0) then
    redis.call("set", stockKey, stockValue, "EX", ttlSeconds)
    stockCreated = 1
end

if (redis.call("exists", orderKey) == 0) then
    redis.call("sadd", orderKey, "__INITIALIZED__")
end
for i = 3, #ARGV do
    redis.call("sadd", orderKey, ARGV[i])
end
redis.call("expire", orderKey, ttlSeconds)

return stockCreated
