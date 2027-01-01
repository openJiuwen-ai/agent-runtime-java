# 服务拉起/就绪等待函数(30-start.sh 与 deploy.sh 共用;勿在此打印多余输出)
# 依赖:lib/process.sh 已 source(含 config/env.sh);pids/venvs.env 已 source。

IDENTITY_URL="http://127.0.0.1:$PORT_IDENTITY"
MANAGER_URL="http://127.0.0.1:$PORT_MANAGER"
RUNTIME_URL="http://127.0.0.1:$PORT_RUNTIME"
GATEWAY_URL="http://127.0.0.1:$PORT_GATEWAY_WEB"
USER_BACKEND_URL="http://127.0.0.1:$PORT_USER_BACKEND"
USER_WEB_URL="http://127.0.0.1:$PORT_USER_WEB"
MANAGER_WEB_URL="http://127.0.0.1:$PORT_MANAGER_WEB"
AGENT_MEMORY_URL="http://127.0.0.1:$PORT_AGENT_MEMORY"

# PYTHONPATH 条目(Windows 混合斜杠;分号分隔,os.pathsep)
# 仅 manager 需要:manager venv 自装 openjiuwen_runtime_foundation(editable,
# 指向 agent-runtime 仓内 foundation)但缺 openjiuwen_runtime.service 部分,
# 注入同仓 service/ 源码补齐;applications/manager 父目录一并注入以覆盖
# manager 侧的兄弟包引用。identity/runtime/gateway 三个 venv 均可自解析,
# 不再注入 PYTHONPATH。
# 传递方式:spawn 前在父 shell export,子进程 fork 继承——不要写进
# bash -c 的双引号串里(内层引号会终止外层引号,PYTHONPATH 的分号
# 被内层 bash 当命令分隔符,只留第一段 → ModuleNotFoundError)。
init_service_paths() {
  # PYTHONPATH 分隔符与路径格式跨平台(Windows: 混合斜杠+';';Linux: POSIX+':')
  local sep=":"; ((_SHELL_WINDOWS)) && sep=";"
  PP_MANAGER="$(_to_native "$REPO_RUNTIME/applications/manager")$sep$(_to_native "$REPO_RUNTIME/service")"
}

# ---------- mock LLM(假端点,播种的模型模板 api_base 指向这里) ----------
start_mock_llm() {
  spawn mock_llm "$PID_DIR/mock_llm.pid" "$LOG_DIR/mock_llm.log" bash -c "
    exec env PORT_MOCK_LLM='$PORT_MOCK_LLM' PORT_MOCK_HOST='$BIND_HOST' '$VENV_JIUWENCLAW_PY' '$ROOT/tools/mock_llm.py'"
}

wait_mock_llm() {
  if wait_http "http://127.0.0.1:$PORT_MOCK_LLM/healthz" 15 "mock_llm"; then
    return 0
  fi
  _dump_log_tail mock_llm
  return 1
}

memory_provider() {
  if [[ -n "${MEMORY_PROVIDER:-}" ]]; then
    case "$MEMORY_PROVIDER" in
      jiuwen2|lite) printf '%s' "$MEMORY_PROVIDER" ;;
*) fail "MEMORY_PROVIDER must be jiuwen2 or lite: $MEMORY_PROVIDER"; return 1 ;;
    esac
    return 0
  fi
  printf '%s' 'jiuwen2'
}

validated_memory_provider() {
  local provider
  provider="$(memory_provider)" || return 1
  printf '%s' "$provider"
}

