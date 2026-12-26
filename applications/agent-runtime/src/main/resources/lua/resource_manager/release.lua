-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_RELEASE).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, pod_id, scope_id, now
local pfx = ARGV[1]
local pod = ARGV[2]
local scope = ARGV[3]
local now = ARGV[4]

-- A PURGEd Pod (info already cleared) must not be revived as an idle ghost member by a replayed
-- release: the view snapshot of reconcile stale and PURGE have a TOCTOU (enumerate first, get
-- reclaimed, then replay SADD), and so does the fire-and-forget of idle_consider. Ghost members
-- inflate the idle count (autoscale pre-warms too little) and are never reclaimed (idle_since is
-- missing, reclaim skips them).
if redis.call('EXISTS', pfx .. 'resource:pod:' .. pod .. ':info') == 0 then
  return {'false'}
end

-- Idempotent: the pod_ttl timer starts only on the **first transition** into the idle pool (SADD
-- returns 1 = newly entered). Repeated/late releases (periodic replays of reconcile stale, dedup
-- resends of idle_consider) must not refresh idle_since -- otherwise reclaim's aged>=pod_ttl is
-- never reached and idle Pods are never reclaimed. Going idle again after being popped by acquire
-- (SREM out of idle) is a new idle period and restarts the timer (semantics unchanged).
if redis.call('SADD', pfx .. 'resource:scope:' .. scope .. ':idle', pod) == 1 then
  redis.call('SET', pfx .. 'resource:pod:' .. pod .. ':idle_since', now)
end
return {'true'}
