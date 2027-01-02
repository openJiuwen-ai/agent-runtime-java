#!/usr/bin/env bash
# 端到端校验:七项断言(服务存活/绑定落库/scope 参数/用户面准入/WS 握手/全链聊天/pod 拉起)
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env" 2>/dev/null || true

case_args=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --case)
      [[ $# -ge 2 ]] || { fail "--case 需要用例 id"; exit 1; }
      case_args+=(--case "$2")
      shift 2
      ;;
    --case=*)
      case_args+=(--case "${1#--case=}")
      shift
      ;;
    *)
      fail "未知参数: $1（当前仅支持 --case <id>）"
      exit 1
      ;;
  esac
done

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
  --agent-memory "http://127.0.0.1:$PORT_AGENT_MEMORY" \
  --agent-memory-data-dir "$AGENT_MEMORY_DATA_DIR" \
  --gateway-db "$GATEWAY_DB_FILE" \
  --manager-db "$MANAGER_DB_FILE" \
  --seed-env "$PID_DIR/seed.env" \
  --user user1 --user-password "$USER1_PASSWORD" \
  --admin-password "$ADMIN_PASSWORD" \
  --agent-memory-key "$(cat "$AGENT_MEMORY_API_KEY_FILE" 2>/dev/null || true)" \
  --memory-provider "${MEMORY_PROVIDER:-jiuwen2}" \
  "${case_args[@]}"
