-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_POP_IDLE).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, pod_id, scope_id
local pfx = ARGV[1]
local pod = ARGV[2]
local scope = ARGV[3]

-- A follower takes over the busy bookkeeping of the leader's new Pod (same as the reuse branch of
-- LUA_ACQUIRE): pop it out of the idle pool + clear idle_since. Idempotent: for a non-idle member
-- (request-driven leader registered with idle_flag=False / already popped by a concurrent acquire)
-- both commands are no-ops. Without popping, autoscale's warm floor counts the busy Pod as a hot
-- standby and min_idle is never rebuilt (2026-09-17 follower_reuse leak record: the pool got stuck
-- on 1 busy Pod with no refill).
redis.call('SREM', pfx .. 'resource:scope:' .. scope .. ':idle', pod)
redis.call('DEL', pfx .. 'resource:pod:' .. pod .. ':idle_since')
return {'ok'}
