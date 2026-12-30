#!/usr/bin/env bash
[ -n "${_DEPLOY_IMPORT_DEFAULTS_HANDLER_SH:-}" ] && return 0
_DEPLOY_IMPORT_DEFAULTS_HANDLER_SH=1

# import_defaults_handler.sh —— deploy.sh up 后置：将 conf/agentserver.json 直连写入管理面 DB
# 开关：MANAGER_RUNTIME_DEFAULTS_ENABLED（默认 true）；false 时整段跳过
# 选库：-mn / MANAGER_DEFAULTS_NS → MANAGER_PLANE_NS → NAMESPACE（未显式配置时派生
#       MANAGER_DB_NAME=manager_<ns> / MANAGER_PG_SCHEMA=ns）
# 运行面：NAMESPACE → 写入模板 namespace
# 连通：可解析 DB_HOST → 本机 mysql/psql；否则 NodePort；再否则 kubectl/oc exec 进 DB Pod
# 前置不具备 / 库表未就绪 / 落库失败 / 缺源文件：一律告警跳过，不阻断已成功的 up
# （导入是后置增强，部署成功不应因模板入库失败而整体失败）

_defaults_cli() { # → stdout: kubectl|oc；不可用 return 1
  if command -v kubectl >/dev/null 2>&1; then
    echo kubectl
  elif command -v oc >/dev/null 2>&1; then
    echo oc
  else
    return 1
  fi
}

_defaults_tcp_ok() { # $1=host $2=port
  local host="$1" port="$2"
  if command -v nc >/dev/null 2>&1; then
    nc -z -w 2 "$host" "$port" >/dev/null 2>&1 && return 0
  fi
  # bash /dev/tcp fallback
  (exec 3<>"/dev/tcp/$host/$port") >/dev/null 2>&1 && { exec 3<&-; exec 3>&-; return 0; }
  return 1
}

_defaults_nodeport() { # $1=db_type → stdout: host:port 或空
  local db_type="$1" cli svc_name ns host port json
  cli=$(_defaults_cli) || return 1
  ns="${DEPLOY_VARS["BASE_SVC_NS"]:-default}"
  case "$db_type" in
    mariadb) svc_name=mariadb-nodeport;;
    mysql)   svc_name=mysql-nodeport;;
    postgresql) svc_name=postgresql-nodeport;;
    *) return 1;;
  esac
  json=$("$cli" get svc "$svc_name" -n "$ns" -o json 2>/dev/null) || return 1
  port=$(printf '%s' "$json" | yq -r '.spec.ports[0].nodePort // ""' 2>/dev/null)
  [ -n "$port" ] && [ "$port" != null ] || return 1
  host=$("$cli" get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}' 2>/dev/null)
  [ -n "$host" ] || return 1
  echo "${host}:${port}"
}

_defaults_db_pod() { # $1=db_type → stdout: ns/pod；找不到 return 1
  local db_type="$1" cli ns pod label
  cli=$(_defaults_cli) || return 1
  ns=$(component_ns "$db_type" 2>/dev/null || echo "${DEPLOY_VARS["BASE_SVC_NS"]:-default}")
  label="app=${db_type}"
  pod=$("$cli" get pods -n "$ns" -l "$label" \
    --field-selector=status.phase=Running \
    -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  [ -n "$pod" ] || return 1
  echo "${ns}/${pod}"
}

_defaults_sql_bin() { # $1=db_type → stdout: 客户端可执行名（本机或 Pod 内）
  case "$1" in
    mariadb)
      # MariaDB 11+ 官方镜像通常只有 mariadb，不再提供 mysql 软链
      if command -v mariadb >/dev/null 2>&1; then
        echo mariadb
      elif command -v mysql >/dev/null 2>&1; then
        echo mysql
      else
        return 1
      fi
      ;;
    mysql)
      if command -v mysql >/dev/null 2>&1; then
        echo mysql
      elif command -v mariadb >/dev/null 2>&1; then
        echo mariadb
      else
        return 1
      fi
      ;;
    postgresql) echo psql;;
    *) return 1;;
  esac
}

_defaults_local_sql_client() { # $1=db_type → 本机有对应客户端则 0
  case "$1" in
    mariadb|mysql) _defaults_sql_bin "$1" >/dev/null;;
    postgresql)    command -v psql >/dev/null 2>&1;;
    *) return 1;;
  esac
}

