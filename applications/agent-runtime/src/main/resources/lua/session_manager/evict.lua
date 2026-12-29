-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_EVICT).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, session_id
local pfx = ARGV[1]
local sid = ARGV[2]
local skey = pfx .. 'session:' .. sid
local flat = redis.call('HGETALL', skey)
if #flat == 0 then
  return {'noop', '', '', '0'}      -- already cleaned up (concurrent evict / double call), idempotent
end
local m = {}
for i = 1, #flat, 2 do m[flat[i]] = flat[i + 1] end
local scope, pod = m['scope_id'], m['pod_id']

-- Rubble self-defence: the hash exists but lacks scope_id/pod_id (a half-written key edited
-- externally) -> we can only clean up its own two places (the scope/pod sets cannot be located).
-- Never raise -- a single bad key would make the expiry pass die on the same sid every tick
-- (crash loop = sessions never expire, empty Pods never turn idle).
if scope == nil or pod == nil then
  redis.call('ZREM', pfx .. 'session_expiry', sid)
  redis.call('DEL', skey)
  return {'rubble', '', '', '0'}
end

-- Delete from all four places together (invariant 1)
redis.call('SREM', pfx .. 'scope:' .. scope .. ':sessions', sid)
redis.call('SREM', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', sid)
redis.call('ZREM', pfx .. 'session_expiry', sid)
redis.call('DEL', skey)

local remaining = redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions')
return {'evicted', scope, pod, tostring(remaining)}
