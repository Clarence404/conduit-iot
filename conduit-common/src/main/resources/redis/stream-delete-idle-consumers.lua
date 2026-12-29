-- 删除一条流的全部消费组中没有未确认消息、且空闲超过指定时长的消费者，返回删除个数。
-- KEYS[1] = 流；ARGV[1] = 最短空闲（毫秒）
if redis.call('EXISTS', KEYS[1]) == 0 then
  return 0
end
local function field(row, name)
  for i = 1, #row, 2 do
    if row[i] == name then return row[i + 1] end
  end
end
local minIdle = tonumber(ARGV[1])
local deleted = 0
for _, group in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
  local groupName = field(group, 'name')
  for _, consumer in ipairs(redis.call('XINFO', 'CONSUMERS', KEYS[1], groupName)) do
    if field(consumer, 'pending') == 0 and field(consumer, 'idle') >= minIdle then
      redis.call('XGROUP', 'DELCONSUMER', KEYS[1], groupName, field(consumer, 'name'))
      deleted = deleted + 1
    end
  end
end
return deleted
