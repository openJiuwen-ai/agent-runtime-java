#!/usr/bin/env bash
[ -n "${_DEPLOY_HANDLER_SH:-}" ] && return 0
_DEPLOY_HANDLER_SH=1

# deploy_handler.sh —— 目标解析 / 依赖预检 / 副本与镜像对齐 / 就绪与删除等待 / 部署 / 卸载

# up 目标按 ALL_COMPONENTS 规范依赖序重排（保证依赖方后于被依赖方部署）
sort_targets() {
  local -a sorted=()
  local m
  for m in "${ALL_COMPONENTS[@]}"; do
    in_array "$m" "${TARGETS[@]}" && sorted+=("$m")
  done
  TARGETS=("${sorted[@]}")
}

# 组件存在性探测：stdout 输出 http_code（200=已在集群；无探测映射或路径解析失败输出 000）。
# 探测命名空间经 component_ns：基础服务（k8s 形态）指向 default 共享实例，其余在本 ns
component_probe_code() { # $1=组件
  local probe p
  probe=$(component_probe "$1") || { echo "000"; return 0; }
  p=$(kctl_kind_path "${probe%%/*}" "$(component_ns "$1")") || { echo "000"; return 0; }
  kctl_http GET "$p/${probe#*/}" /dev/null
}

# up 依赖补全：目标组件的可自动补齐依赖（secret/redis）在集群中缺失时纳入本次部署目标；
# 集群已有则复用、不重复部署。基础服务不可自动补齐，缺失交给 preflight 报错
# 外挂 Redis（REDIS_HOST 已配置）时从部署目标剔除内置 redis：
# 默认目标 UP_TARGETS 写死了 redis，若不剔除，up 会无条件重新拉起内置实例。
# 放在 check_vars 之后调用，渲染与部署两条路径（--render-only / 完整 up）行为一致。
# 观测栈（OBSERVABILITY_ENABLED 默认 false，须在 .env.custom 显式 true 才部署）：
#   OBSERVABILITY_ENABLED=false  → 默认 up 去掉 loki/otel/observability；显式指定则报错
#   ENABLE_EXTERNAL_OTEL=true    → 不部署内置 Collector 与 Loki（界面可留）
#   ENABLE_EXTERNAL_LOKI=true    → 只去掉 Loki，Collector 导出到 LOKI_URL
#   OBSERVABILITY_IMAGE 为空     → 默认 up 跳过界面；显式 up observability 报错
# down：conf/ 有上次渲染产物则保留目标以便卸载；无清单说明上次 up 未部署，跳过，
# 避免「up 因镜像为空跳过 observability，down 却强校验 observability.yaml」死路。
filter_targets_by_observability() {
  local comp cf has_conf
  local -a kept=()
  for comp in "${TARGETS[@]}"; do
    if [ "$CMD" = up ] && [ "${DEPLOY_VARS[OBSERVABILITY_ENABLED]}" != true ]; then
      case "$comp" in
        loki|otel|observability)
          if [ "${TARGETS_EXPLICIT:-0}" = 1 ]; then
            error "OBSERVABILITY_ENABLED=false：不能部署 ${comp}。请改为 true，或从目标中移除 loki/otel/observability"
          fi
          info "OBSERVABILITY_ENABLED=false，跳过 ${comp}"
          continue
          ;;
      esac
    fi
    if [ "$CMD" = up ] && [ "${DEPLOY_VARS[ENABLE_EXTERNAL_OTEL]}" = true ]; then
      case "$comp" in
        loki|otel)
          info "ENABLE_EXTERNAL_OTEL=true，跳过内置 ${comp}"
          continue
          ;;
      esac
    fi
    if [ "$CMD" = up ] && [ "${DEPLOY_VARS[ENABLE_EXTERNAL_LOKI]}" = true ] && [ "$comp" = loki ]; then
      info "ENABLE_EXTERNAL_LOKI=true，跳过内置 loki"
      continue
    fi
    if [ "$CMD" = up ] && [ "$comp" = observability ]; then
      if [ -z "${DEPLOY_VARS[OBSERVABILITY_IMAGE]:-}" ]; then
        if [ "${TARGETS_EXPLICIT:-0}" = 1 ]; then
          error "OBSERVABILITY_IMAGE 未设置（检查 $CUSTOM_ENV_FILE）。观测界面镜像由出版本流水线构建后填入"
        fi
        info "OBSERVABILITY_IMAGE 未设置，跳过观测界面（loki / otel 仍部署）"
        continue
      fi
      [[ "${DEPLOY_VARS[OBSERVABILITY_IMAGE]}" =~ ^[A-Za-z0-9._:@/-]+$ ]] \
        || error "OBSERVABILITY_IMAGE 含非法字符（仅允许字母数字._:@/-）: ${DEPLOY_VARS[OBSERVABILITY_IMAGE]}"
    fi
    if [ "$CMD" = down ]; then
      case "$comp" in
        loki|otel|observability)
          has_conf=0
          for cf in $(component_files "$comp"); do
            case "$cf" in *.json) continue;; esac
            if [ -f "$CONF_DIR/$cf" ]; then
              has_conf=1
              break
            fi
          done
          if [ "$has_conf" = 0 ]; then
            info "conf/ 无 ${comp} 清单（上次 up 未部署），跳过卸载"
            continue
          fi
          ;;
      esac
    fi
    kept+=("$comp")
  done
  if [ ${#kept[@]} -eq 0 ]; then
    TARGETS=()
  else
    TARGETS=("${kept[@]}")
  fi
  sort_targets
}

filter_targets_by_external_mode() {
  [ "${DEPLOY_VARS["ENABLE_EXTERNAL_REDIS"]}" = "true" ] || return 0
  local comp
  local -a no_redis=()
  for comp in "${TARGETS[@]}"; do
    [ "$comp" = "redis" ] || no_redis+=("$comp")
  done
  TARGETS=("${no_redis[@]}")
}

# nfs 目标统一解析（up 与 down 对称）：nfs 为部署/卸载的唯一用户入口目标（nfs-sc 显式
# 指定仅限 up --render-only 手动渲染入口，parse_args 校验），实际组件集按部署平台自动派生：
#   openshift 形态          → nfs-sc（内置 NFS server 为 privileged + hostNetwork，
#                             openshift 默认 SCC 不放行）
#   k8s + 外部 NFS          → nfs-sc（内置 server 无需部署，供给器以外部 NFS 为数据源；
#                             按 NFS_SERVER_ADDR 配置判定，--render-only 离线渲染同样生效）
#   k8s + 内置模式（NFS_SERVER_ADDR 留空）：
#     amd64 部署节点        → nfs + nfs-sc（server 与供给链一次拉起，业务 PVC 即刻可用）
#     非 amd64 部署节点     → nfs-sc（NFS server 在 arm64 等架构上运行极不稳定；
#                             须配置外部 NFS_SERVER_ADDR 作为数据源）
#     --render-only         → 离线无法探测节点架构，目标保持原样（正式部署时再按架构自适应）
#   down 优先按 conf/ 上次部署产物对账卸载（up 部署了什么就卸载什么，不受当前环境配置
#   漂移影响）；conf/ 无 NFS 产物时回退到与 up 相同的环境判定
# 前置条件：parse_args 与 check_dependency 已完成（节点架构探测依赖 kubectl；节点识别依赖 yq）；
# 须先于 check_vars 调用，使 check_nfs_component_vars / resolve_storage_class_vars 看到解析后的目标
filter_targets_by_nfs_platform() {
  case "${CMD:-}" in
    up | down) ;;
    *) return 0 ;;
  esac
  in_array nfs "${TARGETS[@]:-}" || return 0
  local verb="启动" keep_nfs=1 need_sc=0 comp arch
  [ "$CMD" = down ] && verb="卸载"
  if [ "$CMD" = down ] && { [ -f "$CONF_DIR/nfs.yaml" ] || [ -f "$CONF_DIR/nfs-sc.yaml" ]; }; then
    # 按 conf/ 产物对账：上次部署了哪个 NFS 组件就卸哪个（清单缺失由 main 前置校验拦截）
    [ -f "$CONF_DIR/nfs.yaml" ] || keep_nfs=0
    [ -f "$CONF_DIR/nfs-sc.yaml" ] && need_sc=1
    local conf_nfs=无 conf_sc=无
    [ -f "$CONF_DIR/nfs.yaml" ] && conf_nfs=有
    [ -f "$CONF_DIR/nfs-sc.yaml" ] && conf_sc=有
    info "按 conf/ 上次部署产物卸载（nfs-server 清单: ${conf_nfs}，nfs-sc 清单: ${conf_sc}）"
  elif ! is_k8s_cluster; then
    keep_nfs=0
    need_sc=1
    info "openshift 集群，${verb} nfs-sc"
  elif [ -n "${DEPLOY_VARS["NFS_SERVER_ADDR"]:-}" ]; then
    keep_nfs=0
    need_sc=1
    info "外部 NFS（${DEPLOY_VARS["NFS_SERVER_ADDR"]}），${verb} nfs-sc"
  elif [ "${DEPLOY_VARS["RENDER_ONLY"]}" = "true" ]; then
    return 0   # k8s 内置模式离线渲染：无法探测节点架构，目标保持原样（正式部署时再自适应）
  elif [ "$CMD" = up ]; then
    fetch_current_node_name
    arch=$(kubectl get node "${DEPLOY_VARS["CURRENT_NODE_NAME"]}" \
      -o jsonpath='{.status.nodeInfo.architecture}' 2>/dev/null)
    [ -n "$arch" ] \
      || error "无法读取节点 ${DEPLOY_VARS["CURRENT_NODE_NAME"]} 架构（status.nodeInfo.architecture 为空），nfs 目标平台自适应失败"
    need_sc=1
    if [ "$arch" != amd64 ]; then
      keep_nfs=0
      info "${arch} 架构节点 k8s 集群，${verb} nfs-sc"
      warning "未配置 NFS_SERVER_ADDR：nfs-sc 数据源缺失，请先在 .env.custom 配置指向外部 NFS server"
    else
      info "amd64 架构节点 k8s 集群，${verb} nfs + nfs-sc"
    fi
  else
    # down 回退（conf/ 无 NFS 产物）：卸载不被节点识别 / 架构探测失败阻塞——
    # 失败时按 nfs + nfs-sc 双组件兜底（不存在即空操作）
    arch=$(kubectl get nodes -o json 2>/dev/null \
      | HOST="$(hostname)" yq -r '.items[] | select(.status.addresses[]? | select(.type == "Hostname") | .address == strenv(HOST)) | .status.nodeInfo.architecture' 2>/dev/null | head -1)
    need_sc=1
    if [ -z "$arch" ]; then
      warning "无法识别部署节点架构，本次卸载按 nfs + nfs-sc 双组件兜底"
    elif [ "$arch" != amd64 ]; then
      keep_nfs=0
      info "${arch} 架构节点 k8s 集群，${verb} nfs-sc"
    else
      info "amd64 架构节点 k8s 集群，${verb} nfs + nfs-sc"
    fi
  fi
  local -a adjusted=()
  for comp in "${TARGETS[@]}"; do
    [ "$comp" = nfs ] && [ "$keep_nfs" = 0 ] && comp=nfs-sc
    in_array "$comp" "${adjusted[@]}" || adjusted+=("$comp")
  done
  [ "$need_sc" = 1 ] && ! in_array nfs-sc "${adjusted[@]}" && adjusted+=("nfs-sc")
  TARGETS=("${adjusted[@]}")
  sort_targets
}

