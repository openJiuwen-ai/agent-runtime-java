-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_CLEANUP_POD).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, pod_id -- notify_pod_dead clears all registrations of this (scope,pod)
-- (session eviction is done first by the caller, one LUA_EVICT per session; this only clears the
-- three registrations + the Pod keys)
local pfx = ARGV[1]
local scope = ARGV[2]
local pod = ARGV[3]
redis.call('ZREM', pfx .. 'scope:' .. scope .. ':pods', pod)
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions')
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. pod .. ':info')
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. pod .. ':idle_notified')
redis.call('SREM', pfx .. 'pods:registered', scope .. ':' .. pod)
redis.call('SREM', pfx .. 'pods:' .. pod .. ':scopes', scope)
return {'ok'}
