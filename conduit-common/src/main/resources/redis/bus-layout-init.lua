-- 总线布局初始化：键不存在才写（原子），返回最终布局的 HGETALL。
-- KEYS[1] 布局 hash；ARGV[1] 流条数 S；ARGV[2] "1" 表示从旧单流升级（写 prevEpoch=0, prevStreams=1）
if redis.call('EXISTS', KEYS[1]) == 0 then
  local t = redis.call('TIME')
  local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
  redis.call('HSET', KEYS[1], 'epoch', 1, 'streams', ARGV[1], 'switchedAt', now)
  if ARGV[2] == '1' then
    redis.call('HSET', KEYS[1], 'prevEpoch', 0, 'prevStreams', 1)
  end
end
return redis.call('HGETALL', KEYS[1])
