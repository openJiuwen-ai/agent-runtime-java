-- Port of service/context/periodic/coordinator/single_leader.py (_ELECT_LUA), used by the agent_runtime/main.py background jobs.
-- Code is verbatim.
local existing = redis.call('GET', KEYS[1])
if existing then
    return existing
end
local pick = redis.call('SRANDMEMBER', KEYS[2])
if not pick then
    return false
end
local ok = redis.call('SET', KEYS[1], pick, 'NX', 'EX', tonumber(ARGV[1]))
if ok then
    return pick
end
return redis.call('GET', KEYS[1])
