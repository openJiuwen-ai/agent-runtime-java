#!/usr/bin/env bash
[ -n "${_DEPLOY_TEMPLATE_HANDLER_SH:-}" ] && return 0
_DEPLOY_TEMPLATE_HANDLER_SH=1

# template_handler.sh —— 清单渲染
# templates/ 下为 *.template.yaml 模板（<<VAR>> 占位符，如 <<AGENTSERVER_IMAGE>>、<<NAMESPACE>>），
# 渲染时替换为 DEPLOY_VARS 对应值；产物输出到 conf/（*.template.yaml → 同名 *.yaml）。
# 仅 up 与 --render-only 执行：down 不渲染，直接消费 conf/ 现有清单（按部署时资源名卸载）

# 提取模板中的 <<VAR>> 占位符（去重排序）
extract_placeholders() { # $1=模板文件 → stdout: 占位符列表
  grep -oE '<<[^>]+>>' "$1" | sort -u
}

# 将单个 <<VAR>> 占位符替换为 DEPLOY_VARS 中的值
replace_placeholder() { # $1=占位符 $2=目标文件
  local placeholder="$1" destfile="$2"
  local var_name="${placeholder#<<}"; var_name="${var_name%>>}"
  local var_value="${DEPLOY_VARS[$var_name]:-}"
  # Quoted YAML values are encoded below; other placeholders retain their literal bytes.
  # 可选变量（OPTIONAL_VARS）留空时，占位符独占行值的整行删除（如 storageClassName 走集群默认）
  if [ -z "$var_value" ]; then
    # 匹配 KEY: <<PH>> / KEY: "<<PH>>" / KEY: '<<PH>>'（ConfigMap 值常需引号包 * 等特殊字符）
    awk -v ph="${placeholder}" '
      $0 ~ ("^[[:space:]]*[A-Za-z0-9_-]+:[[:space:]]*([\"'\'']?)(" ph ")([\"'\'']?)[[:space:]]*$") { next }
      { gsub(ph, ""); print }' \
      "$destfile" > "$destfile.tmp" && mv -f "$destfile.tmp" "$destfile" \
      || error "占位符替换失败: ${placeholder} → ${destfile}"
    return 0
  fi
  # JSON quoting is valid YAML and preserves password quotes, backslashes and newlines.
  local quoted_value
  quoted_value=$(DEPLOY_TEMPLATE_VALUE="$var_value" yq -n -o=json 'strenv(DEPLOY_TEMPLATE_VALUE)') \
    || error "Cannot encode template variable: $var_name"
  DEPLOY_TEMPLATE_VALUE="$var_value" DEPLOY_TEMPLATE_QUOTED="$quoted_value" \
    awk -v ph="${placeholder}" '
      {
        rest = $0; out = ""
        while ((pos = index(rest, ph)) > 0) {
          before = substr(rest, 1, pos - 1)
          after = substr(rest, pos + length(ph))
          left = substr(before, length(before), 1); right = substr(after, 1, 1)
          if ((left == "\"" || left == "\047") && left == right) {
            out = out substr(before, 1, length(before) - 1) ENVIRON["DEPLOY_TEMPLATE_QUOTED"]
            rest = substr(after, 2)
          } else {
            out = out before ENVIRON["DEPLOY_TEMPLATE_VALUE"]; rest = after
          }
        }
        print out rest
      }' \
    "$destfile" > "$destfile.tmp" && mv -f "$destfile.tmp" "$destfile" \
    || error "占位符替换失败: ${placeholder} → ${destfile}"
}