resolve_targets() {
  resolve_agent_memory_dependency
  local comp dep
  local -a extra=()
  for comp in "${TARGETS[@]}"; do
    for dep in $(component_deps "$comp"); do
      in_array "$dep" "${TARGETS[@]}" && continue          # 本次一起部署
      component_autoprovision "$dep" || continue           # 不可自动补齐的依赖走 preflight
      component_probe "$dep" >/dev/null || continue        # 无探测方式的依赖跳过
      [ "$(component_probe_code "$dep")" = 200 ] && continue          # 已存在，复用
      in_array "$dep" "${extra[@]}" || extra+=("$dep")
    done
  done
  [ ${#extra[@]} -eq 0 ] && return 0
  info "集群缺失依赖，纳入部署: ${extra[*]}"
  TARGETS=("${extra[@]}" "${TARGETS[@]}")
  sort_targets
}

# Inspect all documents before the first delete. Cluster-scoped resources in
# the RBAC and storage templates legitimately omit metadata.namespace.
manifest_namespace() {
  yq eval-all -r '[
    select(. != null) |
    select(.metadata.namespace != null or
      (.kind != "ClusterRole" and .kind != "ClusterRoleBinding" and .kind != "StorageClass")) |
    (.metadata.namespace // "<missing>")
  ] | unique | join(", ")' "$1"
}

validate_delete_manifest() {
  local actual
  actual=$(manifest_namespace "$1") || error "无法解析卸载清单 $1"
  [ "$actual" = "$2" ] || error "卸载清单 $1 的 namespace=${actual:-<empty>} 与目标 $2 不一致"
}

# Empty image preserves existing installs. On down use the original render, even
# if the image is no longer configured. Manager-only deployment is independent.
resolve_agent_memory_target() {
  if [ "${SCOPE:-}" = manager ] && ! in_array agent-memory "${TARGETS[@]}"; then return 0; fi
  local image="${DEPLOY_VARS[AGENT_MEMORY_IMAGE]}"
  if [ "$CMD" = down ]; then
    if [ "$TARGETS_EXPLICIT" = 0 ] && [ -f "$CONF_DIR/agent-memory.yaml" ]; then
      local ns
      ns=$(manifest_namespace "$CONF_DIR/agent-memory.yaml") || error "无法解析 agent-memory.yaml"
      # Only a complete manifest belonging to a different namespace may be ignored.
      if [ "$ns" = "${DEPLOY_VARS[NAMESPACE]}" ]; then
        TARGETS+=(agent-memory)
      elif [[ "$ns" =~ ^[a-z0-9]([-a-z0-9]*[a-z0-9])?$ ]]; then
        info "跳过其他命名空间的 agent-memory.yaml（namespace=${ns}）"
      else
        error "agent-memory.yaml 的命名空间缺失或不一致: $ns"
      fi
    fi
    return 0
  fi
  if [ -z "$image" ]; then
    if in_array agent-memory "${TARGETS[@]}"; then
      error "部署 agent-memory 时必须设置 AGENT_MEMORY_IMAGE"
    fi
    return 0
  fi
  [[ "$image" =~ ^[A-Za-z0-9._:@/-]+$ ]] || error "AGENT_MEMORY_IMAGE 含非法字符"
  [[ "${DEPLOY_VARS[AGENT_MEMORY_STORAGE_SIZE]}" =~ ^[1-9][0-9]*(Mi|Gi|Ti)$ ]] \
    || error "AGENT_MEMORY_STORAGE_SIZE 非法（如 4Gi）"
  if [ "$TARGETS_EXPLICIT" = 0 ]; then
    TARGETS+=(agent-memory)
  fi
}

# A partial up can reuse an existing service only with its tenant key claim.
agent_memory_installed() {
  local probe path code
  for probe in "$(component_probe agent-memory)" "Service/jiuwenswarm-agent-memory" \
      "PersistentVolumeClaim/$AGENT_MEMORY_KEY_CLAIM"; do
    path=$(kctl_kind_path "${probe%%/*}" "$KCTL_NS") || error "无法解析 $probe"
    code=$(kctl_http GET "$path/${probe#*/}" /dev/null)
    case "$code" in
      200) ;;
      404) return 1;;
      *) error "探测 $KCTL_NS/$probe 失败（HTTP $code）";;
    esac
  done
  return 0
}

