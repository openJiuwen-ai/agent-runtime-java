-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_REGISTER).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, pod_id, scope_id, pod_sse_url, pod_ip, namespace, deploy_ver,
--       deploy_token, idle_flag(0/1), now, sse_port, health_path, external(0/1)
local pfx = ARGV[1]
local pod = ARGV[2]
local scope = ARGV[3]
local url = ARGV[4]
local ip = ARGV[5]
local ns = ARGV[6]
local ver = ARGV[7]
local token = ARGV[8]
local idle_flag = ARGV[9]
local now = ARGV[10]
local sse_port = ARGV[11]
local health_path = ARGV[12]
local external = ARGV[13]

-- sse_port/health_path are baked into the Pod record: after a class-A change the scope's current
-- config has moved to a new generation, and health probing (scenario N) must hit the Pod with the
-- Pod's own contract parameters, otherwise existing old Pods would be probed on the wrong path and
-- misjudged half-dead (breaking the sunset promise "existing sessions are not affected").
-- generation is stamped server-side (the scope's current generation in scope:config at registration
-- time; config_refresh's HINCRBY sunset marker): registration and bump queue atomically on the
-- single Redis thread -- if a refresh happens in the middle of a deploy, a Pod registered after the
-- bump naturally belongs to the new generation and is not wrongly sunset (a refresh does not change
-- the config, so that Pod's pod_spec already matches the current config)
local gen = redis.call('HGET', pfx .. 'resource:scope:' .. scope .. ':config',
                       'generation') or ''
redis.call('HSET', pfx .. 'resource:pod:' .. pod .. ':info',
           'scope_id', scope, 'pod_sse_url', url, 'pod_ip', ip,
           'namespace', ns, 'deploy_ver', ver, 'phase', 'created',
           'created_ts', now, 'sse_port', sse_port, 'health_path', health_path,
           'generation', gen)
if external == '1' then
  -- Identity marker of an external Pod in routing mode: only carries "purge does not physically
  -- delete / watch skips the K8s phase check"; the version/generation exemption criterion is the
  -- declared table (ACQUIRE side), not this flag
  redis.call('HSET', pfx .. 'resource:pod:' .. pod .. ':info', 'external', '1')
end
redis.call('ZADD', pfx .. 'resource:scope:' .. scope .. ':pods', now, pod)
redis.call('SADD', pfx .. 'resource:pods:all', pod)
-- External registration passes an empty token: ZREM of a missing member is a no-op (deploying
-- placeholders are unrelated to external registration)
redis.call('ZREM', pfx .. 'resource:scope:' .. scope .. ':deploying', token)
if idle_flag == '1' then
  -- Hot-standby Pod: enters the idle pool (satisfies invariant 5; reclaim protects it with the
  -- min_idle floor and does not start reclaim timing on it)
  redis.call('SADD', pfx .. 'resource:scope:' .. scope .. ':idle', pod)
  redis.call('SET', pfx .. 'resource:pod:' .. pod .. ':idle_since', now)
end
return {'ok'}
