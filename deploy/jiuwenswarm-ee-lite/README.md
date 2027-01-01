# jiuwenswarm-ee-lite

jiuwenswarm 企业版轻量单机部署(lite):

​ 一台机器(Windows Git Bash / Linux)拉起管理面(identity / manager / manager_web)、运行面(runtime / gateway)、用户面
(user_backend / user_web)与 mock 模型,无 Docker / K8s / Redis 依赖。

​ 提供两种模式:

- **dev**：使用宿主机原仓源码,不克隆/不下载,改代码后增量重建、快速重启。
- **product**：从 git 仓浅克隆 5 个仓到 `run/repos/`,一键初始化到可聊天。

下文按步骤给出两套流程。Python
版部署设计的背景与取舍见 `agent-runtime/.agents/agent-docs/features/F_20261209_1825_jiuwenswarm-ee-lite-deploy.md`(Java
版差异以本文为准)。

---

## 前置条件(环境要求)

**系统与 Shell**

- Windows(Git Bash / MSYS2)或 Linux;全部脚本用 `bash` 执行(Windows 下如
  `bash 90-stop.sh`,不要直接双击 `.sh`)。
- 无需 Docker / K8s / Redis / 外部数据库:网关与业务库默认落 SQLite(在 `run/data/`)。
- 两套 lite(Java 版与本目录外的 Python 版)共用同一组默认端口,**不能同时启动**。

**工具链**

| 工具            | 版本要求                                                   | 用途                                                              | 配置 / 备注                                                                                                                                                     |
|---------------|--------------------------------------------------------|-----------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Git           | 2.x(含 Git Bash)                                        | product 克隆/更新 6 仓、启动日志打印分支与 commit                              | 需能访问 `gitcode.com`;克隆时脚本自动设 `core.longpaths true` 与 `GIT_LFS_SKIP_SMUDGE=1`                                                                                 |
| Python + uv   | Python `>=3.11.4`(各仓上限 `<3.14` 或 `<3.15`,uv 自动拉取)、`uv` | 拉起 8 个 Python 服务、mock LLM 与 Pod launcher(含 agent-memory)        | product 由 `10-sync.sh` 自动建 6 个 venv;dev 需自行在 4 个 Python 仓 `uv sync`;包源由 `UV_PYPI_INDEX` 配置(默认华为云);缺 `run/pids/venvs.env` 时 `30-start.sh` 会自动补跑 `10-sync.sh` |
| JDK           | **21**(如 Temurin 21.0.10)                              | 编译 Java 两仓、运行 `agent-lite-server.jar` Java Pod                  | 设 `JAVA_HOME` 或加入 `PATH`;`.env.custom` 已给本机示例                                                                                                               |
| Maven         | 3.9+                                                   | `mvn install` `agent-core-java` 到 m2、构建 `agent-lite-server.jar` | 用 `MAVEN_CMD` 指定 `mvn` 路径(未加入 PATH 时必填);首次构建需可访问 Maven 仓库或本地 m2 已缓存依赖                                                                                       |
| Node.js + npm | Node 20+ / npm 10+(本机 22 / 10.9.9 已验证)                 | 构建 `manager_web` / `user_web` 前端 dist                           | 仅 `01-build-web.sh` 需要;dist 为最新时自动跳过;dev 已有 dist 可不装                                                                                                        |
| psutil        | Python 包                                               | `tools/kill_tree.py` 进程树清理、Pod 状态采集                             | 随各仓 `uv sync` 安装;若缺失,停服只能清 pidfile 且可能残留 Java 子进程                                                                                                           |

参考版本(本机已验证):Git 2.55 / Python 3.13.14 / uv 0.12.5 / JDK 21.0.10 /
Maven 3.9.9 / Node 22.23.4 + npm 10.9.9。

**端口与资源**