# exec 进 DB Pod 时用的客户端名（不依赖部署机 PATH）
_defaults_pod_sql_bin() { # $1=db_type → stdout: mysql|mariadb|psql
  case "$1" in
    mariadb) echo mariadb;;  # MariaDB 11 镜像无 /usr/bin/mysql
    mysql)   echo mysql;;
    postgresql) echo psql;;
    *) return 1;;
  esac
}

# 解析落库连接：设置 DEFAULTS_MODE=direct|exec
# 失败时 DEFAULTS_SKIP_REASON 说明原因，return 1（调用方告警跳过）
resolve_defaults_endpoint() {
  local db_type="${DEPLOY_VARS["DB_TYPE"]}" host port np loc
  host="${DEPLOY_VARS["DB_HOST"]}"
  port="${DEPLOY_VARS["DB_PORT"]}"
  DEFAULTS_MODE=""
  DEFAULTS_HOST=""
  DEFAULTS_PORT=""
  DEFAULTS_POD=""
  DEFAULTS_POD_NS=""
  DEFAULTS_SKIP_REASON=""

  if [ "${DEPLOY_VARS["ENABLE_EXTERNAL_DB"]}" = "true" ]; then
    if ! _defaults_local_sql_client "$db_type"; then
      DEFAULTS_SKIP_REASON="外挂库直连需要本机 mysql/psql 客户端"
      return 1
    fi
    DEFAULTS_MODE=direct
    DEFAULTS_HOST="$host"
    DEFAULTS_PORT="$port"
    info "导入默认模板：外挂库 ${DEFAULTS_HOST}:${DEFAULTS_PORT}"
    return 0
  fi

  # 直连可达且本机有客户端 → direct；否则继续尝试 NodePort / exec
  if _defaults_tcp_ok "$host" "$port" && _defaults_local_sql_client "$db_type"; then
    DEFAULTS_MODE=direct
    DEFAULTS_HOST="$host"
    DEFAULTS_PORT="$port"
    info "导入默认模板：直连 ${DEFAULTS_HOST}:${DEFAULTS_PORT}"
    return 0
  fi

  if np=$(_defaults_nodeport "$db_type"); then
    DEFAULTS_HOST="${np%%:*}"
    DEFAULTS_PORT="${np##*:}"
    if _defaults_tcp_ok "$DEFAULTS_HOST" "$DEFAULTS_PORT" \
      && _defaults_local_sql_client "$db_type"; then
      DEFAULTS_MODE=direct
      info "导入默认模板：经 NodePort ${DEFAULTS_HOST}:${DEFAULTS_PORT}"
      return 0
    fi
  fi

  if ! loc=$(_defaults_db_pod "$db_type"); then
    if ! _defaults_cli >/dev/null; then
      DEFAULTS_SKIP_REASON="无法直连数据库，且部署机无 kubectl/oc 可供 exec"
    else
      DEFAULTS_SKIP_REASON="无法直连数据库，且未找到运行中的 ${db_type} Pod"
    fi
    return 1
  fi
  DEFAULTS_MODE=exec
  DEFAULTS_POD_NS="${loc%%/*}"
  DEFAULTS_POD="${loc#*/}"
  info "导入默认模板：kubectl/oc exec → ${DEFAULTS_POD_NS}/${DEFAULTS_POD}"
}

