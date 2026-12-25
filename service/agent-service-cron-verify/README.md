# agent-service-cron-verify

最小可运行的 Spring Boot 验证应用，用于验证 Java 企业版定时任务模块：

- `cron.job.*` HTTP 接口：`/api/v1/cron/jobs*`、`/api/v1/cron/runs/live`、`/api/v1/cron-policy`
- `heartbeat.job.*` 方法分发器：`HeartbeatJobMethodHandler`
- E2A 协议入口位于 `service/agent-service-e2a`，可嵌入该验证应用或 AgentServer 复用

## 本地启动（H2 内存库）

```bash
cd java/agent-runtime-java
mvn -pl service/agent-service-cron-verify -am package -DskipTests
java -jar service/agent-service-cron-verify/target/agent-service-cron-verify-0.1.6.jar
```

默认端口 `18080`，启动时自动初始化与 Python `cron_job` / `cron_policy` 列一致的 H2 内存表。`cron_expr` 与 Python 一致支持标准 5 字段和 7 字段（`秒 分 时 日 月 周 年`，croniter `second_at_beginning=True` 语义），5 字段落库前自动归一为 7 字段。

```bash
curl -s http://127.0.0.1:18080/api/v1/cron/jobs/meta

curl -s -X POST http://127.0.0.1:18080/api/v1/cron/jobs \
  -H 'X-Group-Id: g1' -H 'X-Bot-Id: b1' -H 'X-User-Id: u1' \
  -H 'Content-Type: application/json' \
  -d '{"name":"daily","cron_expr":"0 0 9 * * ? *","timezone":"Asia/Shanghai","description":"verify job","targets":"web"}'

curl -s http://127.0.0.1:18080/api/v1/cron/jobs \
  -H 'X-Group-Id: g1' -H 'X-Bot-Id: b1' -H 'X-User-Id: u1'
```

## 连接本地 Python Gateway SQLite 做页面联调

Python lite 部署的企业 Gateway 使用纯 SQLite，默认库存放于 `C:/jwdata/gateway.db`（`cron_job` / `cron_policy` 表已存在）。验证应用提供 `sqlite` profile：

```bash
CRON_SQLITE_PATH="C:/jwdata/gateway.db" \
  java -jar service/agent-service-cron-verify/target/agent-service-cron-verify-0.1.6.jar \
  --spring.profiles.active=sqlite
```

Java 侧按 Python SQLAlchemy 的 UTC 文本时间格式（`yyyy-MM-dd HH:mm:ss.SSSSSS`）读写时间列，并兼容 Python 双重编码的 `data` JSON 字段，条件抢占语句可直接命中 Python 写入的行。

页面侧联调时，在 lite `.env.custom` 中设置 `CRON_JAVA_URL="http://127.0.0.1:18080"`。本地 Gateway 的 HTTP 路由会在 `AGENT_GATEWAY_CRON_JAVA_URL` 非空时把 `cron.job.*` 请求（含 `run_now`）转发到 Java 服务，并保留 `X-Group-Id` / `X-Bot-Id` / `X-User-Id` 与 HTTP envelope。`sqlite` profile 默认 `openjiuwen.runtime.cron.claim-enabled=true`，Java 通过 `AgentServerHttpCronExecutionClient` 按 Python 的 `session.route → session.create → rebind → chat.send(SSE)` 流程调用 AgentServer：支持 route 重试、20s touch 保活、SSE 超时后 `chat.interrupt` 取消、任务删除时取消活动 run、team 轮次状态机（leader final/workflow/tasks/members/tool calls/team.completed/提前结束与超时部分结果）、workflow 结果提取、审批/中断事件处理与审批恢复通知、`proactive.tick` 专属执行（成功不泛化推送，手动 skipped/failed 才推送）、`credential_ref` 模型凭据桥接；同时订阅 Pod `/api/v1/events/stream`（`X-Jiuwen-Push-Consumer: gateway`）把 `chat.file` / `chat.media` 抄入 cron live，live 帧带 `live_seq`。`GatewayCronPushDispatcher` 将 `chat.final` 推送到本地 Gateway live/消息桥接接口，覆盖 Web live、非 Web 渠道（含 Python `_push_to_targets` 的 feishu/feishu_enterprise/dingtalk/wecom/wechat/whatsapp/xiaoyi 元数据与 `group_digital_avatar`）以及企业模型解析、项目执行闸门校验。相关配置通过 `openjiuwen.cron.verify.runtime-url` / `gateway-url` 指定。

