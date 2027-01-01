# jiuwenswarm-ee-lite 运行时配置(全部可被外部环境变量覆盖)

# ---- 运行产物层(全部可再生成,整体入 .gitignore) ----
# run/ 聚合四类运行产物:repos(服务仓克隆)、data(库/工作区/pod)、
# logs、pids。工程本身(config/lib/tools/*.sh)不在其中;整层删掉后
# 00-repos → 30-start 可完整重建(30-start 缺 pids/venvs.env 时自动补跑 10-sync)。
: "${RUN_DIR:=$ROOT/run}"

# ---- 服务监听地址(单机默认回环;容器内设 0.0.0.0 才能被 docker -p 发布) ----
: "${BIND_HOST:=127.0.0.1}"

# ---- 仓库路径(服务代码所在目录) ----
# 服务全部取 agent-runtime / agent-gateway / jiuwenswarm / agent-memory 四仓:00-repos.sh
# 从 git 仓 clone 到 run/repos/ 下(缺则克隆、在则更新),venv/构建产物
# 均落在各自仓内;dev 模式(.env.custom)可把整仓定向到宿主机检出。
# identity/manager/manager_web 与 runtime 同属 agent-runtime 仓,一并走 clone。
: "${REPO_GATEWAY:=$RUN_DIR/repos/agent-gateway}"
: "${REPO_JIUWENCLAW:=$RUN_DIR/repos/jiuwenswarm}"
: "${REPO_RUNTIME:=$RUN_DIR/repos/agent-runtime}"
: "${REPO_AGENT_MEMORY:=$RUN_DIR/repos/agent-memory}"

# ---- dev 模式(.env.custom 可选;见该文件内的规则说明) ----
# MODE=dev 且设置了对应 *_CODE_PATH 的仓:代码定向到宿主机开发检出,
# 00-repos.sh 跳过克隆/更新、10-sync.sh 跳过 uv sync(依赖由开发者自行
# uv sync 到可拉起状态);未设置/留空的仓仍走 repos/ 克隆+同步。
ENV_CUSTOM_FILE="$ROOT/.env.custom"
[[ -f "$ENV_CUSTOM_FILE" ]] && source "$ENV_CUSTOM_FILE"

case "$(printf '%s' "${MODE:-product}" | tr '[:upper:]' '[:lower:]')" in
  dev)     _DEV_MODE=1 ;;
  product) _DEV_MODE=0 ;;
  *) _DEV_MODE=0
     echo "[config] .env.custom 的 MODE='${MODE:-}' 无法识别(支持 dev/product),按 product 处理" >&2 ;;
esac

REPO_DEV_RUNTIME=0 REPO_DEV_GATEWAY=0 REPO_DEV_JIUWENCLAW=0 REPO_DEV_JAVA_AGENT=0 REPO_DEV_AGENT_CORE=0
REPO_DEV_AGENT_MEMORY=0
if (( _DEV_MODE )); then
  if [[ -n "${RUNTIME_CODE_PATH:-}" ]]; then
    REPO_RUNTIME="$RUNTIME_CODE_PATH";  REPO_DEV_RUNTIME=1
  fi
  if [[ -n "${GATEWAY_CODE_PATH:-}" ]]; then
    REPO_GATEWAY="$GATEWAY_CODE_PATH";  REPO_DEV_GATEWAY=1
  fi
  if [[ -n "${SWARM_CODE_PATH:-}" ]]; then
    REPO_JIUWENCLAW="$SWARM_CODE_PATH"; REPO_DEV_JIUWENCLAW=1
  fi
  if [[ -n "${JAVA_RUNTIME_CODE_PATH:-}" ]]; then
    REPO_DEV_JAVA_AGENT=1
  fi
  if [[ -n "${AGENT_CORE_CODE_PATH:-}" ]]; then
    REPO_DEV_AGENT_CORE=1
  fi
  if [[ -n "${AGENT_MEMORY_CODE_PATH:-}" ]]; then
    REPO_AGENT_MEMORY="$AGENT_MEMORY_CODE_PATH"; REPO_DEV_AGENT_MEMORY=1
  fi
