-- 清除已重算的补传登记：次数与读到时相同才删，期间又有写入的保留。KEYS[1] = 当天的 hash；ARGV = 设备 Key、次数 …
local removed = 0
for i = 1, #ARGV, 2 do
  if redis.call('HGET', KEYS[1], ARGV[i]) == ARGV[i + 1] then
    removed = removed + redis.call('HDEL', KEYS[1], ARGV[i])
  end
end
return removed