### 可选 Redis（跨副本 live 与审批 hold）

配置 `openjiuwen.runtime.cron.redis-url=redis://127.0.0.1:6379/0`（可配合 `redis-key-prefix` 对齐 Python `RedisConfig.key_prefix`）后：

- `CronLiveHub` 使用与 Python 相同的 `gateway:cron_live:{scope}` Pub/Sub 与 `gateway:cron_live_replay:{scope}` List，wire 格式 `{"o": origin, "f": frame}`，跨 Java 副本互相 fanout 与回放
- `CronScheduler` 将审批 hold 写入 `gateway:cron_permission_hold:{job_id}` / `gateway:cron_permission_hold_by_session:{session_id}`（带 TTL）；多副本 `run_now` 复用挂起会话、到点 wake 检测到 hold 时跳过执行，Redis 不可用时 fail-closed
- 审批恢复：Python Gateway `MessageHandler._release_cron_permission_hold` 会回调 Java `POST /api/v1/cron/internal/permission-resumed`（body `{"session_id": "..."}`），清理本地与 Redis hold

本地可用 `docker run -d --name jw-cron-redis-test -p 6379:6379 redis:7-alpine` 验证。


## 连接 Pod / 企业库（PostgreSQL）

企业 Pod 中已有 `cron_job` / `cron_policy` 表时不执行 DDL，通过环境变量覆盖数据源并关闭 H2 初始化脚本：

```bash
SPRING_DATASOURCE_URL='jdbc:postgresql://<gateway-db-host>:5432/gateway' \
SPRING_DATASOURCE_USERNAME='<user>' \
SPRING_DATASOURCE_PASSWORD='<password>' \
SPRING_DATASOURCE_DRIVER_CLASS_NAME='org.postgresql.Driver' \
SPRING_SQL_INIT_MODE='never' \
OPENJIUWEN_SERVICE_HEARTBEAT_STORE_PATH='/data/heartbeat_jobs.json' \
java -jar app.jar
```

如需在空 PostgreSQL 库初始化表结构，可手工执行 `src/main/resources/schema-postgresql.sql`（字段与 Python 一致，不新增表/列/索引）。

## Docker 镜像

```bash
docker build -t jiuwenswarm-java-cron:verify .
docker run --rm -p 18080:18080 jiuwenswarm-java-cron:verify
```

Pod sidecar 示例：

```yaml
- name: java-cron
  image: jiuwenswarm-java-cron:verify
  ports:
    - name: cron-http
      containerPort: 18080
  env:
    - name: SPRING_DATASOURCE_URL
      value: jdbc:postgresql://gateway-db-host:5432/gateway
    - name: SPRING_DATASOURCE_USERNAME
      valueFrom:
        secretKeyRef: {name: jiuwenswarm-secret, key: GATEWAY_DB_USER}
    - name: SPRING_DATASOURCE_PASSWORD
      valueFrom:
        secretKeyRef: {name: jiuwenswarm-secret, key: GATEWAY_DB_PASSWORD}
    - name: SPRING_SQL_INIT_MODE
      value: "never"
    - name: OPENJIUWEN_SERVICE_HEARTBEAT_STORE_PATH
      value: /data/heartbeat_jobs.json
  volumeMounts:
    - name: heartbeat-data
      mountPath: /data
  readinessProbe:
    httpGet: {path: /health, port: 18080}
```