fi
unset _DEV_MODE ENV_CUSTOM_FILE

# dev 检出有效性校验(目录+git 仓;不通过立即报错,避免半路莫名其妙)
_check_dev_checkout() {
  local name="$1" dir="$2" dev="$3"
  (( dev )) || return 0
  if [[ ! -d "$dir/.git" ]]; then
    echo "[config] dev 模式:$name 的 CODE_PATH 不是 git 检出目录: $dir" >&2
    exit 1
  fi
}
_check_dev_checkout runtime     "$REPO_RUNTIME"    "$REPO_DEV_RUNTIME"
_check_dev_checkout gateway     "$REPO_GATEWAY"    "$REPO_DEV_GATEWAY"
_check_dev_checkout jiuwenswarm "$REPO_JIUWENCLAW" "$REPO_DEV_JIUWENCLAW"
_check_dev_checkout agent-memory "$REPO_AGENT_MEMORY" "$REPO_DEV_AGENT_MEMORY"
unset -f _check_dev_checkout

# uv 包源(所有 uv 操作统一走它;默认值兜底,通常由 .env.custom 提供)
: "${UV_PYPI_INDEX:=https://repo.huaweicloud.com/repository/pypi/simple}"

# ---- 端口 ----
: "${PORT_IDENTITY:=8770}"
: "${PORT_MANAGER:=8765}"
: "${PORT_RUNTIME:=8091}"
: "${PORT_GATEWAY_WEB:=19000}"
: "${PORT_GATEWAY_TUI:=19001}"
: "${PORT_USERWEB_STUB:=19002}"
: "${PORT_MANAGER_WEB:=19003}"
: "${PORT_USER_WEB:=19012}"
: "${PORT_USER_BACKEND:=19013}"
# mock LLM(OpenAI 兼容假端点;seed 模型模板 api_base 指向这里,验证 pod→LLM 链)
: "${PORT_MOCK_LLM:=65501}"
: "${PORT_AGENT_MEMORY:=8137}"

# ---- 数据与运行目录 ----
: "${DATA_DIR:=$RUN_DIR/data}"
: "${LOG_DIR:=$RUN_DIR/logs}"
: "${PID_DIR:=$RUN_DIR/pids}"

# ---- 播种账号 ----
: "${ADMIN_PASSWORD:=admin}"
: "${USER1_PASSWORD:=user1}"

# ---- 用户面后端(sqlite 模式) ----
MANAGER_DB_FILE="$DATA_DIR/manager.db"
GATEWAY_DB_FILE="$DATA_DIR/gateway.db"
# 注意:正斜杠。enterprise_backend 的 URL.create 遇反斜杠会百分号编码导致打不开库
USER_BACKEND_SQLITE_PATH="$MANAGER_DB_FILE"

# ---- Agent Server 实现:默认保持 Python;java 使用 agent-runtime-java 构建 JAR ----
# dev 模式:默认取部署树上两级的宿主机检出(.env.custom 的 JAVA_RUNTIME_CODE_PATH 优先);
# product 模式:取 00-repos.sh 克隆到 run/repos/agent-runtime-java 的 feat-workswarm 分支。
: "${AGENT_SERVER_IMPLEMENTATION:=python}"
: "${REPO_JAVA_AGENT:=$RUN_DIR/repos/agent-runtime-java}"
: "${REPO_AGENT_CORE:=$RUN_DIR/repos/agent-core-java}"
case "$(printf '%s' "${MODE:-product}" | tr '[:upper:]' '[:lower:]')" in
  dev)
    : "${JAVA_RUNTIME_CODE_PATH:=$ROOT/../..}"
    : "${AGENT_CORE_CODE_PATH:=$ROOT/../../../agent-core-java}"
    ;;
  *)
    : "${JAVA_RUNTIME_CODE_PATH:=$REPO_JAVA_AGENT}"
    : "${AGENT_CORE_CODE_PATH:=$REPO_AGENT_CORE}"
    ;;
