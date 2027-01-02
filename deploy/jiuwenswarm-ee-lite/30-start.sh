#!/usr/bin/env bash
# 全栈一次拉全(分平面部署请用 deploy.sh):核心四服务并行拉起+就绪等待,
# 然后 sqlite 视图供应 + 用户面三进程拉起。服务函数在 lib/services.sh。
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

# ---------- 段-1:确保 venvs.env 存在(缺失时自动 10-sync.sh,免用户手工执行) ----------
# 10-sync.sh 在 dev 下跳过三仓 uv sync,只写 5 个 venv python 路径;
# product 下先同步依赖再写盘。段0 的 05-build-java.sh 与段1 的服务拉起都依赖它。
_venvs_env_ready() {
  local v
  [[ -f "$PID_DIR/venvs.env" ]] || return 1
  # shellcheck source=../pids/venvs.env
  source "$PID_DIR/venvs.env" || return 1
  for v in VENV_IDENTITY_PY VENV_MANAGER_PY VENV_RUNTIME_PY VENV_GATEWAY_PY VENV_JIUWENCLAW_PY; do
    [[ -n "${!v:-}" ]] || return 1
  done
  if [[ "${MEMORY_PROVIDER:-jiuwen2}" != "lite" ]]; then
    [[ -n "${VENV_AGENT_MEMORY_PY:-}" ]] || return 1
  fi
}
if ! _venvs_env_ready; then
  if [[ "${SKIP_PREP:-0}" == "1" ]]; then
    fail "SKIP_PREP=1 但缺完整 $PID_DIR/venvs.env——镜像未正确预置(构建期 10-sync 未跑)"; exit 1
  fi
  step "未找到完整的 $PID_DIR/venvs.env,自动执行 10-sync.sh 生成"
  bash "$ROOT/10-sync.sh" || exit 1
fi
# shellcheck source=../pids/venvs.env
source "$PID_DIR/venvs.env" || exit 1

source "$ROOT/lib/services.sh"
init_service_paths

mkdir -p "$DATA_DIR" "$DATA_DIR/agentserver_pods" "$DATA_DIR/gateway_workspace"
mkdir -p "$AGENT_MEMORY_DATA_DIR"

# ---------- 段0:Java 实现下按源码增量构建 core 与 Agent Server JAR ----------
# 05-build-java.sh 内部比对源码指纹:未变化则直接跳过(不回收 Pod、不跑 Maven)。
# product 模式还会按克隆的 agent-core-java 源码指纹增量 mvn install 到本地 m2,
# core 重建时强制重建主 JAR;需先由 00-repos.sh / deploy.sh init 克隆好服务仓。
if [[ "${AGENT_SERVER_IMPLEMENTATION:-python}" == "java" ]]; then
  step "段0:${MODE:-product} 模式检查 Java 构建产物(源码未变则跳过)"
  # 兜底:若未先执行 90-stop.sh 且 Runtime 存活,先停掉(段1 会重新拉起)
  if [[ -f "$PID_DIR/runtime.pid" ]] && kill -0 "$(cat "$PID_DIR/runtime.pid" 2>/dev/null)" 2>/dev/null; then
    kill_pidfile runtime "$PID_DIR/runtime.pid" "agent_runtime.cli"
  fi
  LITE_SKIP_RUNTIME_RESTART=1 bash "$ROOT/05-build-java.sh" || exit 1
fi

# ---------- 版本说明:各仓分支/commit(终端 + run/logs/startup.log) ----------
log_repo_versions

# ---------- 段1:mock LLM + 并行拉起核心四服务 ----------
step "段1:mock LLM + 并行拉起核心四服务"
start_mock_llm && wait_mock_llm || exit 1
start_agent_memory && wait_agent_memory || exit 1
start_identity
start_manager
start_runtime
start_gateway
wait_core_ready || exit 1
info "核心四服务全部就绪"

# ---------- 段2:供应只读视图 + 用户面三进程 ----------
step "段2:供应只读视图,拉起用户面后端与前端"
mkdir -p "$DATA_DIR/user_backend_workspace" "$DATA_DIR/user_web_workspace"
provision_views || exit 1
start_user_backend
start_user_web
start_manager_web
wait_userplane_ready || exit 1
info "用户面后端/前端全部就绪"

cat <<EOF

全栈已启动:
  管理面前端   http://127.0.0.1:$PORT_MANAGER_WEB  (登录 admin/$ADMIN_PASSWORD)
  mock LLM     http://127.0.0.1:$PORT_MOCK_LLM
  agent-memory http://127.0.0.1:$PORT_AGENT_MEMORY
  用户面前端   http://127.0.0.1:$PORT_USER_WEB     (登录 user1/$USER1_PASSWORD)
  用户面后端   http://127.0.0.1:$PORT_USER_BACKEND
  identity     http://127.0.0.1:$PORT_IDENTITY
  manager      http://127.0.0.1:$PORT_MANAGER
  runtime      http://127.0.0.1:$PORT_RUNTIME
  gateway      http://127.0.0.1:$PORT_GATEWAY_WEB
EOF
