-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_PURGE).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, pod_id
local pfx = ARGV[1]
local pod = ARGV[2]
local scope = redis.call('HGET', pfx .. 'resource:pod:' .. pod .. ':info', 'scope_id')

redis.call('DEL', pfx .. 'resource:pod:' .. pod .. ':info')
redis.call('DEL', pfx .. 'resource:pod:' .. pod .. ':idle_since')
redis.call('DEL', pfx .. 'resource:pod:' .. pod .. ':health_fails')
if scope then
  redis.call('ZREM', pfx .. 'resource:scope:' .. scope .. ':pods', pod)
  redis.call('SREM', pfx .. 'resource:scope:' .. scope .. ':idle', pod)
end
redis.call('SREM', pfx .. 'resource:pods:all', pod)
return {'ok', scope or ''}
