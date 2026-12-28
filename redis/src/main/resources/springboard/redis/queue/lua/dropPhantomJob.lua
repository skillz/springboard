--[[
Drop a job id that was acquired from `waiting` but has no data in the `jobs` hash — the job was
removed after BRPOPLPUSH handed its id out. Without this the id stays in `active`, the stall check
shuttles it back to `waiting`, a worker acquires it again, and it cycles forever while emitting a
bogus `stalled` event each round.

key 1 -> Queue:name:active
key 2 -> Queue:name:stalling
arg 1 -> jobId

returns the number of entries removed from `active`
]]

local jobId = ARGV[1]
local removed = redis.call("lrem", KEYS[1], 0, jobId)
redis.call("srem", KEYS[2], jobId)
return removed
