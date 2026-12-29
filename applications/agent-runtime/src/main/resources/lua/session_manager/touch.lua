-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_TOUCH).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, session_id, now, default_session_ttl
local pfx = ARGV[1]
local sid = ARGV[2]
local now = tonumber(ARGV[3])
local def_ttl = tonumber(ARGV[4])
local skey = pfx .. 'session:' .. sid

local flat = redis.call('HGETALL', skey)
if #flat == 0 then
  return {'false', ''}              -- session does not exist -> the gateway falls back to a new route
end
local m = {}
for i = 1, #flat, 2 do m[flat[i]] = flat[i + 1] end

-- Rubble self-defence (same as LUA_EVICT): a half-written hash lacking scope_id/pod_id/expiry
-- (key edited externally) -> clean up both places and report "does not exist" (the gateway falls
-- back to a new route). Never raise -- comparing tonumber(m['expiry']) <= now against nil below is
-- a Lua runtime error (EVAL raises ResponseError) and touch for this session would fail with 500
-- forever.
if m['scope_id'] == nil or m['pod_id'] == nil or m['expiry'] == nil then
  redis.call('ZREM', pfx .. 'session_expiry', sid)
  redis.call('DEL', skey)
  return {'false', ''}
end

-- Lazy fallback: if already expired, evict right here instead of waiting for the sweeper
if tonumber(m['expiry']) <= now then
  redis.call('SREM', pfx .. 'scope:' .. m['scope_id'] .. ':sessions', sid)
  redis.call('SREM', pfx .. 'pod:' .. m['scope_id'] .. ':' .. m['pod_id'] .. ':sessions', sid)
  redis.call('ZREM', pfx .. 'session_expiry', sid)
  redis.call('DEL', skey)
  return {'false', ''}
end

-- session_ttl is read in place from the session HASH (does not depend on scope:config, avoiding
-- an inconsistent fallback after cache invalidation)
local ttl = tonumber(m['session_ttl']) or def_ttl
local new_expiry = now + ttl
redis.call('HSET', skey, 'expiry', tostring(new_expiry))
redis.call('ZADD', pfx .. 'session_expiry', new_expiry, sid)
return {'true', m['pod_id']}
