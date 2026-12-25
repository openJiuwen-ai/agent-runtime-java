---
id: 006
title: Heartbeat job control plane limits, policies and scheduler state machine
module: service/agent-service-heartbeat
priority: P0
type: concurrency
tags: [heartbeat, scheduler, limits, session-policy]
---

## Description

AgentServer-owned `heartbeat.job.*` is translated to Java with the same
snake_case payloads, validation messages, resource limits, concurrency
policies, session-deleted policies and run_now/cancel semantics as Python
`HeartbeatController` / `HeartbeatSchedulerService`.

## Input Conditions

- Create/update jobs with forbidden or unknown fields, invalid schedules or limits reached
- Session busy when a heartbeat is due (skip/queue/replace)
- `max_runs` or `once` schedule completed, then `run_now`
- Session deleted while jobs are scheduled/running
- JSON file store reload and method dispatcher envelope

## Expected Behavior

- Forbidden fields (`mode/model/...`) and unknown fields return `BAD_REQUEST`
- Interval < 60s, past/non-finite once run_at, strict boolean failures use Python messages
- Active limits: per-session 5, global 100; ownership mismatch returns `FORBIDDEN`
- Scheduler advances next_run_at without backfill; completed jobs become disabled/terminal
- `cancel(pause_schedule=true)` disables job and cancels active run
- Method handler returns `{ok:true,payload}` or `{ok:false,error,code}` matching Gateway web handlers

## Test Location

- `service/agent-service-heartbeat/src/test/java/com/openjiuwen/service/heartbeat/HeartbeatJobServiceTest.java`
- `service/agent-service-heartbeat/src/test/java/com/openjiuwen/service/heartbeat/HeartbeatSchedulerTest.java`
- `service/agent-service-heartbeat/src/test/java/com/openjiuwen/service/heartbeat/HeartbeatAutoConfigurationTest.java`

## Coverage

- [x] covered
