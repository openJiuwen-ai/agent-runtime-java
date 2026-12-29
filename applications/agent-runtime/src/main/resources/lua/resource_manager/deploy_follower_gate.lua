-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_DEPLOY_FOLLOWER_GATE).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, follower_id, max_followers, deadline, now
-- Atomic admission to the waiting room of deploy lock losers (followers). The ZSET uses the deadline
-- (second-level timestamp) as score: first ZREMRANGEBYSCORE clears expired members (fallback for a
-- crashed waiting process, nothing leaks), then ZADD first + ZCARD over-limit self-withdrawal (even
-- simultaneous arrivals cannot be over-admitted).
local pfx = ARGV[1]
local scope = ARGV[2]
local follower = ARGV[3]
local max = tonumber(ARGV[4])
local deadline = tonumber(ARGV[5])
local now = tonumber(ARGV[6])

local key = pfx .. 'resource:scope:' .. scope .. ':deploy_followers'
redis.call('ZREMRANGEBYSCORE', key, '-inf', now)
redis.call('ZADD', key, deadline, follower)
if redis.call('ZCARD', key) > max then
  redis.call('ZREM', key, follower)
  return {'false'}
end
return {'true'}
