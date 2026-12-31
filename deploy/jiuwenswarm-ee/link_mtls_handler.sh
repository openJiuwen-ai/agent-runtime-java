#!/usr/bin/env bash
# The deployment worker owns certificate issuance and database validation.

link_mtls_check() {
  case "${DEPLOY_VARS[JIUWENSWARM_LINK_MTLS_MODE]}" in
    off) return 0;;
    enforce)
      [ "${DEPLOY_VARS[AGENT_RUNTIME_DEPLOY_MODE]}" = full ] ||
        error "Link mTLS requires AGENT_RUNTIME_DEPLOY_MODE=full"
      require_cmds jq
      ;;
    *) error "JIUWENSWARM_LINK_MTLS_MODE must be off or enforce";;
  esac
}

link_mtls_db_host() {
  local host="${DEPLOY_VARS[DB_HOST]}" service ns response code address
  if [ -n "${DEPLOY_VARS[LINK_DB_CONNECT_HOST]}" ]; then
    printf '%s\n' "${DEPLOY_VARS[LINK_DB_CONNECT_HOST]}"
    return
  fi
  service=${host%%.*}
  ns=${host#*.}
  ns=${ns%%.*}
  [ "$host" != "$service" ] || ns="$KCTL_NS"
  if [[ "$service" =~ ^[a-z][a-z0-9-]*$ && "$ns" =~ ^[a-z][a-z0-9-]*$ ]]; then
    response="$(kctl_tmpdir)/link-db-address"
    code=$(kctl_http GET "$(kctl_kind_path Service "$ns")/$service" "$response")
    if [ "$code" = 200 ]; then
      address=$(jq -r '.spec.clusterIP // empty' "$response") || return 1
      if [ "$address" != None ] && [ -n "$address" ]; then
        printf '%s\n' "$address"
        return
      fi
      code=$(kctl_http GET "/api/v1/namespaces/$ns/endpoints/$service" "$response")
      [ "$code" = 200 ] || return 1
      jq -er '[.subsets[]?.addresses[]?.ip] | if length == 1 then .[0] else error("mTLS requires one writable DB endpoint") end' "$response"
      return
    fi
  fi
  printf '%s\n' "$host"
}

link_mtls_prepare() {
  [ "${DEPLOY_VARS[JIUWENSWARM_LINK_MTLS_MODE]}" = enforce ] || return 0
  [ "${LINK_MTLS_PREPARED:-false}" = false ] || return 0
  (
    set +x
    set -o pipefail
    umask 077
    local directory role path code settings secret expected db_host
    directory=$(mktemp -d "$(kctl_tmpdir)/link-mtls.XXXXXX") || exit 1
    trap 'rm -rf "$directory"' EXIT
    printf '{}\n' >"$directory/existing.json"
    for role in gateway runtime manager agentserver web-server; do
      path="$(kctl_kind_path Secret "$KCTL_NS")/jiuwenswarm-link-$role"
      code=$(kctl_http GET "$path" "$directory/secret.json")
      case "$code" in
        200) jq -c --arg role "$role" --slurpfile existing "$directory/existing.json" \
          '$existing[0] + {($role): {data: .data}}' "$directory/secret.json" >"$directory/next.json" || exit 1
          mv "$directory/next.json" "$directory/existing.json";;
        404) ;;
        *) exit 1;;
      esac
    done
    db_host=$(link_mtls_db_host) || exit 1
    local -a keys=(NAMESPACE DB_TYPE DB_PORT GATEWAY_DB_NAME GATEWAY_DB_USER
      GATEWAY_DB_PASSWORD GATEWAY_PG_SCHEMA RUNTIME_DB_NAME RUNTIME_DB_USER
      RUNTIME_DB_PASSWORD RUNTIME_PG_SCHEMA AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN
      JIUWENSWARM_LINK_MTLS_MODE)
    settings=$(
      for key in "${keys[@]}"; do printf '%s\0%s\0' "$key" "${DEPLOY_VARS[$key]}"; done |
        jq -Rs --arg host "$db_host" '
          split("\u0000") as $v |
          ([range(0; ($v | length) - 1; 2) as $i | {key:$v[$i], value:$v[$i+1]}] | from_entries) +
          {DB_HOST:$host, GATEWAY_NAME:"jiuwenswarm-gateway", GATEWAY_CONFIG_HTTP_PORT:"19000",
           AGENT_RUNTIME_NAME:"jiuwenswarm-agent-runtime", AGENT_RUNTIME_PORT:"8091",
           AGENT_SERVER_NAME:"jiuwenswarm-agentserver-headless"}'
    ) || exit 1
    local -a worker
    if [ -n "${KUBERNETES_SERVICE_HOST:-}" ]; then
      worker=(python3 -m openjiuwen_runtime.foundation.security.link_material_deploy)
    else
      require_cmds docker
      local docker_endpoint="${DOCKER_HOST:-}"
      if [ -n "${DOCKER_CONTEXT:-}" ] || [ -z "$docker_endpoint" ]; then
        docker_endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}') || exit 1
      fi
      [[ "$docker_endpoint" = unix://* ]] || error "Link mTLS preparation requires a local Docker daemon"
      worker=(docker run --rm -i --network host --entrypoint python3
        --user "$(id -u):$(id -g)" --workdir /tmp --read-only --cap-drop=ALL
        --security-opt=no-new-privileges --tmpfs /tmp:rw,nosuid,nodev,size=64m
        -e PYTHONDONTWRITEBYTECODE=1 -e OPENJIUWEN_RUNTIME_LOG_FILE=disabled)
      if [ "${DEPLOY_VARS[MODE]}" = dev ]; then
        local source="${DEPLOY_VARS[RUNTIME_CODE_PATH]}"
        [[ "$source" = /* && "$source" != *,* && "$source" != *$'\n'* &&
          -f "$source/foundation/openjiuwen_runtime/foundation/security/link_material_deploy.py" ]] ||
          error "Runtime Foundation source is required for MODE=dev mTLS preparation"
        worker+=(--mount "type=bind,src=$source/foundation,dst=/app/link-foundation,readonly" -e PYTHONPATH=/app/link-foundation)
      fi
      worker+=("${DEPLOY_VARS[AGENT_RUNTIME_IMAGE]}" -m openjiuwen_runtime.foundation.security.link_material_deploy)
    fi
    printf '%s\n' "$settings" |
      jq -c --slurpfile existing "$directory/existing.json" '{settings: ., existing: $existing[0], action:"ensure"}' |
      "${worker[@]}" >"$directory/result.json" || exit 1
    jq -e --arg ns "$KCTL_NS" '
      ([.secrets[].metadata.name] | sort) ==
        ["jiuwenswarm-link-agentserver","jiuwenswarm-link-gateway","jiuwenswarm-link-manager",
         "jiuwenswarm-link-runtime","jiuwenswarm-link-web-server"] and
      all(.secrets[]; .kind == "Secret" and .metadata.namespace == $ns and (.data | type == "object"))
    ' "$directory/result.json" >/dev/null || exit 1
    while IFS= read -r secret; do
      printf '%s\n' "$secret" >"$directory/expected.json"
      expected=$(jq -er '.metadata.name' "$directory/expected.json") || exit 1
      path=$(kctl_kind_path Secret "$KCTL_NS")
      code=$(kctl_http GET "$path/$expected" "$directory/secret.json")
      if [ "$code" = 404 ]; then
        if is_k8s_cluster; then
          if kubectl -n "$KCTL_NS" create -f "$directory/expected.json" >/dev/null 2>&1; then
            continue
          fi
        else
          code=$(kctl_http POST "$path" "$directory/secret.json" "$directory/expected.json")
          [ "$code" != 201 ] || continue
          [ "$code" = 409 ] || exit 1
        fi
        code=$(kctl_http GET "$path/$expected" "$directory/secret.json")
      fi
      [ "$code" = 200 ] && jq -es '.[0].data == .[1].data' \
        "$directory/expected.json" "$directory/secret.json" >/dev/null || exit 1
    done < <(jq -c '.secrets[]' "$directory/result.json")
  ) || error "Link mTLS preparation failed. Existing certificate material was not replaced."
  LINK_MTLS_PREPARED=true
  info "Link mTLS certificate material and database binding are ready"
}

render_link_mtls() {
  [ "${DEPLOY_VARS[AGENT_RUNTIME_DEPLOY_MODE]}" = full ] || return 0
  [ "${DEPLOY_VARS[JIUWENSWARM_LINK_MTLS_MODE]}" = enforce ] || return 0
  local file role container probe port ns
  for file in "$@"; do
    probe=""; port=""
    case "$file" in
      gateway.yaml) role=gateway; container=gateway; port=19000; probe=/api/health;;
      runtime.yaml) role=runtime; container=agent-runtime; port=8091; probe=/healthz;;
      manager-server.yaml) role=manager; container=manager;;
      web-server.yaml) role=web-server; container=web-server;;
      *) continue;;
    esac
    LINK_ROLE="$role" LINK_CONTAINER="$container" LINK_PROBE="$probe" LINK_PORT="$port" \
    LINK_DOMAIN="${DEPLOY_VARS[AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN]}" \
    LINK_SYNC="${DEPLOY_VARS[AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR]}" \
    yq -i '
      with(select(.kind == "Deployment"); .spec.template.spec.volumes +=
        [{"name":"link-identity","secret":{"secretName":("jiuwenswarm-link-" + strenv(LINK_ROLE)),"defaultMode":288}}] |
        with(.spec.template.spec.containers[] | select(.name == strenv(LINK_CONTAINER));
          .volumeMounts += [{"name":"link-identity","mountPath":("/etc/jiuwenswarm/link-mtls/" + strenv(LINK_ROLE)),"readOnly":true}] |
          .env += [{"name":"JIUWENSWARM_LINK_MTLS_MODE","value":"enforce"},
            {"name":"AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN","value":strenv(LINK_DOMAIN)}] |
          with(select([.env[].name == "POD_NAMESPACE"] | any | not); .env += [
            {"name":"POD_NAMESPACE","valueFrom":{"fieldRef":{"fieldPath":"metadata.namespace"}}}
          ]) |
          with(select(strenv(LINK_ROLE) == "runtime"); .env += [
            {"name":"AGENT_RUNTIME_LINK_MTLS_AGENTSERVER_SECRET","value":"jiuwenswarm-link-agentserver"},
            {"name":"AGENT_RUNTIME_LINK_MTLS_HEADLESS_SERVICE","value":"jiuwenswarm-agentserver-headless"},
            {"name":"AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR",
             "value":(strenv(LINK_SYNC) | . style="double")}
          ]) |
          with(select(strenv(LINK_PROBE) != ""); (.readinessProbe, .livenessProbe) |=
            (del(.httpGet,.tcpSocket,.grpc) |
             .exec.command = ["python3","-c",("import sys, urllib.request as u; from openjiuwen_runtime.foundation.security.link_profile import load_service_identity; p=load_service_identity(sys.argv[1]); o=u.build_opener(u.ProxyHandler({}),u.HTTPSHandler(context=p.ssl_context())); r=o.open(sys.argv[2],timeout=3); assert r.status==200"),strenv(LINK_ROLE),("https://127.0.0.1:" + strenv(LINK_PORT) + strenv(LINK_PROBE))] |
             .timeoutSeconds = 5))
        ))
    ' "$CONF_DIR/$file" || error "Cannot render link mTLS for $file"
    if [ "$role" = runtime ]; then
      ns="${DEPLOY_VARS[NAMESPACE]}"
      cat >> "$CONF_DIR/$file" <<YAML
---
apiVersion: v1
kind: Service
metadata:
  name: jiuwenswarm-agentserver-headless
  namespace: "$ns"
spec:
  clusterIP: None
  publishNotReadyAddresses: true
  selector:
    jiuwenswarm-component: agentserver
  ports:
    - name: sse
      port: 8766
      targetPort: 8766
YAML
    fi
  done
}

# OpenShift's create path leaves existing objects in place. Reconcile only the
# mTLS fields so off/enforce changes also take effect on an existing deployment.
reconcile_link_mtls() (
  umask 077
  local component="$1" name role resource directory current desired patch code
  case "$component" in
    gateway) name=jiuwenswarm-gateway; role=gateway;;
    runtime) name=jiuwenswarm-agent-runtime; role=runtime;;
    manager-server) name=jiuwenswarm-manager-server; role=manager;;
    web-server) name=jiuwenswarm-web-server; role=web-server;;
    *) return 0;;
  esac
  directory=$(kctl_tmpdir)
  current="$directory/link-current.json"
  desired="$directory/link-desired.json"
  resource="$(kctl_kind_path Deployment "$KCTL_NS")/$name"
  code=$(kctl_http GET "$resource" "$current")
  [ "$code" = 200 ] || error "Cannot read $name for link mTLS reconciliation (HTTP $code)"
  if [ "${DEPLOY_VARS[JIUWENSWARM_LINK_MTLS_MODE]}" = off ]; then
    # Keep the existing off deployment path independent of jq.
    [ "$(yq -r '[.spec.template.spec.volumes[]? | select(.name == "link-identity")] | length' "$current")" != 0 ] || return 0
  fi
  require_cmds jq
  yq -o=json 'select(.kind == "Deployment") | .spec.template.spec' "$CONF_DIR/$component.yaml" >"$desired" ||
    error "Cannot read rendered link mTLS configuration for $name"
  patch=$(jq -ce --arg role "$role" --slurpfile desired "$desired" '
    ($desired[0].containers[0]) as $c |
    ("/etc/jiuwenswarm/link-mtls/" + $role) as $mount |
    ["JIUWENSWARM_LINK_MTLS_MODE", "AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN",
     "AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR", "AGENT_RUNTIME_LINK_MTLS_AGENTSERVER_SECRET",
     "AGENT_RUNTIME_LINK_MTLS_HEADLESS_SERVICE"] as $keys |
    {spec:{template:{spec:{
      volumes: ([$desired[0].volumes[]? | select(.name == "link-identity")] |
        if length == 0 then [{name:"link-identity", "$patch":"delete"}] else . end),
      containers:[{
        name: $c.name,
        volumeMounts: ([$c.volumeMounts[]? | select(.name == "link-identity")] |
          if length == 0 then [{mountPath:$mount, "$patch":"delete"}] else . end),
        env: ([ $keys[] as $key | ([$c.env[]? | select(.name == $key)][0] //
              {name:$key,"$patch":"delete"}) ] + [$c.env[]? | select(.name == "POD_NAMESPACE")])
      } + (if $role == "runtime" or $role == "gateway" then
        {readinessProbe: ($c.readinessProbe | if . == null then . else . + {"$patch":"replace"} end),
         livenessProbe: ($c.livenessProbe | if . == null then . else . + {"$patch":"replace"} end)}
        else {} end)]
    }}}}' "$current") || error "Cannot generate link mTLS patch for $name"
  code=$(kctl_patch_strategic "$resource" "$patch" "$directory/link-patch-response")
  [ "$code" = 200 ] || error "Cannot update link mTLS configuration for $name (HTTP $code)"
)