write_java_agent_memory_config() {
  load_agent_memory_key
  local provider
  provider="$(memory_provider)"
  mkdir -p "$RUN_DIR/java"
  cat > "$RUN_DIR/java/agent-memory.yml" <<EOF
openjiuwen:
  service:
    middleware:
      memory:
        enabled: true
        provider: $provider
        endpoint: \${JIUWEN2_ENDPOINT:http://127.0.0.1:8137}
        encrypted-api-key: \${JIUWEN2_API_KEY:}
        infer-on-sync: \${MEMORY_INFER_ON_SYNC:false}
        scope-org: \${JIUWEN2_SCOPE_ORG:local}
        scope-user: \${JIUWEN2_SCOPE_USER:developer}
EOF
}

# ---------- agent-memory 2.0 local service ----------
ensure_agent_memory_key() {
  mkdir -p "$AGENT_MEMORY_DATA_DIR"
  if [[ -f "$AGENT_MEMORY_API_KEY_FILE" && -s "$AGENT_MEMORY_API_KEY_FILE" ]]; then
    return 0
  fi
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex 32 > "$AGENT_MEMORY_API_KEY_FILE"
  else
    "$VENV_AGENT_MEMORY_PY" - "$AGENT_MEMORY_API_KEY_FILE" <<'PY'
import secrets
import sys
from pathlib import Path

path = Path(sys.argv[1])
path.write_text(secrets.token_hex(32), encoding="utf-8")
PY
  fi
  chmod 600 "$AGENT_MEMORY_API_KEY_FILE" 2>/dev/null || true
}

load_agent_memory_key() {
  if [[ -z "${JIUWEN2_API_KEY:-}" && -f "$AGENT_MEMORY_API_KEY_FILE" ]]; then
    local memory_key
    memory_key=$(cat "$AGENT_MEMORY_API_KEY_FILE")
    export JIUWEN2_API_KEY="$memory_key"
    export JIUWEN_MEMORY_API_KEY="$memory_key"
  fi
  export JIUWEN2_ENDPOINT="${JIUWEN2_ENDPOINT:-http://127.0.0.1:$PORT_AGENT_MEMORY}"
}

start_agent_memory() {
  local provider
  provider="$(memory_provider)" || return 1
  if [[ "$provider" != "jiuwen2" ]]; then
    info "[agent_memory] MEMORY_PROVIDER=$provider，跳过外部 agent-memory 拉起"
    return 0
  fi
  if port_in_use "$PORT_AGENT_MEMORY"; then
    fail "agent-memory 端口 $PORT_AGENT_MEMORY 已被占用；请先执行 bash 90-stop.sh"
    return 1
  fi
  if [[ -z "${VENV_AGENT_MEMORY_PY:-}" || ! -f "$VENV_AGENT_MEMORY_PY" ]]; then
    fail "agent-memory venv 不可用,先跑 10-sync.sh"; return 1
  fi
  ensure_agent_memory_key
  mkdir -p "$AGENT_MEMORY_MARKDOWN_ROOT"
  info "[agent_memory] data root=$(_to_native "$AGENT_MEMORY_MARKDOWN_ROOT")"
  export JIUWEN2_ENDPOINT="http://127.0.0.1:$PORT_AGENT_MEMORY"
  local memory_key
  memory_key=$(cat "$AGENT_MEMORY_API_KEY_FILE")
  export JIUWEN2_API_KEY="$memory_key"
  export JIUWEN_MEMORY_API_KEY="$memory_key"
  spawn agent_memory "$PID_DIR/agent_memory.pid" "$LOG_DIR/agent_memory.log" bash -c "
    exec '$VENV_AGENT_MEMORY_PY' '$ROOT/tools/agent_memory_local.py' \
      --repo '$REPO_AGENT_MEMORY' \
      --config '$REPO_AGENT_MEMORY/docker/jiuwenswarm-ee/config.example.yml' \
      --memory-data-root '$(_to_native "$AGENT_MEMORY_MARKDOWN_ROOT")' \
      --port '$PORT_AGENT_MEMORY'"
}

_memory_smoke() {
  local py="${VENV_AGENT_MEMORY_PY:-}"
  local scope_a='{"org":"org-a","space":"bot-a","user":"user-a","agent":"main_agent","session":"smoke-a"}'
  local scope_b='{"org":"org-b","space":"bot-b","user":"user-b","agent":"main_agent","session":"smoke-b"}'
  local marker="s3-memory-smoke-$(date +%s)"
  "$py" - "$AGENT_MEMORY_URL" "$JIUWEN2_API_KEY" \
    "$scope_a" "$scope_b" "$marker" <<'PY'
import json
import sys
import httpx

base, service_key, scope_a, scope_b, marker = sys.argv[1:]
scope_a = json.loads(scope_a)
scope_b = json.loads(scope_b)
common = {"Authorization": f"Bearer {service_key}", "Content-Type": "application/json"}
headers_a = {**common, "X-Org-Id": "org-a", "X-Space-Id": "bot-a",
             "X-Principal-Type": "user", "X-Principal-Id": "user-a"}
headers_b = {**common, "X-Org-Id": "org-b", "X-Space-Id": "bot-b",
             "X-Principal-Type": "user", "X-Principal-Id": "user-b"}

with httpx.Client(timeout=15.0, headers=headers_a) as client:
    # The trusted entrypoint verifies the service key and dynamically checks
    # the server-provided user identity against the target scope.
    added = client.post(f"{base}/v1/add", json={"content": marker, "scope": scope_a})
    added.raise_for_status()
    payload = added.json()
    if isinstance(payload, list):
        payload = payload[0] if payload else {}
    if isinstance(payload, dict):
        unit_id = payload.get("item_id") or payload.get("id")
        if unit_id is None:
            item = payload.get("item") or {}
            unit_id = item.get("item_id") or item.get("id")
    else:
        unit_id = payload
    if not unit_id:
        raise RuntimeError("write smoke returned no unit id")
    found = client.post(
        f"{base}/v1/search",
        json={"query": marker, "context": {"scope": scope_a, "extensions": {}}, "top_k": 5, "disclosure": "l2"})
    found.raise_for_status()
    if marker not in found.text:
        raise RuntimeError("search smoke did not return the written marker")
    isolated = httpx.post(f"{base}/v1/search", headers=headers_b, timeout=15.0,
                          json={"query": marker, "context": {"scope": scope_b, "extensions": {}}, "top_k": 5, "disclosure": "l2"})
    isolated.raise_for_status()
    if marker in isolated.text:
        raise RuntimeError("tenant isolation smoke failed")
    removed = client.post(
        f"{base}/v1/delete",
        json={"selector": {"unit_ids": [unit_id], "scope": scope_a,
                           "mode": "purge"}})
    removed.raise_for_status()
    if unit_id not in removed.text:
        raise RuntimeError("delete smoke did not remove the written unit")
PY
  "$py" - "$AGENT_MEMORY_URL" <<'PY'
import sys
import httpx
r = httpx.get(f"{sys.argv[1]}/healthz", timeout=5.0)
r.raise_for_status()
PY
}

wait_agent_memory() {
  local provider
  provider="$(memory_provider)" || return 1
  if [[ "$provider" != "jiuwen2" ]]; then
    return 0
  fi
  if wait_http "$AGENT_MEMORY_URL/healthz" 30 "agent_memory"; then
    export JIUWEN2_ENDPOINT="http://127.0.0.1:$PORT_AGENT_MEMORY"
    load_agent_memory_key
    if _memory_smoke; then
      info "[agent_memory] 认证读写/删除与租户隔离 smoke 通过"
      return 0
    fi
    fail "[agent_memory] healthz 可达,但认证读写/删除 smoke 失败"
    _dump_log_tail agent_memory
  fi
  return 1
}

# ---------- 核心四服务 ----------
start_identity() {
  spawn identity "$PID_DIR/identity.pid" "$LOG_DIR/identity.log" bash -c "
    cd '$IDENTITY_CENTER_DIR' && exec env   IDENTITY_DB_TYPE=sqlite IDENTITY_SQLITE_PATH='$DATA_DIR/identity.db'   IDENTITY_REST_HOST='$BIND_HOST' IDENTITY_REST_PORT='$PORT_IDENTITY'   IDENTITY_SEED_ADMIN=true IDENTITY_ADMIN_PASSWORD='$ADMIN_PASSWORD'   IDENTITY_SEED_USER1=true IDENTITY_USER1_PASSWORD='$USER1_PASSWORD'   MANAGER_WEB_PROXY_TARGET='$MANAGER_URL'   '$VENV_IDENTITY_PY' -m identity_center.main"
}

start_manager() {
  export PYTHONPATH="$PP_MANAGER"
  spawn manager "$PID_DIR/manager.pid" "$LOG_DIR/manager.log" bash -c "
    cd '$MANAGER_SERVER_DIR' && exec env   MANAGER_REST_HOST='$BIND_HOST' MANAGER_REST_PORT='$PORT_MANAGER'   MANAGER_DB_TYPE=sqlite MANAGER_SQLITE_PATH='$DATA_DIR/manager.db'   IDENTITY_PUBLIC_KEY_URL='$IDENTITY_URL/v1/auth/public_key'   REDIS_URL=   MANAGER_WEB_USER_WEB_TARGET='$USER_WEB_URL'   MANAGER_WEB_GATEWAY_HTTP_TARGET='$USER_BACKEND_URL'   MANAGER_WEB_GATEWAY_WS_TARGET='ws://127.0.0.1:$PORT_USER_BACKEND'   '$VENV_MANAGER_PY' -m manager_server.main"
}

start_runtime() {
  export JIUWEN2_ENDPOINT="${JIUWEN2_ENDPOINT:-http://127.0.0.1:$PORT_AGENT_MEMORY}"
  load_agent_memory_key
  if [[ "$AGENT_SERVER_IMPLEMENTATION" == "java" ]]; then
    [[ -f "$JAVA_AGENT_JAR" ]] || { fail "Java JAR 未构建,先运行 05-build-java.sh"; return 1; }
    export AGENT_RUNTIME_SUBPROCESS_LAUNCHER_SCRIPT="$JAVA_AGENT_LAUNCHER"
    export AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP='{"sse":"AGENT_HTTP_PORT"}'
    export JAVA_LITE_AGENT_JAR="$JAVA_AGENT_JAR" JAVA_HOME="$JAVA_HOME"
    write_java_agent_memory_config
    export JAVA_LITE_ADDITIONAL_CONFIG="$RUN_DIR/java/agent-memory.yml"
    info "Runtime Agent Pod 实现:Java / SQLite"
  else
    export AGENT_RUNTIME_SUBPROCESS_MODULE=jiuwenswarm.server.app_agentserver
    info "Runtime Agent Pod 实现:Python"
  fi
  spawn runtime "$PID_DIR/runtime.pid" "$LOG_DIR/runtime.log" bash -c "
    cd '$REPO_RUNTIME/applications/agent_runtime' && exec env   AGENT_RUNTIME_MODE=local   AGENT_RUNTIME_SQLITE_PATH='$DATA_DIR/agent_runtime.db'   AGENT_RUNTIME_DEPLOY_MODE=subprocess   AGENT_RUNTIME_SUBPROCESS_DATA_ROOT='$DATA_DIR/agentserver_pods'   AGENT_RUNTIME_SUBPROCESS_PYTHON='$VENV_JIUWENCLAW_PY'   AGENT_RUNTIME_SUBPROCESS_READY_TIMEOUT=600   GATEWAY_SQLITE_PATH='$GATEWAY_DB_FILE'   LITE_POD_COMPAT_PATH='$POD_SHIM_DIR'   OPENJIUWEN_SERVICE_HOST='$BIND_HOST' OPENJIUWEN_SERVICE_PORT='$PORT_RUNTIME'   '$VENV_RUNTIME_PY' -m agent_runtime.cli --mode local --port '$PORT_RUNTIME'"
}

start_gateway() {
  spawn gateway "$PID_DIR/gateway.pid" "$LOG_DIR/gateway.log" bash -c "
    cd '$REPO_GATEWAY' && exec env   WEB_HOST='$BIND_HOST' WEB_PORT='$PORT_GATEWAY_WEB'   GATEWAY_HOST='$BIND_HOST' GATEWAY_PORT='$PORT_GATEWAY_TUI'   JIUWENSWARM_EDITION=enterprise   JIUWENSWARM_DATA_DIR='$DATA_DIR/gateway_workspace'   JIUWENSWARM_CLI_PORTS=1   GATEWAY_EPHEMERAL_BACKEND=memory   GATEWAY_DB_TYPE=sqlite GATEWAY_SQLITE_PATH='$GATEWAY_DB_FILE'   GATEWAY_DB_HOST=127.0.0.1   GATEWAY_AGENT_CLIENT_MODE=runtime   GATEWAY_RUNTIME_MANAGER_URL='$RUNTIME_URL'   GATEWAY_MANAGER_HTTP_URL='$MANAGER_URL'   GATEWAY_CONFIG_POLL_ENABLED=false   JIUWENSWARM_LINK_MTLS_MODE=off   GATEWAY_WEB_READY_TIMEOUT_SECONDS=40   GATEWAY_IDENTITY_CENTER_URL='$IDENTITY_URL'   GATEWAY_MANAGER_DB_TYPE=sqlite GATEWAY_MANAGER_DB_SQLITE_PATH='$MANAGER_DB_FILE'   AGENT_SERVER_URL=   '$VENV_GATEWAY_PY' -m agent_gateway.app_gateway"
}

# ---------- sqlite 只读视图(幂等;user_backend 准入查这批视图) ----------
provision_views() {
  mkdir -p "$DATA_DIR"
  "$VENV_JIUWENCLAW_PY" - "$DATA_DIR/manager.db" <<'PY'
import sqlite3, sys
conn = sqlite3.connect(sys.argv[1])
# 列名对齐用户面 Catalog 与 manager 新 schema(cluster 重命名已落到管理面
# 表层,jiuwenclaw_id 旧列名不复存在)。
views = (
    ("user_access_instance",
     "SELECT cluster_id, cluster_name, "
     "gateway_host AS gateway_http, gateway_host AS gateway_ws FROM instance_info"),
    ("user_access_instance_grant",
     "SELECT cluster_id, subject_type, subject_id, login_policy, "
     "enabled, expires_at FROM instance_grant"),
    ("user_access_agent_definition",
     "SELECT agent_config_template_id, runtime_template_id, agent_name "
     "FROM agent_definition WHERE deleted = 0"),
    ("user_access_instance_service_resource",
     "SELECT cluster_id, resource_id, ref_template_id, priority, "
     "match_expr, enabled, expires_at FROM instance_service_resource"),
    ("user_access_agent_resource",
     "SELECT r.cluster_id, r.resource_id, r.resource_name, r.match_expr, "
     "r.enabled, r.expires_at, r.ref_template_id, "
     "COALESCE(json_extract(t.data, '$.upload_local_expert') = 'true', 0) "
     "AS upload_local_expert, "
     "COALESCE(json_extract(t.data, '$.upload_local_skill') = 'true', 0) "
     "AS upload_local_skill, "
     "COALESCE(json_extract(t.data, '$.allow_custom_connector') = 'true', 0) "
     "AS allow_custom_connector, "
     "COALESCE(json_type(t.data, '$.allow_skill_publish') = 'true', 0) "
     "AS allow_skill_publish "
     "FROM instance_agent_resource r LEFT JOIN agent_template t "
     "ON t.template_id = r.ref_template_id"),
)
for name, sel in views:
    conn.execute(f"DROP VIEW IF EXISTS {name}")
    conn.execute(f"CREATE VIEW {name} AS {sel}")
conn.commit()

# 当场校验两类漂移(否则静默后置到用户面 /ready 503 才暴露):
# ① 管理面 schema 漂移:视图 SELECT 触发底层列检查(no such column 立刻炸)
# ② 契约漂移:视图列集合 vs Catalog Table 定义(jiuwenswarm tip 演化补列,
#    如 upload_local_skill→allow_custom_connector→allow_skill_publish)
# 不一致即 exit 3,30-start/deploy 在供应阶段就给出缺列明细并终止。
import importlib.util as _iu
cat = None
try:
    from jiuwenswarm.channels.web.enterprise_web_server.enterprise_catalog import Catalog
    cat = Catalog(None)   # 仅取 Table 列定义,不连库
except Exception:
    pass
for name, _sel in views:
    cols = [r[1] for r in conn.execute(f"PRAGMA table_info({name})")]
    conn.execute(f"SELECT * FROM {name} LIMIT 0")   # ① 管理面 schema 漂移即炸
    if cat is not None:
        table = next((t for t in cat.tables() if t.name == name), None)
        if table is not None:
            expected = [c.name for c in table.columns]
            missing = [c for c in expected if c not in cols]
            if missing:
                print(f"[views][contract] {name} 缺列: {missing} —— "
                      f"jiuwenswarm tip 的 Catalog 已演化,请同步 provision_views", file=sys.stderr)
                sys.exit(3)
print(f"[views] 契约校验通过 x{len(views)}(含 Catalog 列比对)")
PY
}

# ---------- 用户面三进程 ----------
start_user_backend() {
  spawn user_backend "$PID_DIR/user_backend.pid" "$LOG_DIR/user_backend.log" bash -c "
    cd '$DATA_DIR/user_backend_workspace' && exec env   JIUWENSWARM_EDITION=enterprise   USER_BACKEND_DB_TYPE=sqlite   USER_BACKEND_SQLITE_PATH='$USER_BACKEND_SQLITE_PATH'   USER_BACKEND_IDENTITY_URL='$IDENTITY_URL'   USER_BACKEND_MANAGER_URL='$MANAGER_URL'   USER_BACKEND_DEFAULT_GATEWAY_HTTP='$GATEWAY_URL'   USER_BACKEND_DEFAULT_GATEWAY_WS='ws://127.0.0.1:$PORT_GATEWAY_WEB'   '$VENV_JIUWENCLAW_PY' -m uvicorn jiuwenswarm.channels.web.enterprise_web_server.enterprise_backend:create_app --factory --host '$BIND_HOST' --port '$PORT_USER_BACKEND'"
}

start_user_web() {
  spawn user_web "$PID_DIR/user_web.pid" "$LOG_DIR/user_web.log" bash -c "
    cd '$DATA_DIR/user_web_workspace' && exec env   JIUWENSWARM_EDITION=enterprise WEB_TRANSPORT=http LOGIN_AUTH_SIMULATE=false   USER_WEB_BACKEND_TARGET='http://127.0.0.1:$PORT_USER_BACKEND'   USER_WEB_MANAGER_TARGET='$MANAGER_URL' USER_WEB_IDP_TARGET='$IDENTITY_URL'   JIUWENSWARM_DATA_DIR='$DATA_DIR/user_web_workspace'   '$VENV_JIUWENCLAW_PY' -m jiuwenswarm.channels.web.app_web --host '$BIND_HOST' --port '$PORT_USER_WEB' --dist '$USER_WEB_DIST' --proxy-target '$GATEWAY_URL'"
}

start_manager_web() {
  spawn manager_web "$PID_DIR/manager_web.pid" "$LOG_DIR/manager_web.log" bash -c "
    exec env   '$VENV_MANAGER_PY' -m manager_server.manager_web --host '$BIND_HOST' --port '$PORT_MANAGER_WEB'   --dist '$MANAGER_WEB_DIST'   --proxy-target '$MANAGER_URL' --idp-target '$IDENTITY_URL'   --user-web-target '$USER_WEB_URL'   --gateway-http-target '$GATEWAY_URL' --gateway-ws-target 'ws://127.0.0.1:$PORT_GATEWAY_WEB'"
}

# ---------- 就绪等待 ----------
# ---- 就绪等待(失败时打印失败服务的日志尾部,便于容器/CI 直接定位) ----
_dump_log_tail() {
  local name
  for name in "$@"; do
    echo "----- [$name] 日志尾部(run/logs/$name.log 最后 40 行)-----"
    tail -n 40 "$LOG_DIR/$name.log" 2>/dev/null || echo "(无日志文件)"
    echo
  done
}

# 通用等待:参数=逗号分隔的服务名(须在 _status_specs 清单内)
_wait_specs_ready() {
  local names_csv="$1" timeout="$2" label="$3"
  local -a names=()
  local IFS=','
  read -ra names <<< "$names_csv"
  unset IFS
  local deadline=$((SECONDS + timeout))
  declare -A codes
  while (( SECONDS < deadline )); do
    while IFS='|' read -r plane name port path; do
      case ",$names_csv," in
        *",$name,"*)
          codes[$name]=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2             "http://127.0.0.1:$port$path" 2>/dev/null) ;;
      esac
    done < <(_status_specs)
    local all_ok=1 n
    for n in "${names[@]}"; do
      [[ "${codes[$n]:-}" =~ ^[23] ]] || all_ok=0
    done
    (( all_ok )) && return 0
    sleep 1
  done
  local -a failed=()
  for n in "${names[@]}"; do
    [[ "${codes[$n]:-}" =~ ^[23] ]] || failed+=("$n")
  done
  fail "$label 未就绪: $(for n in "${names[@]}"; do printf '%s=%s ' "$n" "${codes[$n]:-}"; done)"
  _dump_log_tail "${failed[@]}"
  return 1
}

