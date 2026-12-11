-- 已删除的旧流被其他实例按过期布局读取（XGROUP CREATE MKSTREAM）重新建出来时补删：只删空流，有条目则保留。
-- KEYS[1] 流键。返回 1 已删除，0 不存在或非空。
if redis.call('EXISTS', KEYS[1]) == 1 and redis.call('XLEN', KEYS[1]) == 0 then
  redis.call('DEL', KEYS[1])
  return 1
end
return 0
