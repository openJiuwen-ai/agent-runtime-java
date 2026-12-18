-- Port of agent_runtime/session_manager/lua_scripts.py (LUA_REBIND).
-- Code is verbatim; comments are translated to English.
-- Argv: prefix, from_session_id, to_session_id (empty string = evict), now, default_session_ttl
local pfx     = ARGV[1]
local from    = ARGV[2]
local to      = ARGV[3]
local now     = tonumber(ARGV[4])
local def_ttl = tonumber(ARGV[5])

local fkey = pfx .. 'session:' .. from

-- Read the binding of from
local flat = redis.call('HGETALL', fkey)
if #flat == 0 then
  return {'noop', '', '', '0'}        -- already collected by the sweeper / already moved, idempotent
end
local m = {}
for i = 1, #flat, 2 do m[flat[i]] = flat[i + 1] end

-- Rubble self-defence (same as LUA_EVICT): a half-written hash lacking scope_id/pod_id -> clean up
-- its two places, do not raise (raising would make the create response path fail forever for the
-- same bad key).
if m['scope_id'] == nil or m['pod_id'] == nil then
  redis.call('ZREM', pfx .. 'session_expiry', from)
  redis.call('DEL', fkey)
  return {'rubble', '', '', '0'}
end

local scope, pod = m['scope_id'], m['pod_id']

-- to empty = evict (create failed, release the slot immediately without waiting for the TTL)
-- to == from = nothing to move, idempotent
if to == '' or to == from then
  if to == '' then
    redis.call('SREM', pfx .. 'scope:' .. scope .. ':sessions', from)
    redis.call('SREM', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', from)
    redis.call('ZREM', pfx .. 'session_expiry', from)
    redis.call('DEL', fkey)
    local remaining = redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions')
    return {'evicted', scope, pod, tostring(remaining)}
  end
  return {'noop', scope, pod, '0'}
end

local tkey = pfx .. 'session:' .. to

-- to already has its own binding (the first chat.send routed first): keep to, only clear from.
-- The binding may point to another Pod -- that is affinity already in effect and must not be
-- overwritten.
if redis.call('EXISTS', tkey) == 1 then
  redis.call('SREM', pfx .. 'scope:' .. scope .. ':sessions', from)
  redis.call('SREM', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', from)
  redis.call('ZREM', pfx .. 'session_expiry', from)
  redis.call('DEL', fkey)
  local remaining = redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions')
  return {'overtaken', scope, pod, tostring(remaining)}
end

-- The bound Pod registration is gone (notify_pod_dead cleanup window): the affinity information is
-- invalid, only clear from; the real id gets a fresh placement from the route of a later chat.send.
if redis.call('EXISTS', pfx .. 'pod:' .. scope .. ':' .. pod .. ':info') == 0 then
  redis.call('SREM', pfx .. 'scope:' .. scope .. ':sessions', from)
  redis.call('SREM', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', from)
  redis.call('ZREM', pfx .. 'session_expiry', from)
  redis.call('DEL', fkey)
  return {'evicted', scope, pod, '0'}
end

-- Move: the four-place invariant moves as a whole from -> to, TTL refreshed (including the revival
-- case where from has expired but not been swept yet -- with a slow create (cold start) the
-- affinity should still hold; the scope/pod slot counts are unchanged (one removed, one added)).
local ttl = tonumber(m['session_ttl']) or def_ttl
local expiry = now + ttl
redis.call('SADD', pfx .. 'scope:' .. scope .. ':sessions', to)
redis.call('SREM', pfx .. 'scope:' .. scope .. ':sessions', from)
redis.call('SADD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', to)
redis.call('SREM', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions', from)
redis.call('HSET', tkey, 'scope_id', scope, 'pod_id', pod,
           'expiry', tostring(expiry), 'session_ttl', tostring(ttl))
redis.call('DEL', fkey)
redis.call('ZREM', pfx .. 'session_expiry', from)
redis.call('ZADD', pfx .. 'session_expiry', expiry, to)
-- When reusing a Pod clear idle_notified (same as the ROUTE_PLACE commit step; the idle marker
-- becomes invalid)
redis.call('DEL', pfx .. 'pod:' .. scope .. ':' .. pod .. ':idle_notified')
local remaining = redis.call('SCARD', pfx .. 'pod:' .. scope .. ':' .. pod .. ':sessions')
return {'rebound', scope, pod, tostring(remaining)}
