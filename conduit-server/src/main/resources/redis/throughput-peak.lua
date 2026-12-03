-- 集群吞吐峰值：只在新值更大时才写（「大于才写」），并续期；返回当前峰值（文本），尚无峰值时返回空串。
-- KEYS[1] = conduit:throughput:peak
-- ARGV[1] = 本次集群速率（文本数字；空串表示本次速率未知，只读取不写入）
-- ARGV[2] = 过期时间（秒），每次调用都续期，只要集群里还有 server 在采样，峰值就不会丢
local cur = redis.call('GET', KEYS[1])
local v = tonumber(ARGV[1])
if v ~= nil and (cur == false or v > tonumber(cur)) then
  redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
  return ARGV[1]
end
if cur ~= false then
  redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
  return cur
end
return ''