wait_core_ready()       { _wait_specs_ready "identity,manager,runtime,gateway" 150 "核心四服务"; }
wait_runtime_ready()    { _wait_specs_ready "runtime,gateway"                  150 "运行面"; }
wait_manager_core_ready() { _wait_specs_ready "identity,manager"               150 "管理面后端"; }
wait_userplane_ready()  { _wait_specs_ready "user_backend,user_web,manager_web" 120 "用户面"; }

# ---------- 状态一览(deploy.sh status / status -m) ----------
# 服务清单:平面|名称|端口|探针路径(每行一条)
_status_specs() {
  cat <<EOF
运行面|mock_llm|$PORT_MOCK_LLM|/healthz
运行面|runtime|$PORT_RUNTIME|/healthz
运行面|gateway|$PORT_GATEWAY_WEB|/api/v1/health
管理面|identity|$PORT_IDENTITY|/v1/auth/public_key
管理面|manager|$PORT_MANAGER|/docs
管理面|manager_web|$PORT_MANAGER_WEB|/
用户面|user_backend|$PORT_USER_BACKEND|/ready
用户面|user_web|$PORT_USER_WEB|/
EOF
  local provider
  provider="$(memory_provider)" || return 1
  if [[ "$provider" == "jiuwen2" ]]; then
    printf '%s\n' "运行面|agent_memory|$PORT_AGENT_MEMORY|/healthz"
  fi
}

