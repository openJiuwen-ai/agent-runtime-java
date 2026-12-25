#!/usr/bin/env bash
# 端到端校验:七项断言(服务存活/绑定落库/scope 参数/用户面准入/WS 握手/全链聊天/pod 拉起)
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env" 2>/dev/null || true

[[ -n "${VENV_JIUWENCLAW_PY:-}" && -f "$PID_DIR/seed.env" ]] || {
  fail "需要已同步的 venv 与 seed.env —— 先跑 init/bind(60-seed)"
  exit 1
}

"$VENV_JIUWENCLAW_PY" "$ROOT/tools/e2e_check.py" \
  --manager "http://127.0.0.1:$PORT_MANAGER" \
  --identity "http://127.0.0.1:$PORT_IDENTITY" \
  --gateway "http://127.0.0.1:$PORT_GATEWAY_WEB" \
  --runtime "http://127.0.0.1:$PORT_RUNTIME" \
  --user-backend "http://127.0.0.1:$PORT_USER_BACKEND" \
  --user-web "http://127.0.0.1:$PORT_USER_WEB" \
  --user-web-port "$PORT_USER_WEB" \
  --manager-web "http://127.0.0.1:$PORT_MANAGER_WEB" \
  --mock "http://127.0.0.1:$PORT_MOCK_LLM" \
  --gateway-db "$GATEWAY_DB_FILE" \
  --manager-db "$MANAGER_DB_FILE" \
  --seed-env "$PID_DIR/seed.env" \
  --user user1 --user-password "$USER1_PASSWORD" \
  --admin-password "$ADMIN_PASSWORD"
