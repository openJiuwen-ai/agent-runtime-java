---
id: 008
title: Personal-edition cron on the Java AgentServer (file store, E2A execution, server push)
module: manager/gateway-cron, service/agent-service-e2a, service/agent-service-server
priority: P0
type: boundary
tags: [cron, personal, file-store, server-push, e2a, cron-tools]
---

## Description

The personal edition runs scheduled tasks in the Java AgentServer: the job
store is the gateway's `cron_jobs.json` (same file, lock and field layout as
Python `FileCronJobStore`), runs go through the E2A dispatcher
(`session.create` + streamed `chat.send`), results/failure history are written
back, and results and stream frames are delivered to the gateway as server
pushes. The agent's cron tools go through the in-process cron dispatcher.

## Input Conditions

- No DataSource; `openjiuwen.runtime.cron.enterprise=false` and
  `file-store-enabled=true` in `agent-service-server`
- Blank tenant triple and a `model_selection` in `cron.job.*` requests
- `cron_jobs.json` written by Python (unknown fields, legacy list targets,
  missing `next_run_at`, 5-field cron) or corrupted
- Chat ends with `chat.final`, `chat.ask_user_question`, error frame or hangs
  past the timeout
- `project.cron.resolve_binding` with default id, real/hidden project, relative
  or unmatched `project_dir`; `cron.sessions.delete` on idle and processing
  sessions; `history.append_record` repeated calls
- Agent cron tools invoked in a turn with routing metadata

## Expected Behavior

- File store writes Python-compatible JSON under `cron_jobs.json.lock`
  (parent directories created), preserves unknown fields, rejects mutations on
  an unreadable file, backfills `next_run_at`, and claims a periodic/one-shot
  run exactly once
- Personal identity may be blank; `model_selection` with `type=model` is
  stored; no backend active-job quota is enforced; `mcp` stored in both
  editions; enterprise `cron.job.meta` includes `max_jobs_per_user`, personal
  omits it
- `personal_app_ids` list filter includes personal IM app jobs by `bot_id` or
  `app_id` for the matching user
- Delete disables first, cancels runs, calls `cron.sessions.delete` unless
  `delete_sessions=false`, and leaves the job disabled if session deletion is
  refused (`SESSION_BUSY`); failure runs append one `chat.error`/`chat.final`
  history record with `cron_failure_record` extra and backfill empty title
- `project.cron.resolve_binding` mirrors Python rules and codes
  (`default_code`/`code`, real project's work mode, `NOT_FOUND` for unknown,
  hidden or malformed ids, `BAD_REQUEST` for relative `project_dir`)
- Active execution session is shared via `gateway:cron_active_session:{job_id}`
  when Redis is on (enterprise), kept while awaiting approval and cleared on
  finish/resume/cancel; other replicas see it through `activeSessionId`
- Agent cron tools (`cron` + 8 `cron_*`) are created per turn with full prompt
  metadata schema, pass context identity to every backend call, and delegate to
  `CronJobMethodDispatcher`; `wake` fails explicitly

## Test Location

- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/JsonFileCronJobRepositoryTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronPersonalEditionTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronRedisParityTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronJobServiceParityTest.java`
- `service/agent-service-e2a/src/test/java/com/openjiuwen/service/e2a/ingress/E2AServerPushTest.java`
- `service/agent-service-server/src/test/java/com/openjiuwen/service/server/cron/AgentServerCronExecutionClientTest.java`
- `service/agent-service-server/src/test/java/com/openjiuwen/service/server/cron/AgentServerCronToolBackendTest.java`
- `service/agent-service-server/src/test/java/com/openjiuwen/service/server/agent/AgentServerHandlerTest.java`
- `service/agent-service-adapters/agent-service-adapters-agentcore/src/test/java/com/openjiuwen/service/adapters/agentcore/harness/cron/HarnessCronToolsTest.java`

## Coverage

- [x] covered
