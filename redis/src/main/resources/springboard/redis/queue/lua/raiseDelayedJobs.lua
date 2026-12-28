--[[
Move delayed jobs whose time has come from `delayed` to `waiting`.

Bounded per invocation. Redis is single-threaded and a Lua script is atomic, so an uncapped drain of
a mass-expiry burst (every timer written with the same deadline) blocks every other client for the
whole run, hands the replication buffer millions of writes in one shot, and can trip
repl-timeout/cluster-node-timeout into a failover mid-script. The caller re-invokes immediately
while `morePending` is 1, turning one long stall into many short scripts that interleave with
normal traffic.

Each batch is removed from `delayed` as soon as it is pushed, so the cap can stop at any point
without stranding jobs. (The previous version raised in a loop and then issued a single blanket
`zremrangebyscore` for the whole due range — correct only because the loop was unbounded.)

key 1 -> Queue:name:delayed
key 2 -> Queue:name:waiting
arg 1 -> ms timestamp ("now")
arg 2 -> debounce window (in milliseconds)
arg 3 -> max jobs to raise in this invocation

returns {numRaised, nextTermTimestamp, morePending}
  nextTermTimestamp is -1 when nothing is left in `delayed`
  morePending is 1 when jobs are still due right now and the caller should come straight back
--]]

local now = ARGV[1]
local debounce = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])

-- Keep well under Lua's unpack argument ceiling.
local maxUnpack = 1000
local raised = 0

while raised < limit do
  local take = math.min(maxUnpack, limit - raised)
  -- Always read the head: each batch is removed below, so the window slides forward.
  local raising = redis.call("zrangebyscore", KEYS[1], 0, now, "LIMIT", 0, take)
  local numRaising = #raising
  if numRaising == 0 then
    break
  end

  -- lpush (not rpush) so a job that keeps throwing can't hog the consumers and starve the system.
  redis.call("lpush", KEYS[2], unpack(raising))
  redis.call("zrem", KEYS[1], unpack(raising))
  raised = raised + numRaising

  if numRaising < take then
    break
  end
end

local morePending = 0
if redis.call("zcount", KEYS[1], 0, now) > 0 then
  morePending = 1
end

local head = redis.call("zrange", KEYS[1], 0, 0, "WITHSCORES")
local nearTerm = -1
if next(head) ~= nil then
  local proximal = redis.call("zrevrangebyscore", KEYS[1], head[2] + debounce, 0, "WITHSCORES", "LIMIT", 0, 1)
  nearTerm = proximal[2]
end

return {raised, nearTerm, morePending}
