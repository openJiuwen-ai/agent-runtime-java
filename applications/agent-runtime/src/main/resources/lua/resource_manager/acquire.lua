-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_ACQUIRE).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, deploy_ver, deploy_token, deadline, now
local pfx = ARGV[1]
local scope = ARGV[2]
local want_ver = ARGV[3]
local token = ARGV[4]
local deadline = tonumber(ARGV[5])
local now = tonumber(ARGV[6])

local cfg_key = pfx .. 'resource:scope:' .. scope .. ':config'
local max_pods = tonumber(redis.call('HGET', cfg_key, 'max_pods'))
if max_pods == nil then
  return {'no_config', '', ''}
end

local dep_key = pfx .. 'resource:scope:' .. scope .. ':deploying'
redis.call('ZREMRANGEBYSCORE', dep_key, '-inf', now)

-- 1. Reuse a warm Pod of this scope; skip those whose deploy_ver or generation does not match
--    (after a class-A change, old-version warm Pods, and after config_refresh, old-generation warm
--    Pods, are reclaimed version/generation-aware by reclaim and never handed to new traffic,
--    scenarios M / M-R). **Declared members are exempt** (2026-10 routing supply mode): the physical
--    shape of an externally pre-built Pod is decided by the customer's StatefulSet and the runtime
--    has no right to roll it, so version/generation retirement is switched off entirely for
--    external Pods. The exemption criterion is membership in the declared table, not the external
--    flag of pod:info: when a scope is deleted / excluded by routing the declared key is DELeted,
--    the external Pods lose the exemption and return to the regular sunset reclaim (converging to
--    the same semantics as full mode).
local cfg_gen = redis.call('HGET', cfg_key, 'generation') or ''
local declared_key = pfx .. 'resource:scope:' .. scope .. ':declared'
local idle_key = pfx .. 'resource:scope:' .. scope .. ':idle'
local idle = redis.call('SMEMBERS', idle_key)
for _, pod in ipairs(idle) do
  local info_key = pfx .. 'resource:pod:' .. pod .. ':info'
  local ver = redis.call('HGET', info_key, 'deploy_ver')
  local gen = redis.call('HGET', info_key, 'generation') or ''
  local declared = redis.call('HEXISTS', declared_key, pod)
  if declared == 1 or (ver == want_ver and gen == cfg_gen) then
    redis.call('SREM', idle_key, pod)
    redis.call('DEL', pfx .. 'resource:pod:' .. pod .. ':idle_since')
    local url = redis.call('HGET', pfx .. 'resource:pod:' .. pod .. ':info', 'pod_sse_url')
    return {'reuse', pod, url}
  end
end

-- 2. No matching warm Pod: check max_pods (deploying placeholders included, preventing
--    concurrent over-provisioning)
local total = redis.call('ZCARD', pfx .. 'resource:scope:' .. scope .. ':pods')
           + redis.call('ZCARD', dep_key)
-- Drain epoch active (sunset drain) -> capacity cap +SURGE_MARGIN (hard-coded to 1 for now, aligned
-- with sweeper.DRAIN_SURGE_MARGIN): sunset old Pods keep their slots until drain_until, and without
-- headroom the replacement Pods of the new generation would have nowhere to deploy (2026-09-17
-- graceful drain headroom)
local cap = max_pods
if redis.call('EXISTS', pfx .. 'resource:scope:' .. scope .. ':drain_until') == 1 then
  cap = cap + 1
end
if total >= cap then
  return {'max_reached', '', ''}
end

-- 3. Placeholder deploy_token (score=deadline: crash leftovers are cleared by the next gate)
redis.call('ZADD', dep_key, deadline, token)
return {'need_deploy', '', ''}