- 默认绑定 `127.0.0.1`,下列端口必须空闲(可用 `BIND_HOST` 改监听地址,
  各端口由 `PORT_*` 覆盖,见 `config/env.sh`):
  `19012` user_web、`19013` user_backend、`19003` manager_web、
  `19000`/`19001` gateway、`8770` identity、`8765` manager、
  `8091` runtime、`65501` mock LLM、`8137` agent-memory;Java Pod 端口动态分配(`AGENT_HTTP_PORT`)。
- 建议磁盘余量 ≥ 10 GB(6 仓源码 + 6 个 venv + 前端 node_modules/dist +
  `run/` 运行产物)、内存 ≥ 8 GB(9 个 Python 服务 + 至少一个 JVM Pod)。
- 网络:product 需访问 `gitcode.com`、PyPI 镜像(`UV_PYPI_INDEX`)、npm 源与
  Maven 仓库;dev 下源码不下载,但首次构建 core / 主 JAR 仍需 Maven 依赖可解析。

**启动前注意**

- 重启前**关闭浏览器中的前端页面**:轮询 `/api/session/route` 会与重启时的
  autoscale / leader deploy 竞争,导致首个 Pod 报 `code 5`、空 `agent.log`。
- `config/env.sh` 中的端口、仓路径、账号、分支均可用外部环境变量覆盖;
  本机配置统一写在 `.env.custom`。
- `30-start.sh`/`deploy.sh up` 会在 `127.0.0.1:8137` 拉起 `agent-memory`，由
  `tools/agent_memory_local.py` 复用 `agent-memory` 企业 trusted entrypoint；服务密钥首次启动
  随机生成并落在 `run/data/agent-memory/api-key`。就绪判断除 `/healthz` 外还会使用服务凭据
  和可信身份头执行写入、召回、跨租户隔离和删除 smoke。
- `MEMORY_PROVIDER` 是宿主级切换：默认 `jiuwen2`（进程外 agent-memory）；
  设为 `lite` 时不拉起 8137，使用 Java 进程内 `LiteMemoryStore`。两种模式复用同一组
  MemoryAPI 业务字段，差异只在 provider 装配和存储位置。

### Memory 本地数据落点

`jiuwen2` 本地调试模式下，上游 `agent-memory` 的
`docker/jiuwenswarm-ee/config.example.yml` 中 `/app/agent-memory/data` 只是容器模板默认值。
Java 部署层在 `30-start.sh`/`deploy.sh up` 启动时通过
`tools/agent_memory_local.py --memory-data-root` 覆盖该值，不修改上游配置。默认数据根目录是：

```text
run/data/agent-memory/data
```

其中会生成：

```text
run/data/agent-memory/data/memory/MEMORY.md
run/data/agent-memory/data/memory/.shadow/shadow.db
run/data/agent-memory/data/memory/.shadow/memory-dreaming.db
```

`MEMORY.md` 是 Markdown 真源，两个 `.db` 文件是本地 SQLite 影子索引和 Dreaming 状态；
服务密钥保存在 `run/data/agent-memory/api-key`，不要打印或提交。路径由 `config/env.sh`
中的 `DATA_DIR`、`AGENT_MEMORY_DATA_DIR` 和 `AGENT_MEMORY_MARKDOWN_ROOT` 决定，默认
`DATA_DIR=$RUN_DIR/data`。清理本地记忆数据前先停止服务，只处理确认过的
`run/data/agent-memory`，不要删除整个 `run/`；旧的 `/app/agent-memory/data` 不应与运行中的
SQLite 文件混用。

---

## 一、dev 模式(本机源码)

### 首次启动

