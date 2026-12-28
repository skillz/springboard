--[[
Requeue a job for another attempt: move it out of its terminal set back to `waiting`.

Two guards, both preventing a "phantom" — an id sitting in `waiting`/`active` with no data in the
`jobs` hash, which a worker acquires, finds empty, and leaves behind to cycle forever:

  1. The job data must still exist. Pushing the id of a removed job creates a phantom outright.
  2. The id is cleared from BOTH terminal sets, not just `failed`. removeJob only clears
     `waiting`/`active` when the id is in neither terminal set, yet it deletes the job data
     unconditionally — so an id left in `succeeded` by a retry would survive a later removeJob as a
     phantom.

key 1 -> Queue:name:failed
key 2 -> Queue:name:waiting
key 3 -> Queue:name:jobs
key 4 -> Queue:name:succeeded
arg 1 -> jobId

returns 1 if the job was requeued, 0 if it no longer exists
]]

local jobId = ARGV[1]

redis.call("srem", KEYS[1], jobId)
redis.call("srem", KEYS[4], jobId)

if redis.call("hexists", KEYS[3], jobId) == 0 then
  -- No job data: clear stale membership rather than pushing a phantom into `waiting`.
  return 0
end

redis.call("lpush", KEYS[2], jobId)
return 1
