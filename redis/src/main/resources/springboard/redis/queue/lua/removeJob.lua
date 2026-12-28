--[[
key 1 -> Queue:name:succeeded
key 2 -> Queue:name:failed
key 3 -> Queue:name:waiting
key 4 -> Queue:name:active
key 5 -> Queue:name:stalling
key 6 -> Queue:name:jobs
key 7 -> Queue:name:delayed
arg 1 -> jobId
]]

local jobId = ARGV[1]

if (redis.call("sismember", KEYS[1], jobId) + redis.call("sismember", KEYS[2], jobId)) == 0 then
  redis.call("lrem", KEYS[3], 0, jobId)
  redis.call("lrem", KEYS[4], 0, jobId)
end

redis.call("srem", KEYS[1], jobId)
redis.call("srem", KEYS[2], jobId)
redis.call("srem", KEYS[5], jobId)
redis.call("hdel", KEYS[6], jobId)
redis.call("zrem", KEYS[7], jobId)