resolve_agent_memory_dependency() {
  [ -n "${DEPLOY_VARS[AGENT_MEMORY_IMAGE]}" ] || return 0
  in_array agent-memory "${TARGETS[@]}" && return 0
  in_array runtime "${TARGETS[@]}" || in_array agentserver "${TARGETS[@]}" || return 0
  if [ "${DEPLOY_VARS[RENDER_ONLY]}" != true ] && agent_memory_installed; then
    info "复用 $KCTL_NS 中已有的 agent-memory"
    return 0
  fi
  TARGETS+=(agent-memory)
  sort_targets
}

# 目标按 AGENT_RUNTIME_DEPLOY_MODE 派生（管理套件除外）：
#   默认目标：up/down 对称——非 off 时均纳入 runtime，确保完整部署与完整拆除；
#            off 不含 runtime（模式切换遗留的 runtime 用显式 `down runtime` 清理）
#   显式目标：不增删；仅 up 拦截与模式矛盾的组合（down 允许显式卸载任意组件）
# 前置条件：parse_args 与 check_vars 已完成
filter_targets_by_deploy_mode() {
  local mode="${DEPLOY_VARS["AGENT_RUNTIME_DEPLOY_MODE"]}" comp
  [ "${SCOPE:-}" = manager ] && return 0
  if [ "${TARGETS_EXPLICIT}" = 0 ]; then
    if [ "$CMD" = up ]; then
      local -a adjusted=()
      for comp in "${TARGETS[@]}"; do
        case "$mode:$comp" in
          full:agentserver) continue;;   # full：AgentServer 由 runtime 按需创建，不预启动
          off:runtime)      continue;;   # off：不部署 agent-runtime
        esac
        adjusted+=("$comp")
      done
      if [ "$mode" != off ] && ! in_array runtime "${adjusted[@]}"; then
        adjusted+=("runtime")
      fi
      TARGETS=("${adjusted[@]}")
    else
      # down 与 up 对称，确保完整拆除（runtime 不删除会钉住 secret/redis 的孤儿回收）
      if [ "$mode" != off ] && ! in_array runtime "${TARGETS[@]}"; then
        TARGETS+=("runtime")
      fi
      if [ "$mode" = full ]; then
        local -a kept=()
        for comp in "${TARGETS[@]}"; do
          [ "$comp" = agentserver ] || kept+=("$comp")
        done
        TARGETS=("${kept[@]}")
      fi
    fi
    sort_targets
    return 0
  fi
  # 显式目标不增删；仅 up 拦截与模式矛盾的组合
  [ "$CMD" = up ] || return 0
  for comp in "${TARGETS[@]}"; do
    case "$mode:$comp" in
      full:agentserver)
        error "AGENT_RUNTIME_DEPLOY_MODE=full：AgentServer 由 agent-runtime 按需创建，不预启动（请从目标剔除 agentserver，或改用 off/routing）";;
      off:runtime)
        error "AGENT_RUNTIME_DEPLOY_MODE=off：不部署 agent-runtime（请从目标剔除 runtime，或改用 routing/full）";;
    esac
  done
}

# k8s 形态：业务 ns 部署基础服务放行并提示（本 ns 实例优先于 default 共享实例被消费）；
# 目标 ns 为共享 ns 时（-n default）静默。
# 仅 up 流程调用（置于 kctl_ensure_namespace 之前避免误建 ns）；down 必须放行；
# --render-only 经早退自然豁免。前置条件：KCTL_NS 已赋值、resolve_base_svc_ns 已执行
filter_targets_by_cluster_type() {
  is_k8s_cluster || return 0
  [ "$KCTL_NS" = "${DEPLOY_VARS["BASE_SVC_NS"]}" ] && return 0
  local comp banned=()
  for comp in "${TARGETS[@]}"; do
    case "$comp" in
      nfs|mariadb|mysql|postgresql|minio) banned+=("$comp");;
    esac
  done
  [ ${#banned[@]} -eq 0 ] && return 0
  warning "k8s 形态：将在 ${KCTL_NS} 部署基础服务(${banned[*]})，本 ns 实例优先于 default 共享实例被消费"
}

# nfs / nfs-sc 单例预检：nfs-server 以 hostNetwork 绑定节点 2049 端口、nfs-sc 含集群级
# 资源（ClusterRole/StorageClass）且供给器以同名 PROVISIONER_NAME 争抢 PVC 事件——
# 二者全集群仅能存活一套。全命名空间按 label 列举同名实例，目标 ns 之外已存在时拦截
# 本次部署（目标 ns 内已存在 = 幂等重部署，放行）；探测失败不拦截（fail-safe）
preflight_singleton_nfs() {
  local comp sel resp code ns_list
  for comp in nfs nfs-sc; do
    in_array "$comp" "${TARGETS[@]:-}" || continue
    case "$comp" in
      nfs)    sel="app=${DEPLOY_VARS["NFS_NAME"]}";;
      nfs-sc) sel="app=${DEPLOY_VARS["NFS_SC_DNAME"]}";;
    esac
    resp="$(kctl_tmpdir)/nfs-singleton.json"
    code=$(kctl_http GET "/apis/apps/v1/deployments?labelSelector=$sel" "$resp")
    if [ "$code" != 200 ]; then
      warning "$comp 单例预检跳过（实例列举失败 → HTTP $code），无法确认集群内是否已有实例"
      continue
    fi
    ns_list=$(NS="$KCTL_NS" yq -r \
      '[.items[] | select(.metadata.namespace != strenv(NS)) | .metadata.namespace] | unique | join(", ")' \
      "$resp" 2>/dev/null)
    [ -n "$ns_list" ] \
      && error "检测到 $comp 实例已存在于命名空间: ${ns_list}——${comp} 全集群仅能存活一套（hostNetwork 端口绑定 / 集群级 StorageClass），请勿重复部署；共享实例可直接消费（依赖组件照常部署）"
    # 目标 ns 内已存在实例：放行（幂等重部署），但规格将被本次渲染清单覆盖——
    # 若该实例并非本工具此前部署（如集群预置的共享 NFS server），提示人工核对
    local self_ns_cnt
    self_ns_cnt=$(NS="$KCTL_NS" yq -r \
      '[.items[] | select(.metadata.namespace == strenv(NS))] | length' "$resp" 2>/dev/null)
    [ "${self_ns_cnt:-0}" -gt 0 ] \
      && warning "$comp 在 ${KCTL_NS} 已存在实例：本次部署将按渲染清单更新其规格（镜像/导出/宿主机目录）；若该实例并非本工具部署，请先核对再继续"
  done
  return 0
}

