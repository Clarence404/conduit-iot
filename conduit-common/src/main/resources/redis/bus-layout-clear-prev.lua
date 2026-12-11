-- 清除上一布局：仅当 prevEpoch 仍为期望值时删 prevEpoch / prevStreams。
-- KEYS[1] 布局 hash；ARGV[1] 期望的 prevEpoch。返回 1 已清除，0 不匹配。
if redis.call('HGET', KEYS[1], 'prevEpoch') == ARGV[1] then
  redis.call('HDEL', KEYS[1], 'prevEpoch', 'prevStreams')
  return 1
end
return 0
