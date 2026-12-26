-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_SWEEP_IDLE_NOTIFY).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, pod_id   (idle_notified TTL fixed at 60s)
local pfx = ARGV[1]
local scope = ARGV[2]
local pod = ARGV[3]

-- 1. A non-empty Pod is skipped directly (no notification, no ZREM)
if redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions') ~= 0 then
  return {'false'}
end
-- 2. 60s dedup: the same empty Pod is notified only once within 60s; retry possible after expiry
if not redis.call('SET', pfx .. 'pod:' .. scope .. ':' .. pod .. ':idle_notified',
                  '1', 'EX', 60, 'NX') then
  return {'false'}
end
-- 3. Atomic ZREM: leave the first-fit candidates immediately (closes the window where route picks
--    the Pod directly during reclaim, race A)
redis.call('ZREM', pfx .. 'scope:' .. scope .. ':pods', pod)
return {'true'}
