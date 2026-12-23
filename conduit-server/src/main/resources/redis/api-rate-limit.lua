-- API 密钥按自然秒固定窗口计数（V0.7-A）。
-- ARGV[1] 密钥键前缀，ARGV[2] 租户键前缀；秒取 Redis 服务端时钟（多实例一致），拼成完整键。
-- 键名在脚本内拼出、不经 KEYS 声明，只适用于非 Cluster 的 Redis。
-- 返回 {本秒密钥计数, 本秒租户计数}；超限的请求同样计数。
local second = redis.call('TIME')[1]
local function hit(prefix)
    local key = prefix .. ':' .. second
    local n = redis.call('INCR', key)
    if n == 1 then
        redis.call('EXPIRE', key, 2)
    end
    return n
end
return {hit(ARGV[1]), hit(ARGV[2])}