# up 预检：目标组件的硬依赖必须就位——secret/redis 已由 resolve_targets 补齐，
# 此处拦截基础服务（mariadb/minio 等）缺失
preflight() {
  preflight_singleton_nfs
  local comp dep code
  local probes=()
  for comp in "${TARGETS[@]}"; do
    for dep in $(component_deps "$comp"); do
      in_array "$dep" "${TARGETS[@]}" && continue        # 本次会一起部署
      # 外挂数据库：不检查内置 DB 组件（mariadb/mysql/postgresql 依赖按 ENABLE_EXTERNAL_DB 跳过）
      [ "${DEPLOY_VARS["ENABLE_EXTERNAL_DB"]}" = "true" ] \
        && in_array "$dep" mariadb mysql postgresql \
        && continue
      # 外挂 Redis：不检查内置 Redis 组件
      [ "${DEPLOY_VARS["ENABLE_EXTERNAL_REDIS"]}" = "true" ] \
        && in_array "$dep" redis \
        && continue
      # 外部 OBS：不检查内置 MinIO 组件
      [ "${DEPLOY_VARS["ENABLE_EXTERNAL_OBS"]}" = "true" ] && in_array "$dep" minio && continue
      # 外部 NFS：不检查内置 nfs 组件
      [ "${DEPLOY_VARS["ENABLE_EXTERNAL_NFS"]}" = "true" ] && in_array "$dep" nfs && continue
      component_autoprovision "$dep" && continue         # 自动补齐依赖由 resolve_targets 兜底
      component_probe "$dep" >/dev/null || continue      # 无探测方式的依赖（如 pvc）跳过
      in_array "$dep" "${probes[@]}" && continue         # 去重
      probes+=("$dep")
    done
  done
  [ ${#probes[@]} -eq 0 ] && return 0
  info "依赖预检"
  for dep in "${probes[@]}"; do
    code=$(component_probe_code "$dep")
    case "$code" in
      200) info "$(component_ns "$dep")/$(component_probe "$dep" | awk -F/ '{print $2}') 已在集群";;
      404) error "缺依赖: $(component_ns "$dep")/$(component_probe "$dep")，$(dep_hint "$dep")";;
      *)   error "探测 $dep 异常 → HTTP $code";;
    esac
  done
}

# 输出单文件清单中的工作负载资源路径（Deployment/StatefulSet，逐行）；
# 多文档 yaml 先经 kctl_split_resources 拆分。调用方须 mapfile 收齐后遍历：
# 拆分产物在共享临时目录，下次拆分即 rm，管道直读 + 中途退出会读到被删文件
list_workload_resources() { # $1=yaml 清单（单文件）
  local res
  kctl_split_resources "$1" "$(kctl_tmpdir)" || return 0
  for res in "${KCTL_RESOURCES[@]}"; do
    kctl_resource_fields "$res"
    [ "$KCTL_KIND" = Deployment ] || [ "$KCTL_KIND" = StatefulSet ] || [ "$KCTL_KIND" = DaemonSet ] || continue
    printf '%s\n' "$res"
  done
}

# 组件 → 期望镜像（渲染后 conf 清单中工作负载第一个容器的镜像；取不到输出空串）
component_expected_images() { # $1=组件 → 空格分隔的全部期望镜像（主+sidecar，去重）
  local comp="$1" f yaml res img out=""
  local -a reslist=()
  local file_list; file_list=$(component_files "$comp") || return 0
  for f in $file_list; do
    yaml="$CONF_DIR/$f"
    [ -f "$yaml" ] || continue
    mapfile -t reslist < <(list_workload_resources "$yaml")
    for res in "${reslist[@]}"; do
      for img in $(yq -r '.spec.template.spec.containers[].image' "$res" 2>/dev/null); do
        [ "$img" = "null" ] || [ -z "$img" ] && continue
        case " $out " in *" $img "*) continue;; esac   # 去重
        out="$out $img"
      done
    done
  done
  printf '%s' "${out# }"
}

# 读取指定标签下 Pod 的 "total ready imgok"（Pod 级口径，适配多容器 Pod）：
# total=Pod 数；ready=全部容器就绪的 Pod 数；imgok=全部容器镜像都在期望集合内
# 的 Pod 数（期望集合为空格分隔多值——主容器+沙箱 sidecar 镜像不同，各自匹配）。
# 仅拉取 PodList 小响应。镜像比对取 spec.containers[].image（创建时原样保留，与渲染清单同形）；
# status.containerStatuses[].image 会被 k8s 规范化（如 redis:7-alpine →
# docker.io/library/redis:7-alpine），不可直接比对
read_pods() { # $1=label selector $2=期望镜像（空格分隔多值；空=不校验镜像）
  local sel="$1" want_img="${2:-}" resp code total ready imgok
  [ -n "${KCTL_TOKEN:-}" ] || { echo "0 0 0"; return 0; }
  resp="$(kctl_tmpdir)/pods.json"
  code=$(kctl_http GET "/api/v1/namespaces/$KCTL_NS/pods?labelSelector=$sel" "$resp")
  [ "$code" = 200 ] || { echo "0 0 0"; return 0; }
  total=$(yq '.items | length' "$resp" 2>/dev/null)
  # Pod 级就绪：有容器状态且全部容器 ready（主+sidecar 多容器 Pod 需全部就绪）
  ready=$(yq '[.items[] | select(.metadata.deletionTimestamp == null) | select((.status.containerStatuses // []) | length > 0) | select([.status.containerStatuses[].ready] | all)] | length' "$resp" 2>/dev/null)
  if [ -n "$want_img" ]; then
    # Pod 级镜像校验：Pod 的全部容器镜像都在期望集合内（期望集合空格分隔多值）
    local -a exp=($want_img)
    local json_arr="" img
    for img in "${exp[@]}"; do
      [ -n "$json_arr" ] && json_arr+=","
      json_arr+="\"$img\""
    done
    # snap 版 yq 不支持 --arg，镜像值内嵌表达式（已过 check_vars 白名单校验）
    imgok=$(yq "[.items[] | select(([.spec.containers[]?.image] | unique) - [$json_arr] | length == 0)] | length" "$resp" 2>/dev/null)
  else
    imgok=$total
  fi
  echo "${total:-0} ${ready:-0} ${imgok:-0}"
}

# 确保工作负载副本数与镜像和渲染清单一致
ensure_workload() {
  local yaml res resp code want cur img new cname p
  local tmp; tmp=$(kctl_tmpdir)
  local -a reslist=()
  for yaml in "$@"; do
    mapfile -t reslist < <(list_workload_resources "$yaml")
    for res in "${reslist[@]}"; do
      kctl_resource_fields "$res"
      p=$(kctl_kind_path "$KCTL_KIND" "$KCTL_NS") || continue
      resp="$tmp/resp"
      [ "$(kctl_http GET "$p/$KCTL_NAME" "$resp")" = 200 ] || continue
      # 期望值/现值一次读齐（resp 文件由 GET 与 PATCH 复用）
      want=$(yq '.spec.replicas' "$res")
      cur=$(yq '.spec.replicas' "$resp")
      img=$(yq -r '.spec.template.spec.containers[0].image' "$resp")
      new=$(yq -r '.spec.template.spec.containers[0].image' "$res")
      cname=$(yq -r '.spec.template.spec.containers[0].name' "$resp")
      if [ "$want" != "null" ] && [ "$cur" != "$want" ]; then
        info "${KCTL_KIND,,}/$KCTL_NAME 副本 $cur → $want（PATCH 恢复）"
        code=$(kctl_patch "$p/$KCTL_NAME" "{\"spec\":{\"replicas\":$want}}" "$resp")
        [ "$code" = 200 ] || error "PATCH scale 失败 → HTTP $code"
      fi
      if [ "$img" != "null" ] && [ -n "$img" ] && [ "$new" != "null" ] && [ -n "$new" ] && [ "$new" != "$img" ]; then
        info "${KCTL_KIND,,}/$KCTL_NAME 镜像 → $new（PATCH 触发滚动更新）"
        code=$(kctl_patch_strategic "$p/$KCTL_NAME" \
          "{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"$cname\",\"image\":\"$new\"}]}}}}" \
          "$resp")
        [ "$code" = 200 ] || error "PATCH image 失败 → HTTP $code"
      fi
    done
  done
}

