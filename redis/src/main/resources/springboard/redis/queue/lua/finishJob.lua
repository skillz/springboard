--[[
Atomically finalize a processed job and apply its outcome.
Status, decremented retries, stacktraces and the (absolute) retry time are all
computed by the caller and passed in; this script just performs the branch.

key 1 -> Queue:name:active
key 2 -> Queue:name:stalling
key 3 -> Queue:name:jobs
key 4 -> Queue:name:waiting
key 5 -> Queue:name:delayed
key 6 -> Queue:name:earlierDelayed   (pub/sub channel)
key 7 -> Queue:name:succeeded
key 8 -> Queue:name:failed
key 9 -> Queue:name:events           (pub/sub channel)

arg 1 -> jobId
arg 2 -> status                   ("succeeded" | "failed" | "retrying")
arg 3 -> jobData (JSON)           already reflects new status / retries / stacktraces
arg 4 -> remove                   ("1" => hdel the job, "0" => keep) for succeeded/failed
arg 5 -> delayTime                retrying only: "-1" => lpush waiting now, else absolute ms
arg 6 -> sendEvents               ("1" | "0")
arg 7 -> eventData (JSON)         payload published to the events channel when sendEvents

returns the status string
]]

local jobId = ARGV[1]
local status = ARGV[2]

redis.call("lrem", KEYS[1], 0, jobId)
redis.call("srem", KEYS[2], jobId)

if status == "succeeded" then
  if ARGV[4] == "1" then
    redis.call("hdel", KEYS[3], jobId)
  else
    redis.call("hset", KEYS[3], jobId, ARGV[3])
    redis.call("sadd", KEYS[7], jobId)
  end
elseif status == "failed" then
  if ARGV[4] == "1" then
    redis.call("hdel", KEYS[3], jobId)
  else
    redis.call("hset", KEYS[3], jobId, ARGV[3])
    redis.call("sadd", KEYS[8], jobId)
  end
elseif status == "retrying" then
  redis.call("hset", KEYS[3], jobId, ARGV[3])
  if ARGV[5] == "-1" then
    redis.call("lpush", KEYS[4], jobId)
  else
    redis.call("zadd", KEYS[5], tonumber(ARGV[5]), jobId)
    redis.call("publish", KEYS[6], ARGV[5])
  end
end

if ARGV[6] == "1" then
  redis.call("publish", KEYS[9], ARGV[7])
end

return status
