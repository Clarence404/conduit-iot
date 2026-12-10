-- 旧 epoch 封口并交接后的迟到条目：统计起点（不含）之后的条目数，最多 ARGV[2] 条，只读。
-- KEYS[1] 流键；ARGV[1] 起点 id（不含）；ARGV[2] 最多条数。返回 {条数, 最后一条的 id（没有为空串）}
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {0, ''}
end
local r = redis.call('XRANGE', KEYS[1], '(' .. ARGV[1], '+', 'COUNT', tonumber(ARGV[2]))
if #r == 0 then
  return {0, ''}
end
return {#r, r[#r][1]}