# 等待组件达到就绪策略（每 10s 轮询，预算 WAIT_TIMEOUT_SECS 默认 300s）
wait_ready() { # $1=组件
  local comp="$1" label mode i iters total ready imgok want_img
  mode=$(component_wait_mode "$comp")
  if [ "$mode" = submitted ]; then
    info "$comp 已部署，Kubernetes 将在 Identity 和数据库视图可用后标记就绪"
    return 0
  fi
  if [ "$mode" = none ]; then   # 非工作负载组件（如共享 Secret），apply 成功即就绪
    success "$comp 就绪"
    return 0
  fi
  label=$(component_label "$comp")
  want_img=$(component_expected_images "$comp")
  iters=$(( ${WAIT_TIMEOUT_SECS:-300} / 10 ))
  (( iters >= 1 )) || iters=1   # 预算不足 10s 时至少轮询一次
  for ((i = 1; i <= iters; i++)); do
    read -r total ready imgok <<< "$(read_pods "$label" "$want_img")"
    if [ "$total" -gt 0 ]; then
      if [ "$mode" = "all" ] && [ "$ready" -eq "$total" ] && [ "$imgok" -eq "$total" ]; then
        success "$comp 就绪（$ready/$total）"
        return 0
      fi
      [ $((i % 3)) -eq 1 ] && info "等 Pod 就绪…（就绪 $ready/$total，期望镜像就位 $imgok/$total）"
    else
      [ $((i % 3)) -eq 1 ] && info "等 Pod 出现…"
    fi
    sleep 10
  done
  error "$comp 就绪等待超时（mode=$mode），人工检查: kubectl get pod -n $KCTL_NS -l '$label'"
}

# ---------- 部署 / 卸载 ----------

