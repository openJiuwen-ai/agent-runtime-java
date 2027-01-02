#!/usr/bin/env bash
# 播种实例链:登录→实例→模板→资源,输出供 61-chat.sh 使用的 env 文件
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env"

step "播种实例链(manager API)"
"$VENV_JIUWENCLAW_PY" "$ROOT/tools/seed_instance.py" \
  --manager "http://127.0.0.1:$PORT_MANAGER" \
  --identity "http://127.0.0.1:$PORT_IDENTITY" \
  --admin-password "$ADMIN_PASSWORD" \
  --user user1 --user-password "$USER1_PASSWORD" \
  --gateway "http://127.0.0.1:$PORT_GATEWAY_WEB" \
  --runtime "http://127.0.0.1:$PORT_RUNTIME" \
  --user-web "http://127.0.0.1:$PORT_USER_WEB" \
  --user-backend "http://127.0.0.1:$PORT_USER_BACKEND" \
  --pod-compat "$POD_SHIM_DIR" \
  --agent-implementation "$AGENT_SERVER_IMPLEMENTATION" \
  --agent-host "$BIND_HOST" \
  --gateway-db "$GATEWAY_DB_FILE" \
  --out-env "$PID_DIR/seed.env" || exit 1

info "播种完成,env: $PID_DIR/seed.env"
if [[ -f "$PID_DIR/memory_isolation.env" ]]; then
  info "记忆隔离 E2E 配置: $PID_DIR/memory_isolation.env"
fi
