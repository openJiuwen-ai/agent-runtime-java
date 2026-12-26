-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_REGISTER_POD).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, pod_id, sse_url, deploy_ver
local pfx = ARGV[1]
local scope = ARGV[2]
local pod = ARGV[3]
local sse_url = ARGV[4]
local deploy_ver = ARGV[5]

-- Write all three registrations + the admission-order score (invariant 5: registration is the
-- only path into scope:pods)
local seq = redis.call('INCR', pfx .. 'scope:' .. scope .. ':pod_seq')
redis.call('ZADD', pfx .. 'scope:' .. scope .. ':pods', seq, pod)
redis.call('HSET', pfx .. 'pod:' .. scope .. ':' .. pod .. ':info',
           'sse_url', sse_url, 'deploy_ver', deploy_ver)
redis.call('SADD', pfx .. 'pods:registered', scope .. ':' .. pod)
redis.call('SADD', pfx .. 'pods:' .. pod .. ':scopes', scope)
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. pod .. ':idle_notified')
return {'ok'}