# ---------- Pod 运行身份后处理（CLUSTER_TYPE × MODE） ----------
# 注入面：gateway/runtime/identity/manager-server/agentserver/web-server
# （镜像均内置 app(1000) 用户、应用目录 chown 1000:0 g+rwX）；web/manager-web
# 为 ubi9 nginx 镜像族（无 app 用户），维持镜像默认不注入。
# - openshift：整段跳过——restricted-v2 SCC 强制随机 uid，渲染产物不携带
#   runAsUser/runAsGroup（模板本就不带；fsGroup 由 SCC 注入）
# - k8s + product：主容器以 app 运行（uid/gid 1000）；Pod 级 fsGroup=1000 令
#   kubelet 对 PVC 挂载卷按组授权（兼容历史 root 属主数据），link mTLS Secret
#   （defaultMode 0440）亦靠 fsGroup 可读
# - k8s + dev：root（apply_dev_code_mounts hostPath 挂载宿主机源码）
# 结构：Pod 级 fsGroup + 主容器级 runAsUser/runAsGroup（jiuwenbox sidecar 自带
# container 级 runAsUser 0 覆盖，不受影响）；agentserver.json 载荷 = c-agentserver
# 容器级 runAs + 模板级 fsGroup（full 模式 runtime 按需建 Pod 用；schema 见
# applications/agent_runtime 的 resource_manager 规格：run_as_user/run_as_group →
# 主容器 securityContext，模板级 fs_group → V1PodSecurityContext.fsGroup）
apply_run_as_extras() { # $@=本次渲染的清单文件名
  is_k8s_cluster || return 0
  local uid gid fsg
  if [ "${DEPLOY_VARS["MODE"]}" = dev ]; then
    uid=0 gid=0 fsg=0
  else
    uid=1000 gid=1000 fsg=1000
  fi
  local run_as_json fs_group_json f workload_id
  run_as_json="{\"runAsUser\":$uid,\"runAsGroup\":$gid}"
  fs_group_json="{\"fsGroup\":$fsg}"
  for f in "$@"; do
    case "${f%.yaml}" in
      gateway|runtime|identity|manager-server|agentserver|web-server) workload_id=$uid;;
      # Memory keeps its non-root identity in both modes.
      agent-memory) workload_id=1000;;
      *) continue;;
    esac
    [ -f "$CONF_DIR/$f" ] || continue
    RUN_AS_JSON="{\"runAsUser\":$workload_id,\"runAsGroup\":$workload_id}" \
    FS_GROUP_JSON="{\"fsGroup\":$workload_id}" yq -i '
      (. | select(.kind == "Deployment" or .kind == "StatefulSet") | .spec.template.spec.securityContext) =
        ((.spec.template.spec.securityContext // {}) + (strenv(FS_GROUP_JSON) | from_json)) |
      (. | select(.kind == "Deployment" or .kind == "StatefulSet") | .spec.template.spec.containers[0].securityContext) =
        ((.spec.template.spec.containers[0].securityContext // {}) + (strenv(RUN_AS_JSON) | from_json))
    ' "$CONF_DIR/$f" || error "runAs 注入失败: $f"
    # 注入校验：fsGroup/主容器 runAsUser 须为数值（from_json 保型，杜绝字符串值入清单）
    [ "$(yq 'select(.kind == "Deployment" or .kind == "StatefulSet").spec.template.spec.securityContext.fsGroup' "$CONF_DIR/$f")" = "$workload_id" ] \
      || error "runAs Pod fsGroup 注入校验失败: $f"
    [ "$(yq 'select(.kind == "Deployment" or .kind == "StatefulSet").spec.template.spec.containers[0].securityContext.runAsUser' "$CONF_DIR/$f")" = "$workload_id" ] \
      || error "runAs 主容器注入校验失败: $f"
  done
  if [ -f "$CONF_DIR/agentserver.json" ]; then
    RUN_AS_JSON="$run_as_json" FS_GROUP_JSON="$fs_group_json" yq -i -o=json '
      (.rawdata.containers[] | select(.container_id == "c-agentserver") | .securityContext) = (strenv(RUN_AS_JSON) | from_json) |
      .rawdata.templates[].fsGroup = (strenv(FS_GROUP_JSON) | from_json).fsGroup
    ' "$CONF_DIR/agentserver.json" || error "runAs 注入失败: agentserver.json"
    [ "$(yq -r '.rawdata.containers[] | select(.container_id == "c-agentserver") | .securityContext.runAsUser' "$CONF_DIR/agentserver.json")" = "$uid" ] \
      || error "runAs 载荷主容器注入校验失败: agentserver.json"
    [ "$(yq -r '.rawdata.templates[0].fsGroup' "$CONF_DIR/agentserver.json")" = "$fsg" ] \
      || error "runAs 载荷 fsGroup 注入校验失败: agentserver.json"
  fi
  info "runAs 注入：k8s + MODE=${DEPLOY_VARS["MODE"]} → 默认 uid/gid $uid/${gid}，Pod fsGroup $fsg"
}

# 渲染 TARGETS 所需清单 → conf/：只处理本次目标组件关联的模板
# 渲染单个组件的全部清单 → conf/（供 render_templates 与 down 孤儿回收复用）
render_component_files() { # $1=组件 → stdout: 渲染的清单文件名（空格分隔）
  local comp="$1" t f var_name
  local -a files=()
  mkdir -p "$CONF_DIR"
  for f in $(component_files "$comp"); do
    case "$f" in
      *.json) t="$TEMPLATE_DIR/${f%.json}.template.json";;
      *)      t="$TEMPLATE_DIR/${f%.yaml}.template.yaml";;
    esac
    [ -f "$t" ] || error "目标组件缺清单模板: $t"
    cp -f "$t" "$CONF_DIR/$f" || error "模板复制失败: $t"
    for ph in $(extract_placeholders "$t"); do
      var_name="${ph#<<}"; var_name="${var_name%>>}"
      [ -n "${DEPLOY_VARS[$var_name]:-}" ] || in_array "$var_name" "${OPTIONAL_VARS[@]}" \
        || error "变量未设置: $var_name（检查 $CUSTOM_ENV_FILE）"
      replace_placeholder "$ph" "$CONF_DIR/$f"
    done
    if [[ "$f" == web.yaml && "${DEPLOY_VARS[WEB_TLS_VERIFY]}" == false ]]; then
      yq -i '
        (select(.kind == "Deployment") | .spec.template.spec) |= (
          del(.volumes[] | select(.name == "web-tls")) |
          (.containers[] | select(.name == "web")) |= (
            del(.volumeMounts[] | select(.name == "web-tls")) | .readinessProbe.httpGet.scheme = "HTTP"
          )
        ) |
        (select(.kind == "Route") | .spec.tls) = {"termination":"edge","insecureEdgeTerminationPolicy":"Redirect"}
      ' "$CONF_DIR/$f" || error "Cannot render HTTP Web listener"
      if ! is_k8s_cluster; then
        yq -i '(select(.kind == "Deployment") | .spec.template.spec.containers[] | select(.name == "web") | .env[] | select(.name == "USER_WEB_EDGE_TLS") | .value) = "true"' "$CONF_DIR/$f" || error "Cannot render edge Web listener"
      fi
    fi
    files+=("$f")
  done
  printf '%s\n' "${files[*]}"
}

# A ReadWriteOnce claim is shared only on a single node. Never mount it in the sandbox.
apply_agent_memory_extras() {
  [ -n "${DEPLOY_VARS[AGENT_MEMORY_IMAGE]}" ] || return 0
  local f
  local mount='{"name":"agent-memory-keys","mountPath":"/run/memory-keys","readOnly":true}'
  local volume='{"name":"agent-memory-keys","persistentVolumeClaim":{"claimName":"'"$AGENT_MEMORY_KEY_CLAIM"'","readOnly":true}}'
  for f in "$@"; do
    case "$f" in
      runtime.yaml)
        KEY_VOLUME="$volume" yq -i '
          (select(.kind == "Deployment") | .spec.template.spec) |= (
            .volumes += [strenv(KEY_VOLUME) | from_json] |
            (.containers[] | select(.name == "agent-runtime")) |= (
              .volumeMounts += [{"name":"agent-memory-keys","mountPath":"/run/memory-issuer","subPath":"issuer","readOnly":true}] |
              .env += [{"name":"JIUWEN_MEMORY_ISSUER_SOCKET","value":"/run/memory-issuer/issue.sock"}]
            )
          )
        ' "$CONF_DIR/$f" || error "Agent Memory 签发通道注入失败: $f";;
      agentserver-env.configmap.yaml)
        yq -i '
          .data.JIUWEN_MEMORY_EXTERNAL_ENABLED = "true" |
          .data.JIUWEN_MEMORY_BASE_URL = "http://jiuwenswarm-agent-memory:8137" |
          .data.JIUWEN_MEMORY_EE_KEY_DIR = "/run/memory-keys/tenants"
        ' "$CONF_DIR/$f" || error "Agent Memory 环境变量注入失败: $f";;
      agentserver.yaml)
        KEY_MOUNT="$mount" KEY_VOLUME="$volume" yq -i '
          (select(.kind == "StatefulSet") | .spec.template.spec) |= (
            .volumes += [strenv(KEY_VOLUME) | from_json] |
            (.containers[] | select(.name == "jiuwenswarm-agentserver") | .volumeMounts) += [strenv(KEY_MOUNT) | from_json]
          )
        ' "$CONF_DIR/$f" || error "Agent Memory 密钥卷注入失败: $f";;
      agentserver.json)
        KEY_MOUNT="$mount" KEY_VOLUME="$volume" yq -i -o=json '
          .rawdata.templates[].volumes += [strenv(KEY_VOLUME) | from_json] |
          (.rawdata.containers[] | select(.container_id == "c-agentserver") | .volumeMounts) += [strenv(KEY_MOUNT) | from_json]
        ' "$CONF_DIR/$f" || error "Agent Memory 密钥卷注入失败: $f";;
    esac
  done
}

