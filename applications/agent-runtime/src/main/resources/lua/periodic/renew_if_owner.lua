-- Port of service/context/periodic/lock.py (_RENEW_IF_OWNER_LUA), used by the agent_runtime/main.py background jobs.
-- Code is verbatim.
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
end
return 0
