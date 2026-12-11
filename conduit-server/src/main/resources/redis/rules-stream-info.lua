-- 规则运行时读一条上行流的位置信息（截断检测、积压与交接判断用），只读。
-- KEYS[1] 流键。
-- 返回 {流存在 0/1, 首条目 id（流为空为 ''）, last-generated-id, max-deleted-entry-id, Redis 当前毫秒,
--       entries-added（历史上写入过的总条数）, length（当前条数）}
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {0, '', '0-0', '0-0', now, 0, 0}
end
local lastGenerated, maxDeleted, added, length = '0-0', '0-0', 0, 0
local info = redis.call('XINFO', 'STREAM', KEYS[1])
for i = 1, #info, 2 do
  if info[i] == 'last-generated-id' then
    lastGenerated = info[i + 1]
  elseif info[i] == 'max-deleted-entry-id' then
    maxDeleted = info[i + 1]
  elseif info[i] == 'entries-added' then
    added = info[i + 1]
  elseif info[i] == 'length' then
    length = info[i + 1]
  end
end
local first = ''
local head = redis.call('XRANGE', KEYS[1], '-', '+', 'COUNT', 1)
if #head > 0 then
  first = head[1][1]
end
return {1, first, lastGenerated, maxDeleted, now, added, length}