# agentserver pod 状态(runtime /visualization/* 诊断接口,按 scope 池聚合;
# pod 是动态子进程——聊天时拉起、空闲被 sweeper 回收,不在固定服务表里)
render_pods() {
  local py="${VENV_JIUWENCLAW_PY:-}"
  if [[ -z "$py" || ! -f "$py" ]]; then
    echo "(pod 状态不可用:venv 未同步,先跑 10-sync.sh)"
    return 0
  fi
  "$py" - "$PORT_RUNTIME" <<'PY'
import json, sys, urllib.request

port = sys.argv[1]

def get(path):
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=3) as r:
            return json.load(r)
    except Exception:
        return None

scopes = get("/visualization/scopes")
if not scopes or not scopes.get("ok"):
    print("  (runtime 不可达,pod 状态未知)")
    raise SystemExit
rows = scopes.get("scopes") or []
if not rows:
    print("  (无活动 scope —— 当前没有 agentserver pod)")
    raise SystemExit
total = 0
for s in rows:
    n = int(s.get("pods") or 0)
    total += n
    sid = str(s.get("scope_id") or "")
    detail = get(f"/visualization/scope?scope_id={sid}") or {}
    pods = ((detail.get("rm") or {}).get("pods")) or []
    print(f"  scope {sid[:13]}…  pods={n}(空闲 {s.get('idle', 0)} 部署中 {s.get('deploying', 0)})"
          f"  会话 {s.get('session_count', 0)}")
    for p in pods:
        state = "空闲" if p.get("idle") else str(p.get("phase") or "工作中")
        port_sse = p.get("sse_port") or ""
        print(f"    ├ {p.get('pod_id')}  {state}  sse:{port_sse}")