1. **准备宿主机原仓**:在 `java_enterprise/` 下平铺检出以下 6 个仓:

   | 仓库 | 技术栈 | 用途 / 构建方式 |
      |---|---|---|
   | `agent-runtime` | Python | identity / manager / runtime / manager_web;需 `uv sync` |
   | `agent-gateway` | Python | gateway;需 `uv sync` |
   | `jiuwenswarm` | Python | user_backend / user_web / agentserver 垫片;需 `uv sync` |
   | `agent-memory` | Python | EE trusted agent-memory 8137 服务;需 `uv sync` |
   | `agent-runtime-java` | Java(JDK 21 + Maven) | 构建 `agent-lite-server.jar`,Java Pod 运行入口 |
   | `agent-core-java` | Java(JDK 21 + Maven) | Maven 库依赖 `com.openjiuwen:agent-core-java:0.1.19`,`mvn install` 进本地 m2 后打进主 JAR |

    - Python 四仓的依赖由开发者自行 `uv sync` 维护，可参考脚本;
       ```
       cd /d/.../agent-gateway
       uv sync --extra enterprise --extra a2a

       cd ../agent-runtime/applications/agent_runtime
       uv sync

       cd ../../../jiuwenswarm
       uv sync

       cd ../agent-memory
       uv sync
       ```
    - Java 两仓由 `05-build-java.sh` 调用 Maven 构建(工具链见 `.env.custom` 的 `JAVA_HOME` / `MAVEN_CMD`)，后续流程会自动创建。

2. **修改 `.env.custom`**:确认以下配置项(默认已开启):

   ```bash
   MODE=dev
   AGENT_SERVER_IMPLEMENTATION=java
   SWARM_CODE_PATH="D:\...\java_enterprise\jiuwenswarm"
   GATEWAY_CODE_PATH="D:\...\java_enterprise\agent-gateway"
   RUNTIME_CODE_PATH="D:\...\java_enterprise\agent-runtime"
   AGENT_MEMORY_CODE_PATH="D:\...\java_enterprise\agent-memory"
   JAVA_RUNTIME_CODE_PATH="D:\...\java_enterprise\agent-runtime-java"  # 可省略
   # AGENT_CORE_CODE_PATH 可省略,默认推导为 $ROOT/../../../agent-core-java
   JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-21.0.10.7-hotspot"
   MAVEN_CMD="...\maven3\bin\mvn"
   BUILD_AGENT_CORE=0                    # 0=按指纹自动判断,1=强制重装 core
   ```

   Python 四仓必须显式指定路径;Java 两仓已有默认推导,写清楚更直观。

   `agent-core-java` 与 `agent-runtime-java` 一样按源码指纹自动判断(dev / product
   均生效):改了 core 源码后直接重启即自动 `mvn install` 到本地 m2,并强制重打
   `agent-lite-server.jar`;源码未变则跳过。指纹基线在 `run/java/.core-source-fingerprint`。

   `BUILD_AGENT_CORE` 仅用于强制重装(一般无需修改):

   | 取值 | 行为 |
      |---|---|
   | `0`(默认) | 按 core 源码指纹增量构建,未变则跳过;改了 core 源码会自动识别并重建 |
   | `1` | 忽略指纹基线,强制 `mvn install agent-core-java` 并重打 `agent-lite-server.jar`(仅调试时用) |

3. **关闭浏览器里打开的前端页面**(轮询 `/api/session/route` 会与重启时的
   autoscale/leader deploy 竞争,导致首个 Pod `code 5`)。

4. **按顺序执行**:

   ```bash
   cd agent-runtime-java/deploy/jiuwenswarm-ee-lite
   bash 90-stop.sh                       # 清场(含 Pod 进程树清理)
   bash 30-start.sh                      # 缺 venvs.env 时自动 10-sync → 段0 按指纹增量构建 JAR → 拉起 8 服务
   bash 60-seed.sh                       # 仅首次:播种实例链(管理面绑定运行面) 说明:一些管理面配置自动加载进去
   bash 61-chat.sh                       # 全链聊天验证,收到 chat.final 即打通
   ```

   `run/pids/venvs.env` 记录 6 个 venv 的 Python 路径,无需单独执行 `bash 10-sync.sh`:
   `30-start.sh` 启动时若该文件缺失或字段不全,会自动调用 `10-sync.sh` 生成(dev 下
   跳过三仓 `uv sync`,只写路径)。

5. **打开页面**:

    - 用户面 `http://127.0.0.1:19012`(user1/user1),
    - 管理面 `http://127.0.0.1:19003`(admin/admin)。

