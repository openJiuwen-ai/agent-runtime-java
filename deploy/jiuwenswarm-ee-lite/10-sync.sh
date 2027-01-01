#!/usr/bin/env bash
# 同步各服务 venv(每服务独立锁;SYNC_SERIAL=1 串行,默认并行)
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

UV="${UV:-uv}"

# 串行/并行开关:SYNC_SERIAL=1 时逐仓 sync——容器内并发 git fetch 会触发
# 内嵌 DNS 丢包(Docker 127.0.0.11 转发不稳),串行规避;Windows 宿主机
# 默认并行。Dockerfile 容器侧已设 SYNC_SERIAL=1,可用外部环境变量覆盖。
: "${SYNC_SERIAL:=0}"

# uv 操作源统一来自 UV_PYPI_INDEX(config/env.sh 提供,.env.custom 可改,
# 默认华为云镜像)。uv.lock 带哈希校验,不影响依赖版本与完整性。
export UV_DEFAULT_INDEX="$UV_PYPI_INDEX"
export UV_INDEX_URL="$UV_PYPI_INDEX"
: "${UV_INDEX_STRATEGY:=unsafe-best-match}"
export UV_INDEX_STRATEGY

# 六个独立 venv:
#   1. identity   ← agent-runtime 仓 clone(applications/manager/identity_center)
#   2. manager    ← agent-runtime 仓 clone(applications/manager/manager_server,含 manager_web 模块)
#   3. runtime    ← repos/agent-runtime clone(git 仓,不走 monorepo 工作区)
#   4. gateway    ← agent-gateway 仓(gateway 服务)
#   5. workswarm  ← jiuwenswarm 仓(agentserver + user_web 前端服务 + user_backend)
#   6. agent-memory ← agent-memory 仓(可信 agent-memory HTTP 服务)
VENV_IDENTITY_DIR="$IDENTITY_CENTER_DIR"
VENV_MANAGER_DIR="$MANAGER_SERVER_DIR"
VENV_RUNTIME_DIR="$REPO_RUNTIME/applications/agent_runtime"

if (( SYNC_SERIAL )); then
  step "串行 uv sync(SYNC_SERIAL=1,规避容器并发 git fetch 的 DNS 丢包)"
else
  step "并行 uv sync(每服务独立 venv,各用各的锁;dev 检出跳过)"
fi

# dev 模式(.env.custom)下的仓跳过 uv sync——依赖由开发者在自己的检出里
# uv sync 到可拉起状态(identity/manager 是 monorepo 侧,不受 dev 开关影响)。
# sync 失败自动重试一次(网络/解析偶发瞬断;持续失败由 par_wait 汇报)。
sync_repo() {
  local name="$1" dir="$2" dev="$3" extra="${4:-}"
  local log="$LOG_DIR/sync-$name.log"
  if (( dev )); then
    info "[$name] dev 模式:使用开发检出 venv(跳过 uv sync)"
    if [[ ! -f "$(venv_python "$dir/.venv")" ]]; then
      warn "[$name] dev 检出还没有 .venv(python 不存在)——请先手动 uv sync,否则拉起会失败"
    fi
    return 0
  fi
  local extra_args=""
  [[ -n "$extra" ]] && extra_args=" $extra"
  local runner="par_run"
  (( SYNC_SERIAL )) && runner="run_sync"
  "$runner" "sync:$name" "$log" \
    bash -c "cd '$dir' && GIT_LFS_SKIP_SMUDGE=1 '$UV' sync$extra_args \
      || { sleep 3; cd '$dir' && GIT_LFS_SKIP_SMUDGE=1 '$UV' sync$extra_args; }"
}

_SYNC_R="par_run"; (( SYNC_SERIAL )) && _SYNC_R="run_sync"
if (( REPO_DEV_RUNTIME )); then
  if [[ -f "$(venv_python "$VENV_IDENTITY_DIR/.venv")" && -f "$(venv_python "$VENV_MANAGER_DIR/.venv")" ]]; then
    info "[identity/manager] dev 模式:使用开发检出 venv(跳过 uv sync)"
  else
    warn "[identity/manager] dev 检出还没有完整 .venv——请先手动 uv sync,否则拉起会失败"
    par_has_failed || PAR_FAILED+=("dev identity/manager venv")
  fi
else
  "$_SYNC_R" "sync:identity" "$LOG_DIR/sync-identity.log" \
    bash -c "cd '$VENV_IDENTITY_DIR' && '$UV' sync"

  "$_SYNC_R" "sync:manager" "$LOG_DIR/sync-manager.log" \
    bash -c "cd '$VENV_MANAGER_DIR' && '$UV' sync"
fi

sync_repo runtime    "$VENV_RUNTIME_DIR"  "$REPO_DEV_RUNTIME"
sync_repo gateway    "$REPO_GATEWAY"      "$REPO_DEV_GATEWAY"  "--extra enterprise --extra a2a"
#   gateway extras:enterprise → openjiuwen-runtime-foundation==0.1.2b1
#   (自带 redis/pymysql/sqlalchemy 等全部 DB 驱动声明);a2a →
#   a2a-sdk[http-server]==1.0.0(manager_config 挂载链需要,缺了会静默
#   跳过 /api/health 挂载,manager 建实例探活即 404)。dev 检出需自备。

sync_repo workswarm  "$REPO_JIUWENCLAW"   "$REPO_DEV_JIUWENCLAW"

sync_repo agent-memory "$REPO_AGENT_MEMORY" "$REPO_DEV_AGENT_MEMORY"

par_wait || true
# 设计原则:各仓只用自己 pyproject/uv.lock 定义的依赖,部署工具不做任何
# 跨仓顶升/补偿——上游 tip 代码与自身 lock 不一致(缺模块/缺列)属于上游
# bug,必须在上游仓库修复(升级 lock 或修正 import),本工具只负责把失败
# 信息完整暴露(chat.error/日志转储会带出缺失模块名)。
#
par_has_failed && fail "存在失败的 venv 同步" && exit 1

# venv python 路径写盘,供后续脚本取用
cat > "$PID_DIR/venvs.env" <<EOF
VENV_IDENTITY_PY="$(venv_python "$VENV_IDENTITY_DIR/.venv")"
VENV_MANAGER_PY="$(venv_python "$VENV_MANAGER_DIR/.venv")"
VENV_RUNTIME_PY="$(venv_python "$VENV_RUNTIME_DIR/.venv")"
VENV_GATEWAY_PY="$(venv_python "$REPO_GATEWAY/.venv")"
VENV_JIUWENCLAW_PY="$(venv_python "$REPO_JIUWENCLAW/.venv")"
VENV_AGENT_MEMORY_PY="$(venv_python "$REPO_AGENT_MEMORY/.venv")"
EOF
info "六个 venv 同步完成(python 路径见 pids/venvs.env)"
