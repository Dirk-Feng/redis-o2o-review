-- 1. 接收 Java 按顺序传入的优惠券 ID 和用户 ID。
local voucherId = ARGV[1]
local userId = ARGV[2]

-- 2. 按课程中的命名规则拼接库存 Key 和购买资格 Set 的 Key。
local stockKey = 'seckill:stock:' .. voucherId
local orderKey = 'seckill:order:' .. voucherId

-- 第一步：检查库存。Key 不存在或无法转换成数字时，stock 为 nil，按库存不足处理。
local stock = tonumber(redis.call('GET', stockKey))
if not stock or stock <= 0 then
    return 1
end

-- 第二步：检查用户是否已经获得该优惠券的购买资格，防止重复下单。
if redis.call('SISMEMBER', orderKey, userId) == 1 then
    return 2
end

-- 第三步：资格检查通过，扣减库存，并将用户 ID 加入购买资格 Set。
-- Redis 执行整个 Lua 脚本时不会与其他命令交错，避免并发请求破坏判断结果。
redis.call('DECR', stockKey)
redis.call('SADD', orderKey, userId)

-- 返回 0 表示取得抢购资格；1 表示库存不足，2 表示重复购买。
return 0