### 改代码后重启

1. **修改源码**:

    - Python 四仓、Java 源码直接改;
    - 若改了 `agent-core-java` 源码，无需改配置，重启时自动按指纹识别并重建。

2. **关闭前端页面**。

3. **执行重启**:

   ```bash
   bash 90-stop.sh && bash 30-start.sh
   bash 61-chat.sh                       # 不必重跑 60-seed.sh(实例链持久化在 run/data)
   ```

   `30-start.sh` 段0 自动调用 `05-build-java.sh` 按源码指纹判断:未变直接跳过
   (约 1s,不回收 Pod、不跑 Maven);变了才重建并重启 Runtime 清路由表。

    - 指纹基线:`run/java/.source-fingerprint`(根 `pom.xml` + `service/`),
    - core 基线:`run/java/.core-source-fingerprint`。需要强制重打 JAR
      时删除对应指纹文件,或单独运行 `bash 05-build-java.sh`。

4. **可选：完整回归**:`bash 62-e2e.sh`(9 项断言)。

> Java 构建链:
>
> `agent-core-java` 经 `mvn install` 装到本地 m2 后，由`agent-runtime-java` 构建 `agent-lite-server.jar`
> 时打进 `BOOT-INF/lib/`;
>
> Pod 只运行 `java -jar run/java/agent-lite-server.jar`。core 源码重建会强制重建主 JAR,避免主 JAR 仍用旧依赖。

---

## 二、product 模式(克隆gitcode仓)

### 首次启动

1. **修改 `.env.custom`**:

   ```bash
   MODE=product
   AGENT_SERVER_IMPLEMENTATION=java      # 默认 python;Java 实现须显式开启
   # 注释或清空所有 *_CODE_PATH(含 JAVA_RUNTIME_CODE_PATH / AGENT_CORE_CODE_PATH)
   # 保留 JAVA_HOME / MAVEN_CMD(本机工具链)
   BUILD_AGENT_CORE=0                    # product 下不生效,由源码指纹自动决定
   ```

   注意：若从 dev 切过来,务必清空全部 `*_CODE_PATH`,否则会覆盖 `run/repos/` 的克隆源。

2. **关闭前端页面**。

3. **一键初始化**:

   ```bash
   cd agent-runtime-java/deploy/jiuwenswarm-ee-lite
   ./deploy.sh init
   ```

   内部顺序:

   `90-stop.sh` 清场 → `00-repos.sh` 克隆 5 仓 → `10-sync.sh` 同步venv → `01-build-web.sh` 构建前端 → `30-start.sh`(段0
   按指纹构建 core 与主JAR,再拉起 8 服务) → `60-seed.sh` 播种 → `61-chat.sh` 聊天验证(4 次重试)。

4. **打开页面**:

    - 用户面 `http://127.0.0.1:19012`(user1/user1),
    - 管理面 `http://127.0.0.1:19003`(admin/admin)。

### 更新代码后

1. **关闭前端页面**。
2. **重新执行 `./deploy.sh init`**:所有仓 `fetch --depth 1` + `reset --hard`
   到下表分支最新 → 按指纹增量构建 core / 主 JAR → 拉起全栈 → 重建实例链并验证。
   注意重建实例链会生成新的 `jid / org / bot`,旧的浏览器会话 URL 与聊天历史失效。
3. 若只想更新服务、保留现有实例链,执行:

   ```bash
   bash 00-repos.sh && bash 10-sync.sh
   bash 90-stop.sh && bash 30-start.sh
   bash 61-chat.sh
   ```

---

## 三、代码仓与版本

product 模式由 `00-repos.sh` 按以下分支浅克隆/更新(`--depth 1`),已存在则
`fetch --depth 1` + `reset --hard`;分支与 URL 均可用环境变量覆盖:

