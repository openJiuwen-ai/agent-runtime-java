#!/usr/bin/env bash
# 经用户面前端反代发一轮聊天(WS 全链验证)
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env"
[[ -f "$PID_DIR/seed.env" ]] || { echo "[61-chat] 缺 $PID_DIR/seed.env——先跑 60-seed.sh"; exit 1; }
source "$PID_DIR/seed.env"

JID="$SEED_JID"
ORG="$SEED_ORG"
BOT="$SEED_BOT"
# token 保鲜:identity 重启(密钥状态变化)或 token 过期都会让 seed 时的
# 旧 token 401——每次尝试前重新签发(seed 的实例/授权/组织
# 数据持久在库,无需重播 60-seed)。
issue_token() {
  "$VENV_JIUWENCLAW_PY" - "$PORT_IDENTITY" "$USER1_PASSWORD" <<'PY'
import json, sys, urllib.parse, urllib.request
port, pwd = sys.argv[1], sys.argv[2]
req = urllib.request.Request(
    f"http://127.0.0.1:{port}/v1/auth/token",
    data=urllib.parse.urlencode({"username": "user1", "password": pwd}).encode(),
    method="POST")
print(json.load(urllib.request.urlopen(req))["access_token"])
PY
}
# group_id=组织 id(企业准入要求 group ∈ 用户 identity 组织;cookie 仍带 jid)
WS_URL="ws://127.0.0.1:$PORT_USER_WEB/ws?user_id=user1&bot_id=$BOT&group_id=$ORG"

# 首次 deploy 偶发退出码 5、空 agent.log 后,Runtime 的 autoscale 会陷入
# 每 3s 连续失败且不自愈的循环;重启 Runtime 清路由表后立即恢复。
restart_runtime() {
  source "$ROOT/lib/services.sh"
  init_service_paths
  kill_pidfile runtime "$PID_DIR/runtime.pid" "agent_runtime.cli"
  start_runtime
  wait_http "http://127.0.0.1:$PORT_RUNTIME/healthz" 60 runtime
}

step "WS 全链聊天(user_web :19012 → 后端 :19013 → gateway → pod)"
# 冷启动窗口内 autoscale/leader deploy 会并发拉 Pod,可能短暂报
# leader deploy aborted;与 deploy.sh init 一致做有界重试,第 2 次失败后重启 Runtime。
for attempt in 1 2 3; do
  TOKEN="$(issue_token)"
  [[ -n "$TOKEN" ]] || { fail "user1 token 签发失败(identity 未就绪?)"; exit 1; }
  if "$VENV_JIUWENCLAW_PY" "$ROOT/tools/chat_ws.py" \
      --ws-url "$WS_URL" \
      --token "$TOKEN" \
      --jid "$JID" \
      --session-id "sess-$(date +%s)" \
      --req-id "req-$(date +%s)" \
      --content "shell 联调固定台词" \
      --timeout 540; then
    exit 0
  fi
  if (( attempt == 1 )); then
    warn "聊天验证第 1 次未通过(常见于 autoscale/leader deploy 冷启动竞争),12s 后重试"
    sleep 12
  elif (( attempt == 2 )); then
    warn "聊天验证第 2 次仍未通过,重启 runtime 清 autoscale 失败循环后重试"
    restart_runtime || { fail "runtime 重启失败"; exit 1; }
    sleep 5
  fi
done
fail "3 次聊天验证均未通过,排查 run/logs/runtime.log 与 gateway.log"
exit 1
