-- Port of service/context/periodic/coordinator/single_leader.py (_ENROLL_LUA), used by the agent_runtime/main.py background jobs.
-- Code is verbatim.
redis.call('SADD', KEYS[1], ARGV[1])
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
return 1