| 仓库                 | product 分支       | 分支变量                | 克隆目录 / 用途                                                                                                          |
|--------------------|------------------|---------------------|--------------------------------------------------------------------------------------------------------------------|
| agent-runtime      | `develop`        | `RUNTIME_BRANCH`    | `run/repos/agent-runtime`:identity / manager / manager_web / runtime                                               |
| agent-gateway      | `develop`        | `GATEWAY_BRANCH`    | `run/repos/agent-gateway`:gateway                                                                                  |
| jiuwenswarm        | `develop`        | `JIUWENCLAW_BRANCH` | `run/repos/jiuwenswarm`:user_backend / user_web / agentserver 垫片                                                   |
| agent-runtime-java | `feat-workswarm` | `JAVA_AGENT_BRANCH` | `run/repos/agent-runtime-java`:仅 `AGENT_SERVER_IMPLEMENTATION=java` 时克隆,构建 `agent-lite-server.jar` 的源码             |
| agent-core-java    | `develop`        | `AGENT_CORE_BRANCH` | `run/repos/agent-core-java`:仅 `AGENT_SERVER_IMPLEMENTATION=java` 时克隆,`com.openjiuwen:agent-core-java`(`0.1.19`)的源码 |

URL 覆盖变量:`RUNTIME_URL` / `GATEWAY_URL` / `JIUWENCLAW_URL` /
`JAVA_AGENT_URL` / `AGENT_CORE_URL`。Python 实现只克隆前 3 仓。

dev 模式不使用上述分支,5 仓均指向宿主机原仓,由各检出决定实际分支。每次执行
`00-repos.sh` 或 `30-start.sh`,启动日志会打印各仓**实际分支与 commit**并追加到
`run/logs/startup.log`(同时列出 product 预期分支),便于核对版本。

---

## 四、服务拓扑与端口

```
浏览器 → manager_web :19003 (管理面前端)
       → user_web :19012 (enterprise app_web;数据面隧道)
         → user_backend :19013 (enterprise_backend:鉴权+视图准入+代理)
           → gateway :19000 (企业 Web 网关;runtime 客户端)
             → runtime :8091 (会话编排;按需 spawn Java Pod 子进程)
identity :8770 (JWT)   manager :8765 (管理面 API)   mock LLM :65501
```

| 服务                       | 实现 / 运行环境                                                                                                                 | 端口                    |
|--------------------------|---------------------------------------------------------------------------------------------------------------------------|-----------------------|
| identity                 | Python · `agent-runtime/applications/manager/identity_center/.venv`                                                       | 8770                  |
| manager                  | Python · `agent-runtime/applications/manager/manager_server/.venv`                                                        | 8765                  |
| runtime                  | Python · `agent-runtime/applications/agent_runtime/.venv`                                                                 | 8091                  |
| gateway                  | Python · `agent-gateway/.venv`                                                                                            | 19000 / 19001         |
| user_backend / user_web  | Python · `jiuwenswarm/.venv`                                                                                              | 19013 / 19012         |
| manager_web              | Python · `agent-runtime/applications/manager/manager_server/.venv` + `manager_web/dist`                                   | 19003                 |
| mock LLM                 | Python · `tools/mock_llm.py`(`VENV_JIUWENCLAW_PY`)                                                                        | 65501                 |
| agentserver ×N(Java Pod) | **Java(JDK 21)** · `run/java/agent-lite-server.jar`,由 `tools/java_agent_launcher.py` 拉起(`VENV_JIUWENCLAW_PY` 仅作 launcher) | 动态(`AGENT_HTTP_PORT`) |

上表 venv 路径以 product 模式(`run/repos/*`)为例;dev 模式下四个 Python 仓的 venv
在对应宿主机检出的相同相对路径下,实际生效路径以 `run/pids/venvs.env` 为准。

Java Pod 的 JAR 由 `05-build-java.sh` 构建,源码来自 `agent-runtime-java`,依赖
`com.openjiuwen:agent-core-java:0.1.19` 打进 `BOOT-INF/lib/`。

每服务独立 venv避免跨仓依赖冲突,跨服务的 Python import 不再可见,相关能力走 HTTP 契约。

---

## 五、目录和日志

