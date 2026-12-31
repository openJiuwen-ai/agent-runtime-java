---
id: 007
title: Enterprise cron Redis permission hold and cross-replica coordination
module: manager/gateway-cron
priority: P0
type: concurrency
tags: [cron, redis, permission-hold, team, multi-replica, enterprise]
---

## Description

Approval-paused cron runs must reuse their execution session across replicas,
block scheduled wakes while a hold is active, and release holds when the
Gateway finishes an approval resume.

## Input Conditions

- Redis is configured via `openjiuwen.runtime.cron.redis-url`
- Replica A pauses a manual run awaiting approval; replica B calls `run_now`
  or a scheduled wake fires while the hold exists
- Redis is unreachable while a hold lookup is required

## Expected Behavior

- Replica A writes `gateway:cron_permission_hold:{job_id}` and
  `gateway:cron_permission_hold_by_session:{session_id}` with TTL; replica B
  returns `awaiting_approval=true, reused_pending_session=true` without
  opening a new session
- Scheduled wake still claims the DB row but skips execution while a hold
  exists; Redis failure fails closed for `run_now`
- `POST /api/v1/cron/internal/permission-resumed` clears local and Redis holds
  and marks the awaiting run completed

## Test Location

- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronRedisParityTest.java`

## Coverage

- [x] covered
