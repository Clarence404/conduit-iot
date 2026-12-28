-- 释放锁：仍由自己持有才删。KEYS[1] = 锁；ARGV[1] = 持有者
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
