-- 总线布局翻倍切换：原子校验「当前无 prevEpoch 且新 S 恰为当前 S 的 2 倍」，通过后写入新布局。
-- KEYS[1] 布局 hash；ARGV[1] 新 S。
-- 返回：{"OK", HGETALL...} 或 {"ERR", code}，code 为 LAYOUT_NOT_INITIALIZED / LAYOUT_SWITCH_IN_PROGRESS / INVALID_STREAM_COUNT
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {'ERR', 'LAYOUT_NOT_INITIALIZED'}
end
if redis.call('HEXISTS', KEYS[1], 'prevEpoch') == 1 then
  return {'ERR', 'LAYOUT_SWITCH_IN_PROGRESS'}
end
local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
local streams = tonumber(redis.call('HGET', KEYS[1], 'streams'))
if tonumber(ARGV[1]) ~= streams * 2 then
  return {'ERR', 'INVALID_STREAM_COUNT'}
end
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
redis.call('HSET', KEYS[1], 'epoch', epoch + 1, 'streams', ARGV[1], 'prevEpoch', epoch,
  'prevStreams', streams, 'switchedAt', now)
local all = redis.call('HGETALL', KEYS[1])
table.insert(all, 1, 'OK')
return all