print(f"  agentserver pod 合计 {total}")
PY
}

render_status() {
  local tmp; tmp=$(mktemp -d)
  local plane name port path
  # 并行探活:单帧成本 ≈ 最慢一个探针,而非串行累加
  while IFS='|' read -r plane name port path; do
    (
      curl -s -o /dev/null -w '%{http_code}' --max-time 2         "http://127.0.0.1:$port$path" >"$tmp/$name.code" 2>/dev/null
    ) &
  done < <(_status_specs)
  wait

  # 原生 PID(psutil 按 cmdline 签名匹配,跨平台)+ pod 段,单次采集
  local data_file="$tmp/data.txt"
  local py="${VENV_JIUWENCLAW_PY:-}"
  if [[ -n "$py" && -f "$py" && -f "$ROOT/tools/status_data.py" ]]; then
    "$py" "$ROOT/tools/status_data.py" "$PORT_RUNTIME" >"$data_file" 2>/dev/null || : >"$data_file"
  else
    : >"$data_file"
  fi

  printf '%-6s %-14s %-7s %-6s %-5s %s
' "平面" "服务" "PID" "端口" "HTTP" "状态"
  local run_ok=0 run_total=0 mgr_ok=0 mgr_total=0
  local pid alive code state
  while IFS='|' read -r plane name port path; do
    pid=""; alive=""
    # 优先 psutil 按签名找到的原生 PID;pidfile(MSYS/包装层 pid)仅兜底展示
    local npid
    npid=$(grep -E "^__PID__ $name=" "$data_file" 2>/dev/null | head -1 | cut -d= -f2)
    if [[ -n "$npid" ]]; then
      pid="$npid"; alive=1
    elif [[ -f "$PID_DIR/$name.pid" ]]; then
      pid=$(cat "$PID_DIR/$name.pid" 2>/dev/null)
      [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null && alive=1 && pid="$pid(包装)"
    fi
    code=$(cat "$tmp/$name.code" 2>/dev/null)
    if [[ "$code" =~ ^[23] ]]; then
      state="运行中"
    elif [[ "$code" == "000" || -z "$code" ]]; then
      state="停止"
    else
      state="异常($code)"
    fi
    case "$plane" in
      运行面) run_total=$((run_total + 1)); [[ "$state" == "运行中" ]] && run_ok=$((run_ok + 1)) ;;
      *)      mgr_total=$((mgr_total + 1)); [[ "$state" == "运行中" ]] && mgr_ok=$((mgr_ok + 1)) ;;
    esac
    [[ -n "$alive" ]] || pid="-"
    printf '%-6s %-14s %-7s %-6s %-5s %s
' "$plane" "$name" "$pid" "$port" "${code:--}" "$state"
  done < <(_status_specs)
  rm -rf "$tmp"
  echo
  echo "agentserver pod(动态子进程,聊天拉起/空闲回收):"
  render_pods "$data_file"
  echo
  echo "运行面 $run_ok/$run_total · 管理面+用户面 $mgr_ok/$mgr_total"
}

# 监视模式:整帧清屏重绘(不用光标上移——中文宽字符折行会导致行数漂移),
# 每秒一帧,Ctrl+C 退出。
status_loop() {
  while true; do
    printf '\033[2J\033[H'
    date '+%F %T'
    render_status
    printf '(每秒刷新,Ctrl+C 退出)\n'
    sleep 1
  done
}
