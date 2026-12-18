-- Port of agent_runtime/resource_manager/lua_scripts.py (LUA_PLACEHOLDER).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, scope_id, deploy_token, deadline, now
-- Autoscale-only placeholder: check max_pods (deploying placeholders included) + place the
-- placeholder, **never touching the idle pool** (the reuse branch of LUA_ACQUIRE pops a matching warm
-- Pod out of idle; refilling hot standbys must not consume the warm pool).
local pfx = ARGV[1]
local scope = ARGV[2]
local token = ARGV[3]
local deadline = tonumber(ARGV[4])
local now = tonumber(ARGV[5])
local max_pods = tonumber(redis.call('HGET', pfx .. 'resource:scope:' .. scope .. ':config', 'max_pods'))
if max_pods == nil then
  return {'no_config'}
end
local dep_key = pfx .. 'resource:scope:' .. scope .. ':deploying'
redis.call('ZREMRANGEBYSCORE', dep_key, '-inf', now)
local total = redis.call('ZCARD', pfx .. 'resource:scope:' .. scope .. ':pods')
           + redis.call('ZCARD', dep_key)
-- Drain epoch active -> cap +SURGE_MARGIN(1), same as LUA_ACQUIRE (2026-09-17 graceful drain)
local cap = max_pods
if redis.call('EXISTS', pfx .. 'resource:scope:' .. scope .. ':drain_until') == 1 then
  cap = cap + 1
end
if total >= cap then
  return {'max_reached'}
end
redis.call('ZADD', dep_key, deadline, token)
return {'need_deploy'}