render_templates() {
  local comp out f
  local -a wanted=()
  # 变量派生（resolve_*）已统一在 check_vars 完成，此处只做清单渲染与后处理
  for comp in "${TARGETS[@]}"; do
    # 渲染在命令替换子 shell 中执行，error() 的 exit 只退出子 shell：
    # 不检查退出码时错误文本会混入 out 被当清单文件名（表现为 stat conf/<错误文案>）
    out=$(render_component_files "$comp") || error "组件 ${comp} 渲染失败（检查 $CUSTOM_ENV_FILE 与 templates/）"
    for f in $out; do
      in_array "$f" "${wanted[@]}" || wanted+=("$f")
    done
  done
  info "渲染 ${#wanted[@]} 个清单 → ${CONF_DIR}（目标: ${TARGETS[*]}）"
  apply_nfs_extras "${wanted[@]}"
  apply_nfs_direct_mounts "${wanted[@]}"
  apply_k8s_extras "${wanted[@]}"
  apply_runtime_mode_extras "${wanted[@]}"
  apply_sandbox_type_extras "${wanted[@]}"
  apply_jiuwenbox_extras "${wanted[@]}"
  apply_run_as_extras "${wanted[@]}"
  apply_dev_code_mounts "${wanted[@]}"
  apply_agent_memory_extras "${wanted[@]}"
  render_link_mtls "${wanted[@]}"
  apply_manager_deploy_credentials "${wanted[@]}"
  apply_manager_deploy_env_snapshot "${wanted[@]}"
}
