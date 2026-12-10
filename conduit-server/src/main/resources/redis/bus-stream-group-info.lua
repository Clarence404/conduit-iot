-- 上行流在入库消费组中的状态（布局服务判断旧流可否删除、采集积压仪表用），只读。
-- KEYS[1] 流键；ARGV[1] 消费组名。
-- 返回 {流存在 0/1, 组存在 0/1, 待确认条数, 未读条数 lag（Redis 无法计算时为 -1）, 组的 last-delivered-id, 流的 last-generated-id}
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {0, 0, 0, -1, '', ''}
end
local lastGenerated = ''
local info = redis.call('XINFO', 'STREAM', KEYS[1])
for i = 1, #info, 2 do
  if info[i] == 'last-generated-id' then
    lastGenerated = info[i + 1]
  end
end
local groups = redis.call('XINFO', 'GROUPS', KEYS[1])
for _, g in ipairs(groups) do
  local name, pending, lag, delivered = nil, 0, -1, ''
  for i = 1, #g, 2 do
    local f = g[i]
    if f == 'name' then
      name = g[i + 1]
    elseif f == 'pending' then
      pending = g[i + 1]
    elseif f == 'lag' then
      -- lag 为 nil 时在 Lua 中是 false
      if g[i + 1] then
        lag = g[i + 1]
      end
    elseif f == 'last-delivered-id' then
      delivered = g[i + 1]
    end
  end
  if name == ARGV[1] then
    return {1, 1, pending, lag, delivered, lastGenerated}
  end
end
return {1, 0, 0, -1, '', lastGenerated}
