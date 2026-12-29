#!/usr/bin/env bash
[ -n "${_DEPLOY_ARGS_HANDLER_SH:-}" ] && return 0
_DEPLOY_ARGS_HANDLER_SH=1

# args_handler.sh —— 命令行解析
# 解析结果写入全局：CMD(up|down)、SCOPE(""|manager)、TARGETS
# MANAGER_DEFAULTS_NS 仅 up 使用（-mn：默认运行时模板写入的目标管理面 ns）

CMD=""
SCOPE=""
TARGETS=()
TARGETS_EXPLICIT=0   # 1=命令行显式指定组件（默认目标按模式派生，显式目标按模式校验矛盾）
MANAGER_DEFAULTS_NS=""   # -mn；空=与 -n / NAMESPACE 相同

parse_args() {
  while [ $# -gt 0 ]; do
    case "$1" in
      up|down)
                 [ -z "$CMD" ] || error "命令重复: $CMD 与 $1"
                 CMD="$1";;
      manager)   [ -z "$SCOPE" ] || error "组重复: manager"
                 SCOPE=manager;;
      -n)        [ $# -ge 2 ] || error "-n 需要参数"
                 DEPLOY_VARS["NAMESPACE"]="$2"; shift;;
      -mn)       [ $# -ge 2 ] || error "-mn 需要参数"
                 MANAGER_DEFAULTS_NS="$2"; shift;;
      --render-only) DEPLOY_VARS["RENDER_ONLY"]="true";;
      -y|--yes)  ;;   # 兼容保留参数，无实际作用（卸载无需确认）
      -h|--help) usage; exit 0;;
      *)         component_managed "$1" || error "不支持的参数: $1（可用：[manager] up|down，组件名，-n，-mn，--render-only，-y，-h）"
                 in_array "$1" "${TARGETS[@]}" || TARGETS+=("$1");;   # 显式指定组件
    esac
    shift
  done

  [ -n "$CMD" ] || error "缺少命令 up|down（用法见 -h）"

  if [ -n "$MANAGER_DEFAULTS_NS" ]; then
    [ "$CMD" = up ] || error "-mn 仅用于 up（指定默认运行时模板写入的目标管理面命名空间）"
    [ "${DEPLOY_VARS["RENDER_ONLY"]}" != "true" ] \
      || error "-mn 不支持与 --render-only 同用（导入发生在正式 up 落库之后）"
    [[ "$MANAGER_DEFAULTS_NS" =~ ^[a-z0-9]([-a-z0-9]*[a-z0-9])?$ ]] \
      || error "-mn 非法（须为 DNS label：小写字母数字与 -）: $MANAGER_DEFAULTS_NS"
  fi

  # down 直接消费 conf/ 现有清单（按部署时资源名卸载），不支持重渲染：
  # 清单缺失时按 main 里的提示先 up --render-only 补齐
  [ "${DEPLOY_VARS["RENDER_ONLY"]}" = "true" ] && [ "$CMD" = down ] \
    && error "down 不支持 --render-only（卸载直接消费 conf/ 现有清单；缺失时先 up --render-only 补齐）"

  # nfs-sc 显式目标仅限 up --render-only：离线渲染无法探测节点架构，作为手动指定渲染入口
  # （正式部署/卸载一律走 nfs 统一入口，由 filter_targets_by_nfs_platform 自动解析组件集）
  if in_array nfs-sc "${TARGETS[@]}" \
    && { [ "$CMD" != up ] || [ "${DEPLOY_VARS["RENDER_ONLY"]}" != "true" ]; }; then
    error "nfs-sc 仅支持随 up --render-only 显式指定（离线渲染无法探测节点架构的手动渲染入口）；部署/卸载统一使用 nfs 目标（工具按形态/外挂 NFS/节点架构自动解析组件集）"
  fi

  # 目标组件：显式指定优先（按规范依赖序排列）；未指定则取组默认
  if [ ${#TARGETS[@]} -gt 0 ]; then
    TARGETS_EXPLICIT=1
    if [ "$CMD" = up ] && in_array web-server "${TARGETS[@]}" \
        && ! in_array secret "${TARGETS[@]}"; then
      TARGETS+=(secret)
    fi
    sort_targets
  elif [ "$SCOPE" = manager ]; then
    TARGETS=("${MANAGER_TARGETS[@]}")
  else
    TARGETS=("${UP_TARGETS[@]}")
  fi
}

usage() {
  cat <<'EOF'
用法: deploy.sh [manager] [组件...] <up|down> [-n NAMESPACE] [-mn MANAGER_NS] [--render-only] [-y]
  up                拉起产品组件（按 AGENT_RUNTIME_DEPLOY_MODE 派生，见 .env.example）:
                    off:     secret → redis → [loki → otel] → agentserver → gateway
                             （观测栈仅 OBSERVABILITY_ENABLED=true 时拉起；
                              OBSERVABILITY_IMAGE 已填时，otel 之后再拉起 observability）
                    routing: 同上 + runtime（会话粘性路由，零 K8s 权限）
                    full:    secret → redis → [loki → otel] → runtime → gateway
                             （AgentServer 由 runtime 按需创建，自动注入 Pod 操作 RBAC）
                    配置 AGENT_MEMORY_IMAGE 后，默认 up 在 runtime/agentserver 前启动 agent-memory。
                    单独部署 runtime 或 agentserver 时复用已有的 agent-memory，缺失时自动部署。
                    可单独执行 ./deploy.sh up agent-memory 和 ./deploy.sh down agent-memory，卸载保留数据卷。
                    若 MANAGER_RUNTIME_DEFAULTS_ENABLED=true（默认）且本次目标含runtime，将本次渲染的
                     conf/agentserver.json中的运行时模板写入管理面 DB
  manager up        拉起管理套件与用户面: web-server → web → identity → manager-server → manager-web
                    （依赖的 secret / redis 集群缺失时自动拉起，已有则复用
  up mariadb        只部署/渲染指定组件；可多选，如: up mariadb minio
  up web-server   单独部署用户面后端（镜像由 WEB_SERVER_IMAGE 指定）
  up web            单独部署用户面前端
                    基础服务四件套: mariadb / mysql / postgresql / minio（数据库三选一）
  up nfs            NFS 存储统一入口，实际组件集自动解析:
                    openshift / 外部 NFS / 非 amd64 节点 → nfs-sc（存储供给组件）
                    k8s amd64 内置模式   → nfs + nfs-sc（NFS server + 存储供给一次拉起）
  up nfs-sc         仅限搭配 --render-only：离线渲染无法探测节点架构时的手动渲染入口；
                    正式部署/卸载不支持，统一走 nfs 目标
  down [组件...]    卸载目标（倒序删除；共享依赖 secret/redis 仍被存活组件依赖时保留，
                    卸载后依赖方清零则自动回收）。默认 down 与 up 目标对称；
                    模式切换（routing→off）后遗留的 runtime 用 `down runtime` 清理
  -n NAMESPACE      指定 namespace（默认取 .env.custom 的 NAMESPACE）
  -mn NAMESPACE     up：默认运行时模板写入的目标管理面命名空间（省略则与 -n 相同）
  --render-only     只渲染本次目标组件的清单到 conf/，不连接集群（核对/交付 yaml 用；仅 up）
  -y                兼容保留参数，无实际作用（卸载不再需要确认）
前置条件: 基础服务已拉起（./deploy.sh up mariadb minio，见 README）
版本管理: 组件镜像名（含 amd64/arm64 架构段）统一维护在 .env.custom
示例: ./deploy.sh up && ./deploy.sh manager up
      ./deploy.sh up -n runtime-ns -mn manager-ns
      ./deploy.sh up mariadb --render-only   # 只渲染 mariadb 清单
      ./deploy.sh -n other-ns up --render-only
EOF
}
