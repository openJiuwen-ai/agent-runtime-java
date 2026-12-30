#!/usr/bin/env bash
[ -n "${_DEPLOY_COMPONENT_HANDLER_SH:-}" ] && return 0
_DEPLOY_COMPONENT_HANDLER_SH=1

# component_handler.sh —— 组件映射表（组件 → 清单/标签/依赖/探测）

# 组件是否可由本脚本部署（清单唯一来源：global_vars.sh 的 ALL_COMPONENTS；
# 本文件其余 case 表为组件属性映射，新增组件仍需逐表补充）
component_managed() {
  in_array "$1" "${ALL_COMPONENTS[@]}"
}

# 组件缺失时是否由 resolve_targets 自动补齐（仅轻量共享依赖；
# 基础服务较重——PVC/建库初始化，缺失走 preflight 报错由人工决策；
# redis 以外挂模式（ENABLE_EXTERNAL_REDIS）为判据：外挂不自动补齐/不参与回收，
# 内置模式 REDIS_HOST 虽由 resolve_redis_vars 派生为非空，仍视为可自动补齐）
component_autoprovision() {
  case "$1" in
    secret) return 0;;
    redis)  [ "${DEPLOY_VARS["ENABLE_EXTERNAL_REDIS"]}" != "true" ] && return 0;;
    *) return 1;;
  esac
}

# 组件 → conf/ 下 yaml 清单（依赖序：envfile/secret 在前，PVC 次之，工作负载最后）
component_files() {
  case "$1" in
    nfs)            echo "nfs.yaml";;
    nfs-sc)         echo "nfs-sc.yaml";;
    mariadb)        echo "mariadb.yaml";;
    mysql)          echo "mysql.yaml";;
    postgresql)     echo "postgresql.yaml";;
    minio)          echo "minio.yaml";;
    secret)         echo "configmap-secret.yaml";;
    agent-memory)   echo "agent-memory.yaml";;
    redis)          echo "redis.yaml";;
    loki)           echo "loki.yaml";;
    otel)           echo "otel.yaml";;
    observability)  echo "observability.yaml";;
    runtime)        if [ "${DEPLOY_VARS["AGENT_RUNTIME_DEPLOY_MODE"]}" = full ]; then
                      # full：AgentServer 由 runtime 按需创建——预创建其 env ConfigMap 与
                      # 工作区存储（openshift 形态与 k8s+sc 模式为 PVC；k8s+nfs 模式走
                      # NFS 直连，卷在 agentserver.json 内由 apply_nfs_direct_mounts 改写），
                      # 并渲染 config_sync 载荷（manager-web 导入运行时模板用，无沙箱容器）
                      if nfs_direct_mode; then
                        echo "agentserver-env.configmap.yaml runtime.yaml agentserver.json"
                      else
                        echo "agentserver-env.configmap.yaml swarm-pvc.yaml runtime.yaml agentserver.json"
                      fi
                    else
                      # routing：预启动 AgentServer（StatefulSet）+ config_sync 载荷
                      # （scope/模板契约 + 预建 Pod 注册的模板来源）
                      echo "runtime.yaml agentserver.json"
                    fi;;
    agentserver)    if nfs_direct_mode; then
                      echo "agentserver-env.configmap.yaml agentserver.yaml"
                    else
                      echo "agentserver-env.configmap.yaml swarm-pvc.yaml agentserver.yaml"
                    fi;;
    gateway)        if nfs_direct_mode; then
                      echo "gateway-env.configmap.yaml gateway.yaml"
                    else
                      echo "gateway-env.configmap.yaml gateway-pvc.yaml gateway.yaml"
                    fi;;
    web-server)   echo "web-server.yaml";;
    web)            echo "web.yaml";;
    identity)       echo "identity.yaml";;
    manager-server) echo "manager-server.yaml";;
    manager-web)    echo "manager-web.yaml";;
    *)              return 1;;
  esac
}

# 组件 → Pod 就绪探测标签
component_label() {
  case "$1" in
    nfs)            echo "app=${DEPLOY_VARS["NFS_NAME"]}";;
    nfs-sc)         echo "app=${DEPLOY_VARS["NFS_SC_DNAME"]}";;
    mariadb)        echo "app=mariadb";;
    mysql)          echo "app=mysql";;
    postgresql)     echo "app=postgresql";;
    minio)          echo "app=minio";;
    agent-memory)   echo "app=jiuwenswarm-agent-memory";;
    redis)          echo "app=jiuwenswarm-redis";;
    loki)           echo "app=${DEPLOY_VARS["LOKI_NAME"]}";;
    otel)           echo "app=${DEPLOY_VARS["OTEL_NAME"]}";;
    observability)  echo "app=${DEPLOY_VARS["OBSERVABILITY_NAME"]}";;
    runtime)        echo "app=jiuwenswarm-agent-runtime";;
    agentserver)    echo "app=jiuwenswarm-agentserver";;
    gateway)        echo "app=jiuwenswarm-gateway";;
    web-server)   echo "app=jiuwenswarm-web-server";;
    web)            echo "app=jiuwenswarm-web";;
    identity)       echo "app=jiuwenswarm-identity";;
    manager-server) echo "app=jiuwenswarm-manager-server";;
    manager-web)    echo "app=jiuwenswarm-manager-web";;
  esac
}

