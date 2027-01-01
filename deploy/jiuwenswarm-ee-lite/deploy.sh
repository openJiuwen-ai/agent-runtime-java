#!/usr/bin/env bash
# 分平面部署入口(克隆→同步→构建→拉起一条龙;服务函数在 lib/services.sh)。
#
# 用法:
#   ./deploy.sh up            运行面:mock LLM + runtime + gateway(含 pod python 环境)
#   ./deploy.sh down          停运行面
#   ./deploy.sh manager up    管理面+用户面:identity + manager + manager_web
#                             + user_backend + user_web(identity 是两者的认证底座,随面拉起)
#   ./deploy.sh manager down  停管理面+用户面
#   ./deploy.sh status        全部进程状态一览(平面/PID/端口/HTTP 探活)
#   ./deploy.sh status --watch  同上,每秒刷新持续监视(-w 缩写,Ctrl+C 退出)
#
# 两平面可独立启停;要跑通聊天(61-chat)需两平面同时在线。
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

usage() {
  cat <<'EOF'
用法: ./deploy.sh <命令>
  ./deploy.sh init           一键初始化:清场→克隆→同步→构建→全栈→bind→聊天验证
  ./deploy.sh up             运行面拉起(gateway/runtime;首次自动克隆+同步)
  ./deploy.sh down           运行面停止
  ./deploy.sh manager up     管理面+用户面拉起(identity/manager/manager_web/user_backend/user_web)
  ./deploy.sh manager down   管理面+用户面停止
  ./deploy.sh bind           配置绑定:播种实例链(实例/模型/Agent 模板/运行时模板/授权/cluster_identity)
  ./deploy.sh verify         端到端校验:七项断言(存活/落库/并发/准入/握手/聊天/pod)
  ./deploy.sh status         全部进程状态一览
  ./deploy.sh status --watch 状态持续监视(-w 缩写;每秒刷新,Ctrl+C 退出)
EOF
}

plane="${1:-}"
action="${2:-up}"

# 克隆→同步,并加载 venv 路径与服务函数(首次运行会克隆服务仓+建五个 venv,较慢)。
# SKIP_PREP=1(预置镜像 Dockerfile.lite 默认设置):代码/venv 已在构建期固化,
# 跳过克隆/更新与同步,直接使用镜像内产物——运行期零外网依赖。
ensure_built() {
  if [[ "${SKIP_PREP:-0}" == "1" ]]; then
    if [[ ! -f "$PID_DIR/venvs.env" ]]; then
      fail "SKIP_PREP=1 但缺 $PID_DIR/venvs.env——镜像未正确预置(构建期 10-sync 未跑)"
      return 1
    fi
    info "SKIP_PREP=1:跳过克隆/更新与依赖同步,使用镜像内预置产物"
    # shellcheck source=../pids/venvs.env
    source "$PID_DIR/venvs.env"
    # shellcheck source=../lib/services.sh
    source "$ROOT/lib/services.sh"
    init_service_paths
    return 0
  fi
  bash "$ROOT/00-repos.sh" || return 1
  bash "$ROOT/10-sync.sh" || return 1
  # shellcheck source=../pids/venvs.env
  source "$PID_DIR/venvs.env"
  # shellcheck source=../lib/services.sh
  source "$ROOT/lib/services.sh"
  init_service_paths
}

case "$plane" in
  verify)
    # 端到端校验(需要全栈在线 + 已 bind):见 62-e2e.sh / tools/e2e_check.py
    [[ -f "$PID_DIR/venvs.env" ]] || { fail "缺 $PID_DIR/venvs.env——先 init 或 up+manager up+bind"; exit 1; }
    bash "$ROOT/62-e2e.sh"
    ;;

  bind)
    # 配置绑定(init 的播种段):需要两平面已在线。幂等——每次播种清掉
    # 上一轮实例并重建整条实例链(新 scope 承载最新模板参数)。
    step "配置绑定:播种实例链(实例/模型模板/Agent 模板/运行时模板/Agent 定义/授权/cluster_identity)"
    [[ -f "$PID_DIR/venvs.env" ]] || { fail "缺 $PID_DIR/venvs.env——先执行 up 与 manager up(首次会克隆服务仓+建 venv)"; exit 1; }
    bash "$ROOT/60-seed.sh" || exit 1
    jid="$(grep '^SEED_JID=' "$PID_DIR/seed.env" | cut -d= -f2)"
    cat <<EOF

绑定完成:
  已绑定实例   $jid(管理面↔运行面集群;mock 模型;user1 可聊天)
  聊天验证     bash 61-chat.sh(收到 chat.final 即打通)
  停止         ./deploy.sh down && ./deploy.sh manager down
EOF
    ;;

  init)
    # 一键初始化:空机器 → 可用状态(全栈 + 管理面绑定运行面集群 + mock 模型)。
    # 幂等:重复执行先清场再重建;播种会清掉上一轮实例并重建实例链。
    step "init 1/5:清场"
    bash "$ROOT/90-stop.sh" || true
    step "init 2/5:克隆服务仓 + 同步 venv"
    ensure_built || exit 1
    step "init 3/5:构建前端 dist"
    bash "$ROOT/01-build-web.sh" || exit 1
    step "init 4/5:拉起全栈(mock LLM + 核心四服务 + 视图 + 用户面)"
    bash "$ROOT/30-start.sh" || exit 1
    step "init 5/5:播种实例链(管理面绑定运行面集群 + mock 模型 + cluster_identity)"
    bash "$ROOT/60-seed.sh" || exit 1
    step "init 收尾:WS 全链聊天验证(有界重试:gateway 身份缓存 30s 刷新 + pod 冷启动竞态)"
    chat_ok=0
    for i in 1 2 3 4; do
      if bash "$ROOT/61-chat.sh"; then chat_ok=1; break; fi
      warn "聊天验证第 $i 次未通过(常见于 gateway 身份缓存/pod 冷启动窗口),15s 后重试"
      sleep 15
    done
    (( chat_ok )) || { fail "init 完成,但 4 次聊天验证均未通过——栈已拉起,排查 run/logs/"; exit 1; }
    cat <<EOF

