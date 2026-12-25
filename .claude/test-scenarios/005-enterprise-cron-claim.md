---
id: 005
title: Enterprise cron multi-replica claim and 5/7-field cron parity
module: manager/gateway-cron, common/runtime-scheduler-common
priority: P0
type: concurrency
tags: [cron, claim, multi-replica, croniter-compatible, enterprise]
---

## Description

Enterprise cron scheduling is migrated to Java over the existing Python
`cron_job` / `cron_policy` tables. Only one replica may run each due wake,
5/7-field cron follows Python croniter semantics, and the HTTP/WS contract
must keep the Python envelope, identity and ownership semantics.

## Input Conditions

- Two or more Gateway cron replicas reload the same active job
- A job wake time is reached, or `run_now` is called
- Request carries incomplete enterprise identity or a foreign tenant's job id
- Cron expression uses 5/7 fields, `?`/`L`/`W`/`#`/`L<dow>`, seconds/year, or invalid 6-field syntax

## Expected Behavior

- Conditional UPDATE with `next_run_at = fire_at AND enabled = true AND
  expired = false` returns one row on exactly one replica
- Losing replica skips session creation and push; winner runs and persists
  `last_session_id`; one-shot claim sets `expired=true, enabled=false`
- Missing identity returns `BAD_REQUEST` with
  `enterprise cron requires group_id, bot_id and user_id`
- Foreign tenant job returns `NOT_FOUND`; preview count is clamped 1..50
- `StandardCronExpression` normalizes 5 fields to 7 fields, follows croniter
  `second_at_beginning=True` semantics (DOW 0=Sunday, DOM/DOW OR, `?`, `L`,
  `W`, `#`, `L<dow>`, seconds/year), and rejects 6 fields or invalid syntax

## Test Location

- `common/runtime-scheduler-common/src/test/java/com/openjiuwen/runtime/scheduler/cron/StandardCronExpressionTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/JdbcCronJobRepositoryTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronSchedulerTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronJobServiceTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronJobServiceParityTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronJobControllerTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/CronJobMethodDispatcherTest.java`
- `service/agent-service-app/src/test/java/com/openjiuwen/service/app/ws/GatewayWebSocketHandlerTest.java`
- `manager/gateway-cron/src/test/java/com/openjiuwen/runtime/cron/GatewayCronAutoConfigurationTest.java`
- `service/agent-service-app/src/test/java/com/openjiuwen/service/app/autoconfigure/AgentServiceCronAutoConfigurationTest.java`
- `service/agent-service-app/src/test/java/com/openjiuwen/service/app/cron/AgentServiceCronExecutionClientTest.java`

## Coverage

- [x] covered