# 组件 → apply 前置动作（部署节点本机操作）：
#   nfs-server 经 nodeName 固定调度到运行部署工具的节点，导出根为该节点 hostPath；
#   模板的 DirectoryOrCreate 兜底创建的目录归 root 且默认权限，NFS 客户端按随机
#   uid 挂载写入必须 777（EE 部署同款处理），故 apply 前在本机显式创建并授权
prepare_web_tls() {
  local file="$CONF_DIR/web.yaml" hosts="${DEPLOY_VARS[WEB_TLS_HOSTS]}" route host code fingerprint
  local tmp; tmp=$(kctl_tmpdir)
  if ! is_k8s_cluster; then
    route="$(kctl_kind_path Route "$KCTL_NS")/jiuwenswarm-web"
    code=$(kctl_http GET "$route" "$tmp/web-route.json")
    if [ "$code" = 404 ]; then
      yq 'select(.kind == "Route")' "$file" > "$tmp/web-route.yaml"
      kctl_apply_resource "$tmp/web-route.yaml"
      code=$(kctl_http GET "$route" "$tmp/web-route.json")
    fi
    [ "$code" = 200 ] || error "Cannot read user Web Route (HTTP $code)"
    host=$(yq -r '.spec.host // .status.ingress[0].host // ""' "$tmp/web-route.json")
    [ -n "$host" ] || error "User Web Route has no assigned host; retry deployment after admission"
    hosts="${hosts:+$hosts,}$host"
    fingerprint=$(WEB_TLS_CLUSTER_SERVER="$KCTL_SERVER" WEB_TLS_CLUSTER_TOKEN="$KCTL_TOKEN" \
      WEB_TLS_CLUSTER_INSECURE="${DEPLOY_VARS[CLUSTER_API_INSECURE]:-true}" \
      python3 "$SCRIPT_DIR/web_tls.py" "$KCTL_NS" "$hosts" "$CONF_DIR/web-ca.crt") || error "Cannot prepare user Web TLS"
  else
    fingerprint=$(python3 "$SCRIPT_DIR/web_tls.py" "$KCTL_NS" "$hosts" "$CONF_DIR/web-ca.crt") || error "Cannot prepare user Web TLS"
  fi
  # An edge Route may already own the customer's public certificate or a path.
  # Keep these on the router and re-encrypt to the now TLS-enabled Web service.
  if ! is_k8s_cluster && jq -e '
    (.spec.path // "") != "" or
    (.spec.tls | [.certificate, .key, .caCertificate, .externalCertificate.name] | any(. != null and . != ""))
  ' "$tmp/web-route.json" >/dev/null; then
    if [ -s "$CONF_DIR/web-ca.crt" ]; then
      WEB_CA_FILE="$CONF_DIR/web-ca.crt" yq -i '(select(.kind == "Route") | .spec.tls.destinationCACertificate) =
        load_str(strenv(WEB_CA_FILE))' "$file" || error "Cannot render Web destination CA"
    elif ! jq -e '.spec.tls.destinationCACertificate | strings | length > 0' "$tmp/web-route.json" >/dev/null; then
      error "To keep the existing edge certificate or path, supply the Web issuer in jiuwenswarm-web-tls/ca.crt for re-encryption"
    fi
    yq -i '(select(.kind == "Route") | .spec.tls) |=
      (.termination = "reencrypt" | .insecureEdgeTerminationPolicy = "Redirect")' "$file" || error "Cannot render re-encrypt Route"
  fi
  WEB_TLS_DIGEST="$fingerprint" yq -i 'with(select(.kind == "Deployment"); .spec.template.metadata.annotations."jiuwenswarm.io/web-tls-sha256" = strenv(WEB_TLS_DIGEST))' "$file"
}

# Existing OpenShift resources are skipped by kctl_run apply. Merge only Web's
# listener, certificate, probe and rollout fields, preserving external resources.
reconcile_web_tls() {
  local file="$CONF_DIR/web.yaml" resp resource patch code
  resp="$(kctl_tmpdir)/web-tls-response"
  resource="$(kctl_kind_path Deployment "$KCTL_NS")/jiuwenswarm-web"
  patch=$(yq -o=json 'select(.kind == "Deployment")' "$file" | jq -ec '
    .spec.template as $pod |
    ($pod.spec.containers[] | select(.name == "web")) as $web |
    ($pod.spec.volumes // [] | map(select(.name == "web-tls")) | first) as $volume |
    ($web.volumeMounts // [] | map(select(.name == "web-tls")) | first) as $mount |
    {spec: {template: {
      metadata: {annotations: {"jiuwenswarm.io/web-tls-sha256": $pod.metadata.annotations["jiuwenswarm.io/web-tls-sha256"]}},
      spec: {
        volumes: [$volume // {name:"web-tls", "$patch":"delete"}],
        containers: [$web | {
          name, image, readinessProbe,
          ports: [.ports[] | select(.containerPort == 5173)],
          env: [.env[] | select(.name == "WEB_TLS_VERIFY" or .name == "USER_WEB_EDGE_TLS")],
          volumeMounts: [$mount // {mountPath:"/etc/nginx/web-tls", "$patch":"delete"}]
        }]
      }
    }}}') || error "Cannot render Web Deployment patch"
  code=$(kctl_patch_strategic "$resource" "$patch" "$resp")
  [ "$code" = 200 ] || error "Cannot update user Web Deployment (HTTP $code)"
  resource="$(kctl_kind_path Service "$KCTL_NS")/jiuwenswarm-web"
  patch=$(yq -o=json 'select(.kind == "Service")' "$file" | jq -ec '{spec:{ports:[.spec.ports[] | select(.port == 5173)]}}') || error "Cannot render Web Service patch"
  code=$(kctl_patch_strategic "$resource" "$patch" "$resp")
  [ "$code" = 200 ] || error "Cannot update user Web Service (HTTP $code)"
  resource="$(kctl_kind_path Route "$KCTL_NS")/jiuwenswarm-web"
  # Merge only routing fields. The router's certificate, key and external Secret belong to the customer.
  patch=$(yq -o=json 'select(.kind == "Route")' "$file" | jq -ec '
    {spec:{port:.spec.port,tls:(.spec.tls | if .termination == "reencrypt" then . else . + {destinationCACertificate:null} end)}}') || error "Cannot render Web Route patch"
  code=$(kctl_patch "$resource" "$patch" "$resp")
  [ "$code" = 200 ] || error "Cannot update user Web Route (HTTP $code)"
}

# Gateway 的用户面认证配置：经 envFrom 从 ConfigMap jiuwenswarm-gateway-envfile 和共用 Secret
# jiuwenswarm-secret-configmap 读取，运行中的 Pod 只在重启后才会读到新增的键
GATEWAY_USER_PLANE_CONFIGMAP_KEYS=(
  GATEWAY_IDENTITY_CENTER_URL GATEWAY_MANAGER_DB_TYPE GATEWAY_MANAGER_DB_HOST GATEWAY_MANAGER_DB_PORT
  GATEWAY_MANAGER_DB_NAME GATEWAY_MANAGER_DB_USER GATEWAY_MANAGER_PG_SCHEMA)

_gateway_user_plane_env_name() { # $1=kind → 对象名
  case "$1" in
    ConfigMap) echo jiuwenswarm-gateway-envfile;;
    Secret)    echo jiuwenswarm-secret-configmap;;
  esac
}

# Gateway 只在 runtime 模式（部署模式 routing / full）下读取这些配置
_gateway_uses_user_plane_env() {
  [ "$(yq -r '.data.GATEWAY_AGENT_CLIENT_MODE' "$CONF_DIR/gateway-env.configmap.yaml")" = runtime ]
}

# 集群里的对象（$2，API 返回的内容）还没有的用户面认证键 → stdout，每行一个键。
# 渲染时留空的可选变量（如 GATEWAY_MANAGER_PG_SCHEMA）整行删除，模板里没有的键不补
_gateway_user_plane_missing_keys() { # $1=kind $2=集群里的对象
  local key
  if [ "$1" = ConfigMap ]; then
    for key in "${GATEWAY_USER_PLANE_CONFIGMAP_KEYS[@]}"; do
      [ "$(yq ".data[\"$key\"]" "$CONF_DIR/gateway-env.configmap.yaml")" != null ] || continue
      [ "$(yq ".data[\"$key\"]" "$2")" = null ] || continue
      echo "$key"
    done
  elif [ "$(yq '.data.GATEWAY_MANAGER_DB_PASSWORD' "$2")" = null ]; then
    echo GATEWAY_MANAGER_DB_PASSWORD
  fi
  return 0
}

# gateway 组件 apply 之前，记录集群里的 ConfigMap / 共用 Secret 还缺哪些用户面认证键
# （GATEWAY_USER_PLANE_ENV_MISSING，以空格分隔的“kind 键”）。对象不存在即首次部署，不算缺
gateway_user_plane_env_snapshot() {
  local kind live
  GATEWAY_USER_PLANE_ENV_MISSING=
  _gateway_uses_user_plane_env || return 0
  for kind in ConfigMap Secret; do
    live="$(kctl_tmpdir)/gateway-user-plane-$kind-before"
    [ "$(kctl_http GET "$(kctl_kind_path "$kind" "$KCTL_NS")/$(_gateway_user_plane_env_name "$kind")" "$live")" = 200 ] || continue
    GATEWAY_USER_PLANE_ENV_MISSING="${GATEWAY_USER_PLANE_ENV_MISSING:+$GATEWAY_USER_PLANE_ENV_MISSING }$(
      _gateway_user_plane_missing_keys "$kind" "$live" | sed "s/^/$kind /" | tr '\n' ' ')"
  done
}

# 给一个对象补上缺失键的 merge patch（$2=缺失键）；没有缺失键时输出为空
_gateway_user_plane_env_patch() { # $1=kind $2=缺失键 $3=集群里的对象
  local key value patch="" sep=""
  for key in $2; do
    if [ "$1" = ConfigMap ]; then
      value=$(yq -r ".data[\"$key\"]" "$CONF_DIR/gateway-env.configmap.yaml")
    else
      # 与 user-backend 共用同一个只读账号：密码沿用集群里现有的 WEB_SERVER_DB_PASSWORD
      value=$(yq -r '.data.WEB_SERVER_DB_PASSWORD // ""' "$3")
      [ -n "$value" ] || value=$(printf '%s' "${DEPLOY_VARS[WEB_SERVER_DB_PASSWORD]}" | base64 -w0)
    fi
    # 取不到值时不写空值：留空会让 Gateway 把这一项当成缺少配置。
    # 本函数的输出是 patch 的内容，提示必须写到标准错误
    [ -n "$value" ] || { warning "取不到 $key 的值，跳过" >&2; continue; }
    patch="$patch$sep\"$key\":$(GATEWAY_ENV_VALUE="$value" yq -o=json -I=0 -n 'strenv(GATEWAY_ENV_VALUE)')"
    sep=,
  done
  [ -n "$patch" ] && printf '{"data":{%s}}' "$patch"
  return 0
}

# 存量集群拿不到模板里新增的键：openshift 形态的 apply 对已存在的对象直接跳过（kctl_apply_resource）；
# k8s 形态的 apply 只更新本次目标组件的清单，单独执行 up gateway 时共用的 Secret 不会被重新 apply。
# 两种形态都在这里只补本功能新增且缺失的键，已有的键不改动。Pod 不会重新读取 envFrom，所以本次运行
# 补齐了配置时滚动重启一次 Gateway。写法与 reconcile_link_mtls / reconcile_web_tls 一致
reconcile_gateway_user_plane_env() {
  local kind name path live keys patch code
  _gateway_uses_user_plane_env || return 0
  for kind in ConfigMap Secret; do
    name=$(_gateway_user_plane_env_name "$kind")
    path="$(kctl_kind_path "$kind" "$KCTL_NS")/$name"
    live="$(kctl_tmpdir)/gateway-user-plane-$kind-live"
    code=$(kctl_http GET "$path" "$live")
    case "$code" in
      200) ;;
      404) continue;;   # 对象不存在，没有可补的内容
      *)   error "读取 $kind/$name 失败 → HTTP $code（补齐 Gateway 用户面认证配置）";;
    esac
    keys=$(_gateway_user_plane_missing_keys "$kind" "$live" | tr '\n' ' '); keys=${keys% }
    [ -n "$keys" ] || continue
    patch=$(_gateway_user_plane_env_patch "$kind" "$keys" "$live")
    code=$(kctl_patch "$path" "$patch" "$(kctl_tmpdir)/gateway-user-plane-$kind-patch-response")
    [ "$code" = 200 ] || error "向 $kind/$name 补充 Gateway 用户面认证配置失败 → HTTP $code"
    success "$kind/$name 补充用户面认证配置: $keys"
  done
  [ -n "${GATEWAY_USER_PLANE_ENV_MISSING:-}" ] || return 0
  path="$(kctl_kind_path Deployment "$KCTL_NS")/jiuwenswarm-gateway"
  patch="{\"spec\":{\"template\":{\"metadata\":{\"annotations\":{\"kubectl.kubernetes.io/restartedAt\":\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}}}}}"
  code=$(kctl_patch_strategic "$path" "$patch" "$(kctl_tmpdir)/gateway-restart-response")
  [ "$code" = 200 ] || error "重启 Gateway 失败 → HTTP $code（加载用户面认证配置）"
  info "deployment/jiuwenswarm-gateway 用户面认证配置本次补齐: ${GATEWAY_USER_PLANE_ENV_MISSING% }（PATCH 触发滚动更新）"
}

# 专用 SA 不会自动继承 default 的镜像拉取凭据；从同 ns default SA 复制 imagePullSecrets。
sync_manager_server_sa_pull_secrets() {
  local sa_name="${1:-jiuwenswarm-manager-server-sa}"
  local def_path sa_path resp code secrets
  def_path="$(kctl_kind_path ServiceAccount "$KCTL_NS")/default"
  sa_path="$(kctl_kind_path ServiceAccount "$KCTL_NS")/$sa_name"
  resp="$(kctl_tmpdir)/default-sa-pull.json"
  code=$(kctl_http GET "$def_path" "$resp")
  [ "$code" = 200 ] || return 0
  secrets=$(yq -o=json -I=0 '.imagePullSecrets // []' "$resp" 2>/dev/null) || secrets="[]"
  [ "$secrets" = "[]" ] || [ -n "$secrets" ] || return 0
  code=$(kctl_patch "$sa_path" "{\"imagePullSecrets\":$secrets}" "$(kctl_tmpdir)/manager-sa-pull-response")
  [ "$code" = 200 ] || info "manager-server SA imagePullSecrets 同步跳过 (HTTP $code)"
}

component_prepare() { # $1=组件
  case "$1" in
    gateway) link_mtls_prepare; gateway_user_plane_env_snapshot;;
    runtime|web-server) link_mtls_prepare;;
    manager-server) link_mtls_prepare;;
    web) if [ "${DEPLOY_VARS[WEB_TLS_VERIFY]}" = true ]; then prepare_web_tls; fi;;
    nfs)  local p="${DEPLOY_VARS["NFS_HOST_PATH"]}"
          mkdir -p "$p" || error "NFS 导出根目录创建失败: $p（检查部署节点本地权限）"
          chmod -R 777 "$p" || error "NFS 导出根目录授权失败: $p（须 777 供随机 uid 客户端写入）";;
  esac
}

