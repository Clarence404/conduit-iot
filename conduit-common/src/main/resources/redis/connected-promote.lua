-- 把一轮已写完整的连接名单登记为最新一轮，原来的最新一轮变成上一轮。返回 1 已登记，0 与上一轮间隔太短（不登记）。
-- KEYS[1] = 登记两轮的 hash；ARGV[1] = 本轮开始时刻，ARGV[2] = 最短间隔（毫秒），ARGV[3] = 保留时长（毫秒）
local current = redis.call('HGET', KEYS[1], 'current')
if current then
  if tonumber(ARGV[1]) - tonumber(current) < tonumber(ARGV[2]) then
    return 0
  end
  redis.call('HSET', KEYS[1], 'previous', current)
end
redis.call('HSET', KEYS[1], 'current', ARGV[1])
redis.call('PEXPIRE', KEYS[1], ARGV[3])
return 1