```
deploy.sh        # 使用入口
config/env.sh    # 端口/仓路径/账号/分支(全部 env 可覆盖)
config/mock_llm_replies.json  # mock 模型触发串→回复映射
.env.custom      # 本地模式配置(dev/product、CODE_PATH、工具链)
lib/process.sh   # 脚本基建:日志/并行任务/进程管理/健康等待
lib/services.sh  # 服务编排:启动函数/就绪等待/视图供应/状态渲染
pod_shim/        # agentserver 兼容垫片(sitecustomize)
tools/           # 辅助脚本:seed_instance / mock_llm / chat_ws / e2e_check / e2e_cases /
                 # java_agent_launcher / kill_tree / status_data / probe_stream / ws_probe
00~90-*.sh       # 分步实现:00-repos / 01-build-web / 05-build-java / 10-sync /
                 # 30-start / 40-status / 60-seed / 61-chat / 62-e2e / 90-stop
logs/            # 部署服务日志
run/             # 运行产物层(整体 .gitignore):repos(服务仓克隆) / data(库/工作区/pod) /
                 # logs / pids(含 venvs.env、seed.env) / java(agent-lite-server.jar 与指纹基线)
docker/          # Dockerfile.base / tool / snap(Python 实现镜像,未含 JDK/Maven,Java 实现暂不适用)
```

### 脚本一览

| 脚本                                        | 作用                                                                               |
|-------------------------------------------|----------------------------------------------------------------------------------|
| `./deploy.sh init`                        | product 一键初始化:清场→克隆→同步→前端→全栈→播种→聊天验证                                             |
| `./deploy.sh up` / `down`                 | 运行面拉起 / 停止(mock LLM + runtime + gateway)                                         |
| `./deploy.sh manager up` / `down`         | 管理面+用户面拉起 / 停止                                                                   |
| `./deploy.sh bind`                        | 播种实例链(模型模板/Agent/运行时模板/授权/cluster_identity)                                      |
| `./deploy.sh verify`                      | 端到端校验(9 项断言,全部 `[PASS]` 即链路可用)                                                   |
| `./deploy.sh status`                      | 8 服务状态 + Java Pod 状态(`--watch` 每秒刷新)                                             |
| `00-repos.sh`                             | 并行克隆/更新服务仓(dev 检出跳过),并打印版本日志                                                     |
| `10-sync.sh`                              | 同步各仓 venv 与依赖并生成 `run/pids/venvs.env`;dev 检出跳过 `uv sync`;`30-start.sh` 缺该文件时自动调用 |
| `01-build-web.sh`                         | 构建用户面 / 管理面前端 dist                                                               |
| `05-build-java.sh`                        | 按源码指纹增量构建 `agent-core-java`(装本地 m2)与 `agent-lite-server.jar`(dev 与 product 均生效)  |
| `30-start.sh` / `90-stop.sh`              | 全栈一键启动 / 关闭(含 Java Pod 进程树清理)                                                    |
| `40-status.sh`                            | 7 个 HTTP 服务端口探活一览                                                                |
| `60-seed.sh` / `61-chat.sh` / `62-e2e.sh` | 播种 / 全链聊天(3 次有界重试) / 9 项综合回归(含 Java Pod 拉起)                                      |
| `tools/java_agent_launcher.py`            | Java Pod 启动器:读取 `JAVA_LITE_AGENT_JAR` 执行 `java -jar`                             |
| `tools/kill_tree.py`                      | Windows 进程树清理(子先父后),供 `90-stop.sh` / `05-build-java.sh` 回收 Pod                   |

mock 模型的「触发串→固定回复」映射表在 `config/mock_llm_replies.json`
(子串 / `re:` 正则,每次请求热读),为用例定制回复只改这个文件。

---

### 日志查看

dev部署：

- 部署服务日志：agent-runtime-java\deploy\jiuwenswarm-ee-lite\run\logs/
-
agentserver-java日志：agent-runtime-java\deploy\jiuwenswarm-ee-lite\run\data\agentserver_pods\pods\agentserver-xxxx\agent.log