# 构造传给 python --sql-command 的客户端 argv（写入全局数组 DEFAULTS_SQL_CMD）
# 前置已在 resolve_defaults_endpoint 校验；此处不再 error
build_defaults_sql_cmd() {
  local db_type="${DEPLOY_VARS["DB_TYPE"]}"
  local user="${DEPLOY_VARS["MANAGER_DB_USER"]}"
  local pass="${DEPLOY_VARS["MANAGER_DB_PASSWORD"]}"
  local dbname="${DEPLOY_VARS["MANAGER_DB_NAME"]}"
  local cli
  DEFAULTS_SQL_CMD=()

  if [ "$DEFAULTS_MODE" = direct ]; then
    case "$db_type" in
      mariadb|mysql)
        local sql_bin
        sql_bin=$(_defaults_sql_bin "$db_type") || return 1
        export MYSQL_PWD="$pass"
        DEFAULTS_SQL_CMD=(
          "$sql_bin" -h "$DEFAULTS_HOST" -P "$DEFAULTS_PORT"
          -u "$user" --protocol=TCP --batch --raw --skip-column-names
          "$dbname"
        );;
      postgresql)
        export PGPASSWORD="$pass"
        DEFAULTS_SQL_CMD=(
          psql -h "$DEFAULTS_HOST" -p "$DEFAULTS_PORT"
          -U "$user" -d "$dbname" -v ON_ERROR_STOP=1 -t -A
        );;
    esac
    return 0
  fi

  cli=$(_defaults_cli) || return 1
  case "$db_type" in
    mariadb|mysql)
      local pod_bin
      pod_bin=$(_defaults_pod_sql_bin "$db_type") || return 1
      DEFAULTS_SQL_CMD=(
        "$cli" exec -i -n "$DEFAULTS_POD_NS" "$DEFAULTS_POD"
        -- env MYSQL_PWD="$pass" "$pod_bin" -u "$user" --batch --raw --skip-column-names "$dbname"
      );;
    postgresql)
      DEFAULTS_SQL_CMD=(
        "$cli" exec -i -n "$DEFAULTS_POD_NS" "$DEFAULTS_POD"
        -- env PGPASSWORD="$pass" psql -U "$user" -d "$dbname" -v ON_ERROR_STOP=1 -t -A
      );;
  esac
}

# 按管理面 ns 覆盖选库：-mn > MANAGER_PLANE_NS > NAMESPACE（同 ns）
# check_vars 已按运行面 NAMESPACE 填过默认库名/schema；跨 ns 时若仍是
# manager_<运行面ns> / schema=运行面ns 这种自动派生值，则改写为管理面 ns。
# 用户在 .env.custom 显式写的 MANAGER_DB_NAME / MANAGER_PG_SCHEMA 保持不动。
prepare_manager_defaults_db_vars() {
  local manager_ns="${MANAGER_DEFAULTS_NS:-}"
  local runtime_ns="${DEPLOY_VARS["NAMESPACE"]}"
  [ -n "$manager_ns" ] || manager_ns="${DEPLOY_VARS["MANAGER_PLANE_NS"]:-}"
  [ -n "$manager_ns" ] || manager_ns="$runtime_ns"
  DEFAULTS_MANAGER_NS="$manager_ns"

  # openshift 内置库通常落在管理面 ns；与运行面分离时改指向管理面，便于定位 DB Pod
  if ! is_k8s_cluster && [ "$DEFAULTS_MANAGER_NS" != "$runtime_ns" ]; then
    DEPLOY_VARS["BASE_SVC_NS"]="$DEFAULTS_MANAGER_NS"
  fi

  if [ "$DEFAULTS_MANAGER_NS" != "$runtime_ns" ]; then
    if [ "${DEPLOY_VARS["DB_TYPE"]}" = "postgresql" ]; then
      [ "${DEPLOY_VARS["MANAGER_PG_SCHEMA"]}" = "$runtime_ns" ] \
        && DEPLOY_VARS["MANAGER_PG_SCHEMA"]="$DEFAULTS_MANAGER_NS"
    else
      [ "${DEPLOY_VARS["MANAGER_DB_NAME"]}" = "manager_${runtime_ns}" ] \
        && DEPLOY_VARS["MANAGER_DB_NAME"]="manager_${DEFAULTS_MANAGER_NS}"
    fi
  fi
  [ -n "${DEPLOY_VARS["MANAGER_DB_USER"]:-}" ] \
    || DEPLOY_VARS["MANAGER_DB_USER"]="${DEPLOY_VARS["DB_USER"]}"
  [ -n "${DEPLOY_VARS["MANAGER_DB_PASSWORD"]:-}" ] \
    || DEPLOY_VARS["MANAGER_DB_PASSWORD"]="${DEPLOY_VARS["DB_ROOT_PASSWORD"]}"
}