esac
[[ -d "$AGENT_CORE_CODE_PATH" ]] && AGENT_CORE_CODE_PATH="$(cd "$AGENT_CORE_CODE_PATH" && pwd)"
: "${JAVA_HOME:=}"
: "${MAVEN_CMD:=mvn}"
JAVA_AGENT_JAR="$RUN_DIR/java/agent-lite-server.jar"
JAVA_AGENT_LAUNCHER="$ROOT/tools/java_agent_launcher.py"

# ---- agent-memory 2.0 local service ----
: "${AGENT_MEMORY_BRANCH:=develop}"
: "${AGENT_MEMORY_REPO_URL:=https://gitcode.com/openJiuwen/agent-memory.git}"
# agent-memory 的 Markdown 真源及由其派生的 SQLite 文件统一放在 DATA_DIR 下，
# 不使用上游 config.example.yml 中仅供容器模板使用的 /app/agent-memory/data。
AGENT_MEMORY_DATA_DIR="$DATA_DIR/agent-memory"
AGENT_MEMORY_MARKDOWN_ROOT="$AGENT_MEMORY_DATA_DIR/data"
AGENT_MEMORY_API_KEY_FILE="$AGENT_MEMORY_DATA_DIR/api-key"
JIUWEN2_ENDPOINT="http://127.0.0.1:$PORT_AGENT_MEMORY"
: "${JIUWEN2_SCOPE_ORG:=local}"
: "${JIUWEN2_SCOPE_USER:=developer}"
# Host-level provider switch. The business MemoryAPI is unchanged; this selects
# the process-external agent-memory adapter or the in-process lite adapter.
: "${MEMORY_PROVIDER:=jiuwen2}"

# ---- pod 兼容垫片(sqlite 企业组合的 checkpointer/team_store 补丁) ----
: "${POD_SHIM_DIR:=$ROOT/pod_shim}"

# ---- git 分支(仅 product 模式克隆/更新用;dev 模式由本地检出决定) ----
# agent-runtime-java 走 feat-workswarm(Java 企业版多租实现),其余四仓保持 develop
: "${GATEWAY_BRANCH:=develop}"
: "${JIUWENCLAW_BRANCH:=develop}"
: "${RUNTIME_BRANCH:=develop}"
: "${JAVA_AGENT_BRANCH:=feat-workswarm}"
: "${AGENT_CORE_BRANCH:=develop}"
: "${GATEWAY_URL:=https://gitcode.com/openJiuwen/agent-gateway.git}"
: "${JIUWENCLAW_URL:=https://gitcode.com/openJiuwen/jiuwenswarm.git}"
: "${RUNTIME_URL:=https://gitcode.com/openJiuwen/agent-runtime.git}"
: "${JAVA_AGENT_URL:=https://gitcode.com/openJiuwen/agent-runtime-java}"
: "${AGENT_CORE_URL:=https://gitcode.com/openJiuwen/agent-core-java}"

# ---- 用户面前端(在 jiuwenswarm 仓内) ----
USER_WEB_FRONTEND_DIR="$REPO_JIUWENCLAW/jiuwenswarm/channels/web/frontend"
USER_WEB_DIST="$USER_WEB_FRONTEND_DIR/dist"

# ---- 管理面(identity/manager/manager_web)—— 与 runtime 同属 agent-runtime 仓 ----
# 跟随 REPO_RUNTIME(clone 或 dev 检出),不单独设 dev 开关
IDENTITY_CENTER_DIR="$REPO_RUNTIME/applications/manager/identity_center"
MANAGER_SERVER_DIR="$REPO_RUNTIME/applications/manager/manager_server"
MANAGER_WEB_DIST="$REPO_RUNTIME/applications/manager/manager_web/dist"