# web-server 提交后由 Kubernetes 探测就绪，Identity 可随 manager 稍后启动。
component_wait_mode() {
  case "$1" in
    secret) echo "none";;
    web-server) echo "submitted";;
    *) echo "all";;
  esac
}

# k8s 形态存储挂载模式判定：nfs=数据卷直连挂载；sc=PVC+StorageClass 动态供给（默认）
nfs_direct_mode() {
  is_k8s_cluster && [ "${DEPLOY_VARS["MOUNT_TYPE"]:-sc}" = nfs ]
}

# nfs 组件依赖声明（仅 nfs 直连模式）：mariadb/mysql/postgresql/minio/agentserver 数据卷
# 直连挂载 NFS（redis 纯缓存不挂卷）；sc 模式与 openshift 形态走 PVC，不依赖 nfs 组件
component_nfs_dep() {
  nfs_direct_mode && [ "${DEPLOY_VARS["ENABLE_EXTERNAL_NFS"]}" != "true" ] && echo "nfs"
}

# 组件 → 运行期硬依赖（up 预检：前置组件不在本次目标里就必须已在集群）
component_deps() {
  case "$1" in
    nfs)            echo "";;
    mariadb)        echo "secret $(component_nfs_dep)";;
    mysql)          echo "secret $(component_nfs_dep)";;
    postgresql)     echo "secret $(component_nfs_dep)";;
    minio)          echo "secret $(component_nfs_dep)";;
    agentserver)    echo "secret ${DEPLOY_VARS["DB_TYPE"]} minio $(component_nfs_dep)";;
    gateway)        if [ "${DEPLOY_VARS["AGENT_RUNTIME_DEPLOY_MODE"]}" = full ]; then
                      echo "secret ${DEPLOY_VARS["DB_TYPE"]} redis minio $(component_nfs_dep)"
                    else
                      echo "secret ${DEPLOY_VARS["DB_TYPE"]} redis minio agentserver $(component_nfs_dep)"
                    fi;;
    web)            echo "secret minio";;
    web-server)   echo "secret ${DEPLOY_VARS["DB_TYPE"]}";;
    identity)       echo "secret ${DEPLOY_VARS["DB_TYPE"]}";;
    manager-server) echo "secret ${DEPLOY_VARS["DB_TYPE"]} redis";;
    runtime)        echo "secret ${DEPLOY_VARS["DB_TYPE"]} redis";;
    otel)           if [ "${DEPLOY_VARS["ENABLE_EXTERNAL_LOKI"]}" = true ]; then
                      echo ""
                    else
                      echo "loki"
                    fi;;
    observability)  if [ "${DEPLOY_VARS["ENABLE_EXTERNAL_LOKI"]}" = true ] || [ "${DEPLOY_VARS["ENABLE_EXTERNAL_OTEL"]}" = true ]; then
                      echo ""
                    else
                      echo "loki"
                    fi;;
  esac
}

# 组件 → 存在性探测所在命名空间：
#   nfs 与基础服务（mariadb/mysql/postgresql/minio）同规则：
#     本次部署目标内 → KCTL_NS（实例将由本次部署落到本 ns，跳过探测）
#     否则按内置实例定位：本 ns → default，均未命中兜底 BASE_SVC_NS；
#     探测结果缓存 _SVC_NS_<svc>，进程内只探测一次
#   其余组件 → 本命名空间（KCTL_NS）
component_ns() {
  case "$1" in
    nfs|nfs-sc|mariadb|mysql|postgresql|minio)
      if in_array "$1" "${TARGETS[@]:-}"; then
        echo "$KCTL_NS"
        return 0
      fi
      local cache_key="_SVC_NS_$1" ns
      ns="${DEPLOY_VARS[$cache_key]:-}"
      if [ -z "$ns" ]; then
        ns=$(_resolve_builtin_svc_ns "$1")
        DEPLOY_VARS[$cache_key]="$ns"
      fi
      echo "$ns";;
    *)                              echo "$KCTL_NS";;
  esac
}

