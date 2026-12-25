#!/usr/bin/env bash
# 各服务端口探活一览
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

IDENTITY_URL="http://127.0.0.1:$PORT_IDENTITY/v1/auth/public_key"
MANAGER_URL="http://127.0.0.1:$PORT_MANAGER/docs"
RUNTIME_URL="http://127.0.0.1:$PORT_RUNTIME/healthz"
GATEWAY_URL="http://127.0.0.1:$PORT_GATEWAY_WEB/api/v1/health"
USER_BACKEND_URL="http://127.0.0.1:$PORT_USER_BACKEND/ready"
USER_WEB_URL="http://127.0.0.1:$PORT_USER_WEB/"
MANAGER_WEB_URL="http://127.0.0.1:$PORT_MANAGER_WEB/"

printf '%-14s %-5s  %s\n' "服务" "状态" "地址"
for spec in "identity:$IDENTITY_URL" "manager:$MANAGER_URL" "runtime:$RUNTIME_URL" \
            "gateway:$GATEWAY_URL" "user_backend:$USER_BACKEND_URL" \
            "user_web:$USER_WEB_URL" "manager_web:$MANAGER_WEB_URL"; do
  name="${spec%%:*}"; url="${spec#*:}"
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$url" 2>/dev/null)
  state="DOWN"; [[ "$code" =~ ^[23] ]] && state="UP"
  printf '%-14s %-4s  %s\n' "$name" "$state" "$url"
done