init 完成,可用状态:
  管理面前端   http://127.0.0.1:$PORT_MANAGER_WEB  (登录 admin/$ADMIN_PASSWORD)
  用户面前端   http://127.0.0.1:$PORT_USER_WEB     (登录 user1/$USER1_PASSWORD)
  mock LLM     http://127.0.0.1:$PORT_MOCK_LLM
  已绑定实例   $(cat "$PID_DIR/seed.env" 2>/dev/null | grep '^SEED_JID=' | cut -d= -f2)
  停止         ./deploy.sh down && ./deploy.sh manager down
EOF
    ;;

  status)
    # 状态查询:config/env.sh 的端口 + services.sh 渲染函数 + venvs.env 的
    # python 路径(pod 段用它调 runtime /visualization/* 解析 JSON)
    [[ -f "$PID_DIR/venvs.env" ]] && source "$PID_DIR/venvs.env"
    # shellcheck source=../lib/services.sh
    source "$ROOT/lib/services.sh"
    validated_memory_provider >/dev/null || exit 1
    if [[ "${action:-}" == "--watch" || "${action:-}" == "-w" ]]; then
      status_loop
    else
      render_status
    fi
    ;;

  up|down)
    [[ "$plane" == "up" && "$action" != "up" ]] && { usage; exit 1; }
    [[ "$plane" == "down" ]] && action=down
    if [[ "$action" == "down" ]]; then
      step "停运行面(mock_llm/agent_memory/runtime/gateway)"
      [[ -f "$PID_DIR/venvs.env" ]] && source "$PID_DIR/venvs.env"
      kill_pidfile mock_llm "$PID_DIR/mock_llm.pid" "tools/mock_llm.py"
      kill_pidfile agent_memory "$PID_DIR/agent_memory.pid" "tools/agent_memory_local.py"
      kill_pidfile runtime "$PID_DIR/runtime.pid" "agent_runtime.cli"
      kill_pidfile gateway  "$PID_DIR/gateway.pid" "agent_gateway.app_gateway"
      info "运行面已停止"
      exit 0
    fi
    validated_memory_provider >/dev/null || exit 1
    step "运行面部署:克隆→同步→拉起 runtime + gateway"
    ensure_built || exit 1
    mkdir -p "$DATA_DIR/agentserver_pods" "$DATA_DIR/gateway_workspace"
    start_mock_llm && wait_mock_llm || exit 1
    start_agent_memory && wait_agent_memory || exit 1
    start_runtime
    start_gateway
    wait_runtime_ready || exit 1
    cat <<EOF

运行面已启动:
  mock LLM     http://127.0.0.1:$PORT_MOCK_LLM
  agent-memory http://127.0.0.1:$PORT_AGENT_MEMORY
  runtime      http://127.0.0.1:$PORT_RUNTIME
  gateway      http://127.0.0.1:$PORT_GATEWAY_WEB
  (聊天准入/播种要管理面在线:./deploy.sh manager up)
EOF
    ;;

  manager)
    case "$action" in
      down)
        step "停管理面+用户面(identity/manager/manager_web/user_backend/user_web)"
        [[ -f "$PID_DIR/venvs.env" ]] && source "$PID_DIR/venvs.env"
        kill_pidfile identity      "$PID_DIR/identity.pid" "identity_center.main"
        kill_pidfile manager       "$PID_DIR/manager.pid" "manager_server.main"
        kill_pidfile manager_web   "$PID_DIR/manager_web.pid" "manager_server.manager_web"
        kill_pidfile user_backend  "$PID_DIR/user_backend.pid" "enterprise_backend:create_app"
        kill_pidfile user_web      "$PID_DIR/user_web.pid" "channels.web.app_web"
        info "管理面+用户面已停止"
        ;;
      up)
        step "管理面+用户面部署:克隆→同步→构建→拉起五进程"
        ensure_built || exit 1
        bash "$ROOT/01-build-web.sh" || exit 1
        mkdir -p "$DATA_DIR/user_backend_workspace" "$DATA_DIR/user_web_workspace"
        start_identity
        start_manager
        wait_manager_core_ready || exit 1
        provision_views || exit 1
        start_user_backend
        start_user_web
        start_manager_web
        wait_userplane_ready || exit 1
        cat <<EOF

管理面+用户面已启动:
  管理面前端   http://127.0.0.1:$PORT_MANAGER_WEB  (登录 admin/$ADMIN_PASSWORD)
  用户面前端   http://127.0.0.1:$PORT_USER_WEB     (登录 user1/$USER1_PASSWORD)
  用户面后端   http://127.0.0.1:$PORT_USER_BACKEND
  identity     http://127.0.0.1:$PORT_IDENTITY
  manager      http://127.0.0.1:$PORT_MANAGER
  (数据面要跑聊天还需运行面:./deploy.sh up)
EOF
        ;;
      *)
        usage; exit 1
        ;;
    esac
    ;;

  *)
    usage
    exit 1
    ;;
esac