deploy_component() { # $1=组件 $2=序号 $3=总数
  local comp="$1" idx="$2" n="$3" f file_list
  file_list=$(component_files "$comp") || error "未知组件: $comp"
  local paths=()
  for f in $file_list; do
    [ -f "$CONF_DIR/$f" ] || error "$comp 缺少清单: $CONF_DIR/$f"
    case "$f" in
      *.yaml) paths+=("$CONF_DIR/$f");;   # 非 K8s 清单（agentserver.json）只渲染不 apply
    esac
  done
  info "[$idx/$n] ${comp}（yaml: ${file_list}）"
  _CURRENT_COMPONENT="$comp"
  progress_json component component="$comp" index="$idx" total="$n" state=start
  # 集群操作按组件实际所在 ns 定位（nfs 等共享实例内嵌 namespace ≠ -n 场景）；
  # 其余组件 component_ns 恒等于 KCTL_NS，覆写为无感
  local saved_ns="$KCTL_NS"
  KCTL_NS="$(component_ns "$comp")"
  component_prepare "$comp"
  kctl_run apply "${paths[@]}"
  if ! is_k8s_cluster; then
    reconcile_link_mtls "$comp"
    case "$comp" in
      web) reconcile_web_tls;;
    esac
  fi
  case "$comp" in
    gateway) reconcile_gateway_user_plane_env;;
    manager-server) sync_manager_server_sa_pull_secrets;;
  esac
  ensure_workload "${paths[@]}"
  wait_ready "$comp"
  KCTL_NS="$saved_ns"
  progress_json component component="$comp" index="$idx" total="$n" state=ok
  _CURRENT_COMPONENT=""
}

# 组件是否仍被集群中存活的组件依赖——本次卸载目标中的不算（会一并删除）。
# 典型场景：secret / redis 被 gateway（产品组）与 manager-server（管理组）共享，
# 任一依赖方还在集群就不能删
# 探测语义（fail-safe）：仅 404 视为确认不存在；200 与其余状态码（含探测失败 000、
# 401/403 等无法排除存活的情况）一律保守视为存活
has_alive_dependents() { # $1=组件 → 0=有依赖方存活
  local comp="$1" other comp_ns
  comp_ns=$(component_ns "$comp")
  local -a dependents=()
  for other in "${ALL_COMPONENTS[@]}"; do
    in_array "$other" "${TARGETS[@]}" && continue
    in_array "$comp" $(component_deps "$other") || continue
    # 同 ns 限定仅适用于本 ns 自有实例（secret/redis）；基础服务消费顺序为本 ns →
    # default，跨 ns 依赖方同样构成存活依赖；nfs 为跨 ns 共享挂载源，同等豁免
    if ! in_array "$comp" mariadb mysql postgresql minio nfs; then
      [ "$(component_ns "$other")" = "$comp_ns" ] || continue
    fi
    dependents+=("$other")
  done
  [ ${#dependents[@]} -eq 0 ] && return 1
  for other in "${dependents[@]}"; do
    case "$(component_probe_code "$other")" in
      404) continue;;
      *)   return 0;;
    esac
  done
  return 1
}

# 等待组件的 Pod 全部删除——DELETE 是异步的（Terminating/宽限期），删完请求返回不代表 Pod 消失。
# 无 Pod 的组件（如 secret）label 为空直接返回；预算 WAIT_TIMEOUT_SECS 默认 300s，5s 轮询
wait_deleted() { # $1=组件
  local comp="$1" label i iters total
  label=$(component_label "$comp")
  [ -n "$label" ] || return 0
  iters=$(( ${WAIT_TIMEOUT_SECS:-300} / 5 ))
  (( iters >= 1 )) || iters=1
  for ((i = 1; i <= iters; i++)); do
    read -r total _ <<< "$(read_pods "$label" "")"
    if [ "${total:-0}" -eq 0 ]; then
      info "$comp Pod 已删除"
      return 0
    fi
    [ $((i % 3)) -eq 1 ] && info "等 Pod 删除…（残留 $total）"
    sleep 5
  done
  error "$comp Pod 删除等待超时，人工检查: kubectl get pod -n $KCTL_NS -l '$label'"
}

delete_component() { # $1=组件 $2=序号 $3=总数
  local comp="$1" idx="$2" n="$3" f file_list
  file_list=$(component_files "$comp") || error "未知组件: $comp"
  local paths=()
  for f in $file_list; do
    case "$f" in
      *.yaml) [ -f "$CONF_DIR/$f" ] && paths+=("$CONF_DIR/$f");;   # 缺清单跳过（卸载容错）；非 K8s 清单跳过
    esac
  done
  info "[$idx/$n] ${comp}（yaml: ${file_list}）"
  _CURRENT_COMPONENT="$comp"
  progress_json component component="$comp" index="$idx" total="$n" state=start
  # 删除等待与部署同理按组件实际所在 ns 定位（清单内嵌 namespace 与 -n 解耦）
  local saved_ns="$KCTL_NS"
  KCTL_NS="$(component_ns "$comp")"
  if has_alive_dependents "$comp"; then
    warning "$comp 仍被集群中存活组件依赖，跳过删除"
    progress_json component component="$comp" index="$idx" total="$n" state=ok message="skipped"
    _CURRENT_COMPONENT=""
    KCTL_NS="$saved_ns"
    return 0
  fi
  kctl_run delete "${paths[@]}"
  DOWN_DELETED_ANY=1
  component_teardown "$comp"
  wait_deleted "$comp"
  KCTL_NS="$saved_ns"
  progress_json component component="$comp" index="$idx" total="$n" state=ok
  _CURRENT_COMPONENT=""
}

