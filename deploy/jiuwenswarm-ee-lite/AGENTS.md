# AGENTS.md — deploy/jiuwenswarm-ee-lite

jiuwenswarm 企业版 lite 单机部署的 shell 工程目录。AI 在本目录内做任何改动前,
先读本文件;改动 `lib/services.sh`、`tools/seed_instance.py`、`tools/e2e_check.py`
前,必须先读 [S_01 视图契约](../../.agents/agent-docs/specs/deploy/S_01_lite-user-plane-view-contract.md)。

## 与上游的强耦合(变更必同步)

本目录是 jiuwenswarm/agent-runtime/agent-gateway 三个上游仓的**部署适配层**,
以下上游代码是本目录的强契约——改了它们,必须同步本目录的对应实现,并跑
`./deploy.sh verify`(其 ⓪ 项断言会自动比对列集合):

| 上游文件(在 run/repos/<仓> 内) | 变化类型 | 本目录必须同步的文件 |
|---|---|---|
| `jiuwenswarm/channels/web/enterprise_web_server/enterprise_catalog.py` | Catalog Table 增删列 / 视图增删 | `lib/services.sh` 的 `provision_views` |
| `jiuwenswarm/channels/web/enterprise_web_server/enterprise_backend.py` | 模块路径迁移 / from_env 字段 / ready() 依赖 | `lib/services.sh` spawn 命令、`tools/e2e_check.py` import 与断言 |
| gateway 库 `cluster_identity` / `user_preference` 表 | 表结构 / 解析链默认值 | `tools/seed_instance.py` 的直写段 |
| 用户面 WS 准入的 cookie 名 / WS query 参数 | 协议字段 | `tools/chat_ws.py`、`tools/e2e_check.py`、`61-chat.sh` |

契约全文与视图清单:见 S_01(链接同上)。

## 本目录约定

- 命名:播种实体前缀 = `cluster-`(实例)、`agent-`(Agent 资源/定义)、
  `org-`(组织)、`model-/service-/container-`(模板);不带 shell- 等历史前缀
- uv 包源:统一 `.env.custom` 的 `UV_PYPI_INDEX`(默认华为云镜像),
  所有 uv venv/sync/pip 操作经 10-sync.sh 从它派生,禁止在别处硬编码源地址
- 服务监听地址:一律 `$BIND_HOST`(默认 127.0.0.1,容器内由镜像 ENV 设 0.0.0.0),
  禁止在 spawn 命令里写死 127.0.0.1
- 停机:必须经 `kill_pidfile`(psutil 按签名树杀),禁止裸 `kill <pid>`
- 上游 tip 演化适配(依赖顶升/视图补列/新 env 校验)统一收口在
  `10-sync.sh` 的 post-sync 段与 `lib/services.sh`,改别处前先看这两处
