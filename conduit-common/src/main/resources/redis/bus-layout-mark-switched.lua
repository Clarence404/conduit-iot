-- 报告某 transport 实例已切到指定 epoch：SADD 与续期 TTL 原子执行（每次报告都把集合 TTL 续满）。
-- KEYS[1] switched 集合；ARGV[1] 实例 id；ARGV[2] TTL 秒。返回 SADD 的结果。
local added = redis.call('SADD', KEYS[1], ARGV[1])
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
return added
