-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_ROUTE_PLACE).
-- Code is verbatim; comments are translated to English.
-- ARGV: prefix, session_id, scope_id, expiry_ts, session_ttl,
--       scope_concurrency, pod_concurrency, max_pods, now
local pfx      = ARGV[1]
local sid      = ARGV[2]
local scope    = ARGV[3]
local expiry   = ARGV[4]
local sttl     = ARGV[5]
local scope_cc = tonumber(ARGV[6])
local pod_cc   = tonumber(ARGV[7])
local max_pods = tonumber(ARGV[8])
local now      = tonumber(ARGV[9])

local skey = pfx .. 'session:' .. sid

-- 1. Read the existing affinity binding
local flat = redis.call('HGETALL', skey)
if #flat > 0 then
  local m = {}
  for i = 1, #flat, 2 do m[flat[i]] = flat[i + 1] end
  -- 2. Rubble self-defence (same as LUA_EVICT): the hash exists but lacks scope_id/pod_id/expiry
  --    (a half-written key edited externally) -> clean up both places ourselves and **fall through
  --    to a fresh placement** (the affinity information can no longer be trusted; do not
  --    return rubble -- comparing tonumber(m['expiry']) against nil below is a Lua runtime error
  --    that would make route for this session fail with 500 forever).
  if m['scope_id'] == nil or m['pod_id'] == nil or m['expiry'] == nil then
    redis.call('ZREM', pfx .. 'session_expiry', sid)
    redis.call('DEL', skey)
  -- 3. Affinity hit and not expired -> only extend, do not re-take quota, do not switch Pod
  --    (scenario A). Precondition: the Pod registration still exists (info exists). A session
  --    newly placed inside the notify_pod_dead cleanup window would, if it kept refreshing, spin
  --    forever against an already-deleted sse_url -- and every round extends expiry, so the
  --    sweeper could never collect it. Treat it as a dead binding -> lazy reclaim and re-place.
  -- 4. Everything else (expired / Pod registration gone) -> lazily reclaim the old binding (inline
  --    EVICT; does not trigger idle_consider, empty-Pod reclaim is left to the sweeper empty-Pod
  --    pass) and return rebind, so the handler retries with a first-fit result -- **no placement
  --    happens within this call**. Placement only happens in calls without a binding (scope
  --    affinity hold, 2026-09-scope-affinity-hold): the scope passed in is either the bound scope
  --    the caller wants to keep (hold and extend) or the first-fit result for a new session (fresh
  --    placement); if a call that saw a binding placed directly into the passed-in scope it could
  --    deploy the session into a scope that has been disabled/deleted.
  elseif m['scope_id'] == scope and tonumber(m['expiry']) > now
     and redis.call('EXISTS', pfx .. 'pod:' .. scope .. ':' .. m['pod_id'] .. ':info') == 1 then
    redis.call('HSET', skey, 'expiry', expiry, 'session_ttl', sttl)
    redis.call('ZADD', pfx .. 'session_expiry', expiry, sid)
    return {'refresh', m['pod_id']}
  else
    local old_scope, old_pod = m['scope_id'], m['pod_id']
    redis.call('SREM', pfx .. 'scope:' .. old_scope .. ':sessions', sid)
    redis.call('SREM', pfx .. 'pod:' .. old_scope .. ':' .. old_pod .. ':sessions', sid)
    redis.call('ZREM', pfx .. 'session_expiry', sid)
    redis.call('DEL', skey)
    return {'rebind', ''}
  end
end

-- 5. Scope gate: SCARD is the number of active chat_sessions
if redis.call('SCARD', pfx .. 'scope:' .. scope .. ':sessions') >= scope_cc then
  return {'scope_full', ''}
end

-- 6. first-fit: take the first Pod with a free slot, in admission order
local pods = redis.call('ZRANGE', pfx .. 'scope:' .. scope .. ':pods', 0, -1)
local chosen = ''
for _, pod in ipairs(pods) do
  if redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions') < pod_cc then
    chosen = pod
    break
  end
end

-- 7. All existing Pods are full: max_pods reached -> scope_full; otherwise need_acquire
--    (the handler calls RM)
if chosen == '' then
  if #pods >= max_pods then
    return {'scope_full', ''}
  end
  return {'need_acquire', ''}
end

-- 8. Atomic commit: write all four places; when reusing a Pod clear idle_notified (the idle
--    marker becomes invalid)
redis.call('SADD', pfx .. 'scope:' .. scope .. ':sessions', sid)
redis.call('SADD', pfx .. 'pod:' .. scope .. ':' .. chosen .. ':sessions', sid)
redis.call('HSET', skey, 'scope_id', scope, 'pod_id', chosen,
           'expiry', expiry, 'session_ttl', sttl)
redis.call('ZADD', pfx .. 'session_expiry', expiry, sid)
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. chosen .. ':idle_notified')
return {'placed', chosen}