# 产品面 up 成功后调用：按开关导入默认容器/运行时模板（幂等）
# manager up 不导入——源文件与运行面绑定，管理面只提供落库表
# 仅当本次 TARGETS 含 runtime（本次确实渲染了 agentserver.json）才导入，
# 避免 up mariadb / off 模式等误用 conf/ 中上次残留的 agentserver.json
# 导入全过程失败均告警跳过，不阻断本次 up
maybe_import_runtime_defaults() {
  local src="$CONF_DIR/agentserver.json" dialect schema="" out
  if [ "${SCOPE:-}" = manager ]; then
    [ -z "${MANAGER_DEFAULTS_NS:-}" ] \
      || warning "-mn 已忽略：manager up 不导入默认运行时模板"
    return 0
  fi
  if [ "${DEPLOY_VARS["MANAGER_RUNTIME_DEFAULTS_ENABLED"]}" != true ]; then
    [ -z "${MANAGER_DEFAULTS_NS:-}" ] \
      || warning "-mn 已忽略：MANAGER_RUNTIME_DEFAULTS_ENABLED=false"
    return 0
  fi
  # agentserver.json 仅由 runtime 组件渲染（routing/full）；不含 runtime 的组件级 up
  # 或 off 模式不会重写该文件，不得把历史残留按本次 NAMESPACE 写入管理面
  if ! in_array runtime "${TARGETS[@]}"; then
    [ -z "${MANAGER_DEFAULTS_NS:-}" ] \
      || warning "-mn 已忽略：本次目标不含 runtime，跳过默认运行时模板导入"
    return 0
  fi

  if [ ! -f "$src" ]; then
    warning "MANAGER_RUNTIME_DEFAULTS_ENABLED=true 但缺少 $src：跳过默认运行时模板导入（本次含 runtime，请检查渲染是否成功）"
    return 0
  fi

  if ! command -v python3 >/dev/null 2>&1; then
    warning "跳过默认运行时模板导入：部署机缺少 python3"
    return 0
  fi
  dialect="${DEPLOY_VARS["DB_TYPE"]}"
  if [[ ! "$dialect" =~ ^(mariadb|mysql|postgresql)$ ]]; then
    warning "跳过默认运行时模板导入：DB_TYPE 非法: $dialect"
    return 0
  fi

  prepare_manager_defaults_db_vars
  resolve_builtin_svc_locations
  if ! resolve_defaults_endpoint; then
    warning "跳过默认运行时模板导入：${DEFAULTS_SKIP_REASON:-无法解析管理面库连接}"
    return 0
  fi
  if ! build_defaults_sql_cmd; then
    warning "跳过默认运行时模板导入：无法构造 SQL 客户端命令"
    return 0
  fi

  [ "$dialect" = postgresql ] && schema="${DEPLOY_VARS["MANAGER_PG_SCHEMA"]:-$DEFAULTS_MANAGER_NS}"

  info "导入默认运行时模板：$src → ${DEPLOY_VARS["MANAGER_DB_NAME"]}（运行面=${DEPLOY_VARS["NAMESPACE"]} 管理面=${DEFAULTS_MANAGER_NS} mode=${DEFAULTS_MODE}）"
  # --sql-command 必须放在最后：其后整段 argv（含 kubectl/oc exec 的 "--"）
  # 由 import_defaults.py 手动截取，避免 argparse 在裸 "--" 处截断。
  # import_defaults.py 经 logging 输出到 stderr；2>&1 以便汇总成功摘要
  if ! out=$(python3 "$SCRIPT_DIR/import_defaults.py" \
    --from "$src" --dialect "$dialect" --schema "$schema" \
    --runtime-namespace "${DEPLOY_VARS["NAMESPACE"]}" \
    --sql-command "${DEFAULTS_SQL_CMD[@]}" 2>&1); then
    if [[ "$out" == *"管理面库或模板表尚未就绪"* ]] \
      || [[ "$out" == *"管理面模板表不存在"* ]] \
      || [[ "${out,,}" == *"unknown database"* ]] \
      || [[ "${out,,}" == *"doesn't exist"* ]] \
      || [[ "${out,,}" == *"does not exist"* ]] \
      || [[ "${out,,}" == *"no such table"* ]]; then
      warning "跳过默认运行时模板导入：管理面库或模板表尚未就绪"
    else
      warning "默认运行时模板导入失败，已跳过（不影响本次 up）${out:+: $out}"
    fi
    return 0
  fi
  success "$out"
}
