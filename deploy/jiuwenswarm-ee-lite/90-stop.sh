#!/usr/bin/env bash
# 逆序停止全部服务,并清理 agentserver 残留
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env" 2>/dev/null || true

step "停止用户面"
kill_pidfile user_backend "$PID_DIR/user_backend.pid" "enterprise_backend:create_app"
kill_pidfile user_web "$PID_DIR/user_web.pid" "channels.web.app_web"
kill_pidfile manager_web "$PID_DIR/manager_web.pid" "manager_server.manager_web"

step "停止核心"
kill_pidfile mock_llm "$PID_DIR/mock_llm.pid" "tools/mock_llm.py"
kill_pidfile agent_memory "$PID_DIR/agent_memory.pid" "tools/agent_memory_local.py"
kill_pidfile gateway "$PID_DIR/gateway.pid" "agent_gateway.app_gateway"
kill_pidfile runtime "$PID_DIR/runtime.pid" "agent_runtime.cli"
kill_pidfile manager "$PID_DIR/manager.pid" "manager_server.main"
kill_pidfile identity "$PID_DIR/identity.pid" "identity_center.main"

step "清理 agentserver 残留 pod 进程"
if [[ -x "${VENV_JIUWENCLAW_PY:-}" ]]; then
  "$VENV_JIUWENCLAW_PY" "$ROOT/tools/kill_tree.py" \
    "jiuwenswarm.server.app_agentserver" \
    "java_agent_launcher.py" \
    "agent-lite-server.jar" \
    | while IFS= read -r line; do info "[sweep] $line"; done
fi
info "全部已停止"