# 内置基础服务实例定位：本 ns 命中优先，其次 default 共享实例；均未命中输出
# BASE_SVC_NS（部署预期位置：k8s=default / openshift=本 ns）。
# 探测对象取 component_probe（kind/name：基础服务为 StatefulSet/<svc>，nfs 为
# Deployment/<NFS_NAME>）。探测需集群通道（kctl_check_vars 之后可用）；
# 探测失败视同未命中，走兜底
_resolve_builtin_svc_ns() { # $1=svc（nfs|mariadb|mysql|postgresql|minio）→ stdout: ns
  local svc="$1" p code probe
  probe=$(component_probe "$svc") || { echo "${DEPLOY_VARS["BASE_SVC_NS"]}"; return 0; }
  if ! p=$(kctl_kind_path "${probe%%/*}" "$KCTL_NS"); then
    echo "${DEPLOY_VARS["BASE_SVC_NS"]}"
    return 0
  fi
  code=$(kctl_http GET "$p/${probe#*/}" /dev/null)
  if [ "$code" = 200 ]; then
    echo "$KCTL_NS"
    return 0
  fi
  if [ "$KCTL_NS" != "default" ]; then
    p=$(kctl_kind_path "${probe%%/*}" "default")
    code=$(kctl_http GET "$p/${probe#*/}" /dev/null)
    if [ "$code" = 200 ]; then
      echo "default"
      return 0
    fi
  fi
  echo "${DEPLOY_VARS["BASE_SVC_NS"]}"
}

# 组件 → 存在性探测用的 kind/name（依赖预检与卸载存活检查共用，须覆盖全部组件）。
# kind 与本工具模板一致：基础服务均为 StatefulSet（minio 模板已从 Deployment 改造），
# agentserver 为 StatefulSet（稳定 DNS + 每 Pod workspace 隔离）；
# redis/gateway/web 等其余产品组件为 Deployment；k8s 形态共享实例（default）亦为同款形态
component_probe() {
  case "$1" in
    secret)         echo "Secret/jiuwenswarm-secret-configmap";;
    nfs)            echo "Deployment/${DEPLOY_VARS["NFS_NAME"]}";;
    nfs-sc)         echo "Deployment/${DEPLOY_VARS["NFS_SC_DNAME"]}";;
    mariadb)        echo "StatefulSet/mariadb";;
    mysql)          echo "StatefulSet/mysql";;
    postgresql)     echo "StatefulSet/postgresql";;
    minio)          echo "StatefulSet/minio";;
    agent-memory)   echo "StatefulSet/jiuwenswarm-agent-memory";;
    redis)          echo "Deployment/jiuwenswarm-redis";;
    loki)           echo "StatefulSet/${DEPLOY_VARS["LOKI_NAME"]}";;
    otel)           echo "DaemonSet/${DEPLOY_VARS["OTEL_NAME"]}";;
    observability)  echo "Deployment/${DEPLOY_VARS["OBSERVABILITY_NAME"]}";;
    runtime)        echo "Deployment/jiuwenswarm-agent-runtime";;
    agentserver)    echo "StatefulSet/jiuwenswarm-agentserver";;
    gateway)        echo "Deployment/jiuwenswarm-gateway";;
    web-server)   echo "Deployment/jiuwenswarm-web-server";;
    web)            echo "Deployment/jiuwenswarm-web";;
    identity)       echo "Deployment/jiuwenswarm-identity";;
    manager-server) echo "Deployment/jiuwenswarm-manager-server";;
    manager-web)    echo "Deployment/jiuwenswarm-manager-web";;
    *)              return 1;;
  esac
}

# 缺依赖时的操作提示
dep_hint() {
  case "$1" in
    secret) echo "随 ./deploy.sh up 自动拉起（各组件共用的配置 Secret）";;
    redis)  echo "随 ./deploy.sh up 自动拉起";;
    nfs)    echo "内置实例消费顺序: 本 ns → default；缺失可在本 ns 执行 ./deploy.sh up nfs（hostNetwork 绑定节点 2049 端口，全集群仅能存活一套，推荐 -n default 部署共享实例）";;
    mariadb|mysql|postgresql|minio)
      if is_k8s_cluster; then
        echo "内置实例消费顺序: 本 ns → default；缺失可在本 ns 执行 ./deploy.sh up $1"
      else
        echo "先执行 ./deploy.sh up $1（部署为本 ns 实例，消费时优先于 default）"
      fi;;
    *)      echo "先执行 ./deploy.sh up $1";;
  esac
}
