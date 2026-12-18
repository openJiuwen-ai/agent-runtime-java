-- Port of service/context/periodic/lock.py (_RELEASE_IF_OWNER_LUA), used by the agent_runtime/main.py background jobs.
-- Code is verbatim.
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end
return 0