# ---------- down 后置清理：回收 up 时创建但不占用 conf/ 清单的资源 ----------
# 这些资源由组件的 prepare/ensure 阶段直建（kubectl/REST 直连，见 component_prepare
# 与 ensure_manager_deploy_credentials），不在 component_files 卸载清单内，down 主流程
# 按清单对账删不到；随所属组件在 component_teardown 兜底回收。
# 全部 best-effort：单资源回收失败仅告警，不中断卸载主流程

# web：prepare_web_tls 经 web_tls.py 直建的 TLS 资源（叶子/CA Secret）。
# 客户自备证书（无 deploy 属主注解）保留；其余按名回收（ignore-not-found 幂等）
teardown_web_tls() {
  if ! is_k8s_cluster; then
    WEB_TLS_CLUSTER_SERVER="$KCTL_SERVER" WEB_TLS_CLUSTER_TOKEN="$KCTL_TOKEN" \
      WEB_TLS_CLUSTER_INSECURE="${DEPLOY_VARS[CLUSTER_API_INSECURE]:-true}" \
      python3 "$SCRIPT_DIR/web_tls.py" "$KCTL_NS" --delete
  else
    python3 "$SCRIPT_DIR/web_tls.py" "$KCTL_NS" --delete
  fi || warning "Web TLS 资源回收失败（保留现场，人工检查: kubectl -n $KCTL_NS get secret -o name | grep -E 'web-(tls|dev-ca)'）"
}

# manager-server：
# - 部署凭证 Secret（k8s: MANAGER_DEPLOY_KUBECONFIG_SECRET / openshift: token Secret）：
#   仅回收带 auto-created 注解的（本工具自动创建）；手工预建的保留
teardown_manager_server() {
  local resp secret code
  resp="$(kctl_tmpdir)/teardown-manager-server"
  if is_k8s_cluster; then
    secret="${DEPLOY_VARS["MANAGER_DEPLOY_KUBECONFIG_SECRET"]}"
  else
    secret="${DEPLOY_VARS["MANAGER_DEPLOY_TOKEN_SECRET"]:-manager-deploy-token}"
  fi
  [ -n "$secret" ] || return 0
  code=$(kctl_http GET "/api/v1/namespaces/$KCTL_NS/secrets/$secret" "$resp")
  case "$code" in
    200) ;;
    404) return 0;;
    *)   warning "部署凭证 Secret $secret 探测失败（HTTP $code），跳过回收"; return 0;;
  esac
  if [ "$(yq -r '.metadata.annotations."jiuwenswarm.io/auto-created" // ""' "$resp" 2>/dev/null)" = "deploy" ]; then
    kctl_delete_named Secret "$KCTL_NS" "$secret" "$resp" \
      || warning "secret/$secret 回收失败（人工检查: kubectl -n $KCTL_NS get secret $secret）"
  else
    info "secret/$secret 缺 auto-created 注解（非本工具自动创建），保留"
  fi
}

# link mTLS：link_mtls_prepare 直建的证书材料 Secret（enforce 模式）按角色随组件回收；
# agentserver 材料由 runtime 与沙箱 Pod 共用，随 runtime 一并回收。不判当前 mTLS 模式：
# off 模式下资源本就不存在（404 幂等），up→down 间配置漂移也能兜底
teardown_link_mtls() { # $1=组件
  local -a roles=()
  case "$1" in
    gateway)        roles=(gateway);;
    runtime)        roles=(runtime agentserver);;
    manager-server) roles=(manager);;
    web-server)     roles=(web-server);;
    *) return 0;;
  esac
  local role resp
  resp="$(kctl_tmpdir)/teardown-link-mtls"
  for role in "${roles[@]}"; do
    kctl_delete_named Secret "$KCTL_NS" "jiuwenswarm-link-$role" "$resp" \
      || warning "secret/jiuwenswarm-link-$role 回收失败（人工检查: kubectl -n $KCTL_NS get secret jiuwenswarm-link-$role）"
  done
}

# 组件 → 卸载后置清理（delete_component 在清单删除后调用；调用方已将 KCTL_NS
# 置为组件实际 ns）
component_teardown() { # $1=组件
  case "$1" in
    web)            teardown_web_tls;;
    gateway)        teardown_link_mtls "$1";;
    runtime)        teardown_link_mtls "$1";;
    manager-server) teardown_manager_server; teardown_link_mtls "$1";;
    web-server)     teardown_link_mtls "$1";;
  esac
}

# down 末尾回收孤儿共享依赖（secret/redis）：已无存活依赖方时自动卸载；
# mariadb/minio 等基础服务带数据卷，不自动回收，仍需显式 down
# 判定口径与 has_alive_dependents 一致（fail-safe）：仅 404 算确认不存在，
# 探测失败/权限等未知状态按存活处理并跳过回收
# 本次卸载未实际删除任何组件（全部被保护跳过）时依赖状态无变化，静默跳过扫描
gc_orphan_shared_deps() {
  [ "${DOWN_DELETED_ANY:-0}" = 1 ] || return 0
  local -a orphans=()
  local dep other orphan
  for dep in secret redis; do
    # 外挂 Redis：内置组件不参与回收
    if [ "$dep" = redis ] && [ "${DEPLOY_VARS["ENABLE_EXTERNAL_REDIS"]}" = "true" ]; then
      continue
    fi
    component_autoprovision "$dep" || continue
    component_probe "$dep" >/dev/null 2>&1 || continue
    case "$(component_probe_code "$dep")" in
      200)  ;;
      404)  continue;;   # 集群中不存在，无需回收
      *)    warning "$dep 探测失败（无法确认存活状态），跳过回收"; continue;;
    esac
    orphan=1
    for other in "${ALL_COMPONENTS[@]}"; do
      [ "$other" = "$dep" ] && continue
      in_array "$dep" $(component_deps "$other") || continue
      # 跨命名空间不构成对象级依赖（同 has_alive_dependents：共享 ns 基础服务
      # 不钉住本 ns 的 Secret/Redis）
      [ "$(component_ns "$other")" = "$(component_ns "$dep")" ] || continue
      case "$(component_probe_code "$other")" in
        404) continue;;   # 该依赖方确认不存在，检查下一个
        200) info "$dep 仍被存活组件 $other 依赖，保留"; orphan=0; break;;
        *)   warning "$dep 的依赖方 $other 探测失败（无法确认存活状态），跳过回收"; orphan=0; break;;
      esac
    done
    [ "$orphan" = 1 ] && orphans+=("$dep")
  done
  [ ${#orphans[@]} -eq 0 ] && return 0
  info "回收孤儿共享依赖: ${orphans[*]}"
  # 孤儿不在本次 TARGETS 内，主流程未渲染其清单；重渲染保证文件存在且与当前 namespace 一致
  # （陈旧 conf 可能残留其他 namespace 的同名资源，直接按文件删除会误删）
  local i=1 f files
  resolve_db_vars   # 孤儿清单直连渲染，不经过 render_templates，先派生 DB_* 变量
  KCTL_IGNORE_NOT_FOUND=1
  for dep in "${orphans[@]}"; do
    files=$(render_component_files "$dep") || error "回收 $dep 前渲染清单失败"
    for f in $files; do
      validate_delete_manifest "$CONF_DIR/$f" "$KCTL_NS"
    done
    delete_component "$dep" "$i" "${#orphans[@]}"
    i=$((i + 1))
  done
  unset KCTL_IGNORE_NOT_FOUND
  return 0
}

run_phase() { # $1=apply|delete $2=标题 其余=组件（已按依赖序排好）
  local verb="$1" title="$2"; shift 2
  local comp i=0 n=$#
  for comp in "$@"; do
    i=$((i + 1))
    case "$verb" in
      apply)  deploy_component "$comp" "$i" "$n";;
      delete) delete_component "$comp" "$i" "$n";;
    esac
  done
  success "${title}完成"
}
