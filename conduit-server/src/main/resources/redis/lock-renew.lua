-- 续期锁：仍由自己持有才续。KEYS[1] = 锁；ARGV[1] = 持有者，ARGV[2] = 有效期（毫秒）
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
return 0
