-- 全集群吞吐：原子地发布本实例明细、汇总全部存活实例、更新集群峰值，一次往返完成。
-- 不扫描键空间：全部实例明细放在同一个 hash 里，每个实例一个字段，只读这一个 hash。
--
-- KEYS[1] = conduit:throughput:instances（hash：field = instanceId，value = "at|tps|ingestTotal|deadTotal"）
-- KEYS[2] = conduit:throughput:peak（集群峰值文本）
-- ARGV[1] = instanceId
-- ARGV[2] = 本实例速率（文本数字；空串表示未知）
-- ARGV[3] = 本实例累计入库条数
-- ARGV[4] = 本实例累计死信条数
-- ARGV[5] = 明细过期时间（毫秒）：采样时刻早于「现在 - 该值」的字段视为宕机残留，剔除并删除
-- ARGV[6] = hash 整体过期时间（秒），每次发布续期；全部实例停止后整个 hash 自然消失
-- ARGV[7] = 峰值过期时间（秒），每次调用续期
--
-- 返回 {合计速率或空串, 合计累计入库, 合计累计死信, 峰值或空串}，全部为文本。
-- 时刻一律取 Redis 服务端 TIME，不依赖各实例的本地时钟。
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local staleMs = tonumber(ARGV[5])

redis.call('HSET', KEYS[1], ARGV[1], string.format('%.0f', now) .. '|' .. ARGV[2] .. '|' .. ARGV[3] .. '|' .. ARGV[4])
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[6]))

local sumTps = nil
local sumIngest = 0
local sumDead = 0
local all = redis.call('HGETALL', KEYS[1])
for i = 1, #all, 2 do
  local at, tps, ingest, dead = string.match(all[i + 1], '^([^|]*)|([^|]*)|([^|]*)|([^|]*)$')
  local atNum = nil
  if at ~= nil then
    atNum = tonumber(at) -- 未匹配时 at 为 nil，tonumber(nil) 会报错，必须先判断
  end
  if atNum == nil or tonumber(ingest) == nil or tonumber(dead) == nil or (tps ~= '' and tonumber(tps) == nil) then
    redis.call('HDEL', KEYS[1], all[i]) -- 格式不对：不计入合计，直接删除
  elseif now - atNum > staleMs then
    redis.call('HDEL', KEYS[1], all[i]) -- 宕机残留：超过过期时间没有再发布
  else
    sumIngest = sumIngest + tonumber(ingest)
    sumDead = sumDead + tonumber(dead)
    local v = tonumber(tps)
    if v ~= nil then
      sumTps = (sumTps or 0) + v
    end
  end
end

local peakTtl = tonumber(ARGV[7])
local cur = redis.call('GET', KEYS[2])
local peak = ''
if sumTps ~= nil and (cur == false or sumTps > tonumber(cur)) then
  peak = string.format('%.17g', sumTps)
  redis.call('SET', KEYS[2], peak, 'EX', peakTtl)
elseif cur ~= false then
  redis.call('EXPIRE', KEYS[2], peakTtl)
  peak = cur
end

local tpsText = ''
if sumTps ~= nil then
  tpsText = string.format('%.17g', sumTps)
end
return {tpsText, string.format('%.0f', sumIngest), string.format('%.0f', sumDead), peak}
