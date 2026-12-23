-- API 密钥按自然秒固定窗口计数（V0.7-A）。
-- ARGV[1] 密钥键前缀，ARGV[2] 租户键前缀，ARGV[3] 密钥自己的每秒上限；秒取 Redis 服务端时钟（多实例一致），拼成完整键。
-- 键名在脚本内拼出、不经 KEYS 声明，只适用于非 Cluster 的 Redis。
-- 密钥计数总是加一（超限的请求同样计数）；租户计数只在密钥本秒未超出自己的上限时才加一：
-- 一把密钥狂刷时它自己的 429 不占租户额度，同租户其他密钥不被饿死。
-- 返回 {本秒密钥计数, 本秒租户计数}（密钥已超限时租户计数为当前值、未加一）。
local second = redis.call('TIME')[1]
local function key(prefix)
    return prefix .. ':' .. second
end
local function hit(k)
    local n = redis.call('INCR', k)
    if n == 1 then
        redis.call('EXPIRE', k, 2)
    end
    return n
end
local keyCount = hit(key(ARGV[1]))
local tenantCount
if keyCount <= tonumber(ARGV[3]) then
    tenantCount = hit(key(ARGV[2]))
else
    tenantCount = tonumber(redis.call('GET', key(ARGV[2])) or '0')
end
return {keyCount, tenantCount}
