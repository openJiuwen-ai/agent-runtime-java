#!/usr/bin/env bash
# 本地一键源码启动：本地打包(dist/jar) → 增量同步到服务器 → 启动/刷新 namespace
# 源码仓/dist 同步：单连接 tar+gzip 流式管道（不落本地临时包），多仓并发；
# 服务器只需 K8s、镜像与基础服务；启动脚本用同目录官方 deploy.sh。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_CACHE_DIR="$ROOT/.dev-build-cache"
JAVA_REPO="$(cd "$ROOT/../.." && pwd)"
PEER="$(dirname "$JAVA_REPO")"

# ---------- 配置（环境变量 > dev.conf > 默认值；命令行最后覆盖） ----------
SERVER_IP="${SERVER_IP:-}"
SSH_USER="${SSH_USER:-}"
SSH_PASS="${SSH_PASS:-}"
NS="${NS:-}"
REMOTE_DIR="${REMOTE_DIR:-}"
CODE_ROOT="${CODE_ROOT:-}"              # 源码存放根目录；留空则 = $REMOTE_DIR/code
SWARM_SRC="${SWARM_SRC:-}"
GATEWAY_SRC="${GATEWAY_SRC:-}"
RUNTIME_SRC="${RUNTIME_SRC:-}"
CORE_SRC="${CORE_SRC:-}"
JAVA_CORE_SRC="${JAVA_CORE_SRC:-}"
JAVA_RUNTIME_SRC="${JAVA_RUNTIME_SRC:-}"
MAVEN_CMD="${MAVEN_CMD:-}"
PARALLEL="${PARALLEL:-}"              # 源码仓同步并发数（1~16，默认 2）
JAVA_BASE_IMAGE="${JAVA_BASE_IMAGE:-}"
AGENTSERVER_IMAGE="${AGENTSERVER_IMAGE:-}"   # 留空则用 JAVA_BASE_IMAGE（临时 jar 模式）
JAVA_JAR_NAME="${JAVA_JAR_NAME:-}"           # 留空则从 JAVA_RUNTIME_SRC/pom.xml 的 <revision> 推导
SEED="${SEED:-}"
SEED_API_BASE="${SEED_API_BASE:-}"
SEED_API_KEY="${SEED_API_KEY:-}"
SEED_MODEL_ID="${SEED_MODEL_ID:-}"
SEED_MODEL_NAME="${SEED_MODEL_NAME:-}"
SEED_ADMIN_USER="${SEED_ADMIN_USER:-}"
SEED_ADMIN_PASSWORD="${SEED_ADMIN_PASSWORD:-}"
WEB_NODE_PORT="${WEB_NODE_PORT:-}"                 # 留空则自动分配；多 NS 同服务器建议各 NS 固定不同端口
MANAGER_WEB_NODE_PORT="${MANAGER_WEB_NODE_PORT:-}"

FORCE=0
FORCE_BUILD=0
SKIP_BUILD=0
DRY_RUN=0
UPDATE_ONLY=""
ONLY_SET=0
SEED_SET=0
TOOL_CMD=""
ASKPASS_FILE=""
UH=""
AUTH_PREFIX=()
SSH_OPTS="-o StrictHostKeyChecking=accept-new -o ConnectTimeout=10"

log()  { echo -e "\033[1;36m[dev] $*\033[0m"; }
ok()   { echo -e "\033[1;32m[OK] $*\033[0m"; }
warn() { echo -e "\033[1;33m[WARN] $*\033[0m"; }
die()  { echo -e "\033[1;31m[ERROR] $*\033[0m" >&2; exit 1; }

usage() {
  cat <<'EOF'
用法: bash dev.sh [up|down|status|tool up] [--ip IP] [-p '<密码>'] [--ns NS] [选项]

  up       打包(dist/jar) → 同步代码 → 渲染配置并启动/刷新 namespace（默认，开发自完成）
           默认范围 python,jar,dist,env；不上传部署工具
  tool up        管理员统一上传官方部署工具（服务端 flock 串行）
  down     停止 namespace
  status   查看 Pod / NodePort
  --ip/-p  服务器 IP 与 SSH 密码（必需；连接失败立即报错）
  --ns     namespace，默认 dev-b
  --remote-dir  服务器部署根目录，默认 /opt/huawei/easyLink
                官方工具复制到 $REMOTE_DIR/jiuwenswarm-ee
  --code-root   服务器源码根目录，默认 $REMOTE_DIR/code（源码落 <CODE_ROOT>/<ns>/）
  --only <范围> 仅更新指定内容：python、jar、dist、env；逗号分隔或重复使用
                如 --only python,dist；默认 all（等价于 python,jar,dist,env）
                env = 本 NS 配置渲染 + 官方 deploy.sh up/manager up/up runtime；deploy 为其兼容别名
  -j, --parallel <N>  源码仓同步并发数（1~16，默认 2；多仓同时流式同步）
  --skip-build  跳过所选范围内的本地 npm / Maven 构建
  --seed        含 env 范围的 up 后播种：实例 + 模型 + Agent/运行时模板 + 授权
  --seed-api-base <地址>  播种模型 API 地址（如 https://host/v1）
  --seed-api-key <key>    播种模型真实 key（也可用 SEED_API_KEY 环境变量，不回显）
  --seed-model-id <ID>    模型 ID，默认 GLM-5.4
  --force       强制全量同步（不强制 npm/Maven 构建）
  --force-build 强制重新执行所选范围内的 npm/Maven 构建
  --dry-run     仅打印远端命令

首次部署顺序：管理员 tool up（一次）→ 开发 dev.sh up（本 NS 全流程自行完成）。
多用户同服务器时须在各自 dev.conf 固定不同的 WEB_NODE_PORT / MANAGER_WEB_NODE_PORT。
前置：服务器须已有 K8s、业务镜像及 jiuwenswarm-java21-jre:local（含 JDK 21）；
      Java 源码需 agent-core-java + agent-runtime-java 两仓（默认同级推导，可在 dev.conf 指定）；
      启用播种时，首次自动用播种模型参数生成 config/<ns>/agentserver-config.yaml。

配置: 复制 dev.conf.example 为 dev.conf（已 gitignore），可集中填写服务器、目录、源码和播种参数；
      优先级：命令行 > 环境变量 > dev.conf > 内置默认值。
EOF
}

load_conf() {
  local f="$ROOT/dev.conf" line k v
  [ -f "$f" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    [[ "$line" =~ ^[[:space:]]*# ]] && continue
    [[ "$line" =~ ^[[:space:]]*[A-Za-z_][A-Za-z0-9_]*= ]] || continue
    k="${line%%=*}"; v="${line#*=}"
    k="$(echo "$k" | tr -d '[:space:]')"
    v="$(echo "$v" | sed -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'\$//" | tr -d '\r')"
    case "$k" in
      SERVER_IP|SSH_USER|SSH_PASS|NS|REMOTE_DIR|CODE_ROOT|SWARM_SRC|GATEWAY_SRC|RUNTIME_SRC|CORE_SRC|JAVA_CORE_SRC|JAVA_RUNTIME_SRC|MAVEN_CMD|PARALLEL|JAVA_BASE_IMAGE|AGENTSERVER_IMAGE|JAVA_JAR_NAME|SEED|SEED_API_BASE|SEED_API_KEY|SEED_MODEL_ID|SEED_MODEL_NAME|SEED_ADMIN_USER|SEED_ADMIN_PASSWORD|WEB_NODE_PORT|MANAGER_WEB_NODE_PORT)
        # 已显式设置的环境变量优先；否则采用 dev.conf。
        [ -n "${!k:-}" ] || printf -v "$k" '%s' "$v" ;;
    esac
  done < "$f"
}

apply_defaults() {
  : "${SSH_USER:=root}"
  : "${NS:=dev-b}"
  : "${REMOTE_DIR:=/opt/huawei/easyLink}"
  : "${SWARM_SRC:=$PEER/jiuwenswarm}"
  : "${GATEWAY_SRC:=$PEER/agent-gateway}"
  : "${RUNTIME_SRC:=$PEER/agent-runtime}"
  : "${CORE_SRC:=$PEER/agent-core}"
  : "${JAVA_CORE_SRC:=$PEER/agent-core-java}"
  : "${JAVA_RUNTIME_SRC:=$JAVA_REPO}"
  : "${MAVEN_CMD:=mvn}"
  : "${PARALLEL:=2}"
  : "${JAVA_BASE_IMAGE:=jiuwenswarm-java21-jre:local}"
  : "${SEED:=0}"
  : "${SEED_MODEL_ID:=GLM-5.4}"
  : "${SEED_MODEL_NAME:=GLM-5.4}"
  : "${SEED_ADMIN_USER:=admin}"
  : "${SEED_ADMIN_PASSWORD:=admin}"
}

want_update() { # <python|jar|dist|env>
  case ",$UPDATE_ONLY," in *",$1,"*) return 0 ;; *) return 1 ;; esac
}

add_update_only() { # 逗号分隔；all 表示完整范围，可重复追加；deploy 兼容映射到 env
  local list="$1" item
  local -a items
  list="$(printf '%s' "$list" | tr -d '[:space:]')"
  [ -n "$list" ] || die "--only 需要值：python、jar、dist、env 或 all"
  IFS=',' read -r -a items <<< "$list"
  for item in "${items[@]}"; do
    case "$item" in
      deploy) item=env ;;
    esac
    case "$item" in
      python|jar|dist|env)
        want_update "$item" || UPDATE_ONLY="${UPDATE_ONLY:+$UPDATE_ONLY,}$item" ;;
      all)
        UPDATE_ONLY="python,jar,dist,env" ;;
      *) die "未知 --only 范围: ${item:-空值}（可选 python、jar、dist、env、all）" ;;
    esac
  done
}

parse_args() {
  while [ $# -gt 0 ]; do
    case "$1" in
      --ip|--server)   SERVER_IP="${2:?$1 需要值}"; shift 2 ;;
      --ip=*)          SERVER_IP="${1#*=}"; shift ;;
      --user)          SSH_USER="${2:?$1 需要值}"; shift 2 ;;
      -p|--password)   SSH_PASS="${2:?$1 需要值}"; shift 2 ;;
      --password=*)    SSH_PASS="${1#*=}"; shift ;;
      --ns)            NS="${2:?$1 需要值}"; shift 2 ;;
      --ns=*)          NS="${1#*=}"; shift ;;
      --remote-dir)    REMOTE_DIR="${2:?$1 需要值}"; shift 2 ;;
      --code-root)     CODE_ROOT="${2:?$1 需要值}"; shift 2 ;;
      --only)          ONLY_SET=1; add_update_only "${2:?$1 需要值}"; shift 2 ;;
      --only=*)        ONLY_SET=1; add_update_only "${1#*=}"; shift ;;
      -j|--parallel)   PARALLEL="${2:?$1 需要值}"; shift 2 ;;
      --parallel=*)    PARALLEL="${1#*=}"; shift ;;
      --skip-build)    SKIP_BUILD=1; shift ;;
      --seed)          SEED=1; SEED_SET=1; shift ;;
      --seed-api-base) SEED_API_BASE="${2:?$1 需要值}"; shift 2 ;;
      --seed-api-key)  SEED_API_KEY="${2:?$1 需要值}"; shift 2 ;;
      --seed-model-id) SEED_MODEL_ID="${2:?$1 需要值}"; shift 2 ;;
      --force)         FORCE=1; shift ;;
      --force-build)   FORCE_BUILD=1; shift ;;
      --dry-run)       DRY_RUN=1; shift ;;
      -h|--help)       usage; exit 0 ;;
      up|down|status)  CMD="$1"; shift ;;
      tool)            CMD="tool"; TOOL_CMD="${2:?tool 需要 up}"; shift 2 ;;
      *)               die "未知参数: $1" ;;
    esac
  done
  [ "$TOOL_CMD" = "" ] || [ "$TOOL_CMD" = up ] || die "未知 tool 子命令: $TOOL_CMD（仅支持 up；K8s 部署由开发 dev.sh up 自行完成）"
  [ "$ONLY_SET" = 1 ] && [ "$CMD" != up ] && die "--only 仅用于 up"
  [ "$FORCE_BUILD" = 1 ] && [ "$CMD" != up ] && die "--force-build 仅用于 up"
  [ "$FORCE_BUILD" = 1 ] && [ "$SKIP_BUILD" = 1 ] && die "--force-build 与 --skip-build 不能同时使用"
  [ "$ONLY_SET" = 1 ] || UPDATE_ONLY="python,jar,dist,env"
  [ -n "$UPDATE_ONLY" ] || die "--only 至少需要一个有效范围"
  [[ "$NS" =~ ^[a-zA-Z0-9_-]+$ ]] || die "namespace 不合法: $NS"
  case "$PARALLEL" in ''|*[!0-9]*) die "并发数须为 1~16 的整数: $PARALLEL" ;; esac
  [ "$PARALLEL" -ge 1 ] && [ "$PARALLEL" -le 16 ] || die "并发数须为 1~16 的整数: $PARALLEL"
  REMOTE_DIR="${REMOTE_DIR%/}"
  CODE_ROOT="${CODE_ROOT%/}"
  [[ "$REMOTE_DIR" == /* ]] || die "REMOTE_DIR 须为服务器绝对路径: $REMOTE_DIR"
  [ -z "$CODE_ROOT" ] || [[ "$CODE_ROOT" == /* ]] || die "CODE_ROOT 须为服务器绝对路径: $CODE_ROOT"
  if [ "$SEED_SET" = 1 ]; then
    [ "$CMD" = up ] || die "--seed 仅用于 up"
  fi
  # dev.conf 中的 SEED=1 只在 up 时生效，不应阻止 status/down。
  if [ "$CMD" = up ] && [ "$SEED" = 1 ]; then
    [ -n "$SEED_API_BASE" ] || die "播种缺少模型地址：--seed-api-base 或 SEED_API_BASE"
    [ -n "$SEED_API_KEY" ] || die "播种缺少真实模型 key：--seed-api-key 或 SEED_API_KEY"
  fi
}

# 只用显式 IP 与密码，连接失败直接报错
setup_ssh() {
  [ -n "$SERVER_IP" ] || die "缺少 IP：--ip 或 dev.conf 的 SERVER_IP"
  [ -n "$SSH_PASS" ] || die "缺少密码：-p '<密码>' 或 dev.conf 的 SSH_PASS"
  [[ "$SERVER_IP" =~ ^[A-Za-z0-9._:-]+$ ]] || die "服务器地址非法: $SERVER_IP"
  UH="$SSH_USER@$SERVER_IP"
  if command -v sshpass >/dev/null 2>&1; then
    AUTH_PREFIX=(sshpass -e); export SSHPASS="$SSH_PASS"
  else
    ASKPASS_FILE="$ROOT/.askpass.$$"
    ( umask 077; printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$EE_SSH_PASS"\n' > "$ASKPASS_FILE" ) || die "无法创建临时凭据文件"
    chmod 700 "$ASKPASS_FILE"
    export EE_SSH_PASS="$SSH_PASS" SSH_ASKPASS="$ASKPASS_FILE" SSH_ASKPASS_REQUIRE=force DISPLAY="${DISPLAY:-:0}"
    trap '[ -n "$ASKPASS_FILE" ] && rm -f "$ASKPASS_FILE"' EXIT
  fi
}

rssh() { # <远端命令>
  local out rc=0
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] ssh $UH '$1'"; return 0; }
  out="$("${AUTH_PREFIX[@]}" ssh -n $SSH_OPTS "$UH" "$1" 2>&1)" || rc=$?
  [ "$rc" -eq 255 ] && die "SSH 连接失败（$UH）：$out"
  [ -n "$out" ] && printf '%s\n' "$out"
  return "$rc"
}
rssh_pipe() { [ "$DRY_RUN" = 1 ] && { echo "[dry-run] ssh $UH '$1'"; return 0; }; "${AUTH_PREFIX[@]}" ssh $SSH_OPTS "$UH" "$1"; }
# 官方 deploy.sh 支持 DEPLOY_CONF_DIR 重定向渲染产物目录；每个 namespace 独立一份，避免共享 conf 串环境
rdep() { rssh "cd '$DEPLOY_DIR' && DEPLOY_CONF_DIR='${REMOTE_CONF_DIR:-$DEPLOY_DIR/conf}' $*" || die "远端执行失败：$*"; }
# 共享部署工具目录的写入/执行统一走服务端 flock 互斥锁，避免多用户并发互相覆盖
rtool() { # <远端在工具锁内的命令>
  local cmd="$*"
  rssh "flock -x '$TOOL_LOCK' bash -c $(sh_quote "$cmd")"
}
sh_quote() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }

# 把本地文件分块流式写到 stdout（供管道交给 ssh），同时在 stderr 显示百分比进度条。
# 仅用 dd/printf，不依赖 python 或 pv；非 TTY（日志重定向）时只输出一行汇总，避免刷屏。
progress_stream() { # <本地文件路径> <标签> <总字节数>
  local file="$1" label="$2" total="$3"
  local bs=65536 chunks=16 step=$((65536 * 16)) done=0 pct filled width=28
  local fill empty mb_done mb_total t0 t1 elapsed speed
  printf -v fill '%*s' "$width" ''; fill="${fill// /#}"
  printf -v empty '%*s' "$width" ''
  mb_total="$((total / 1048576)).$(((total * 10 / 1048576) % 10))"
  if [ "$total" -le 0 ]; then
    [ -t 2 ] || printf '[%s] 100%% 0.0 MB\n' "$label" >&2
    return 0
  fi
  t0="$(date +%s)"
  while [ "$done" -lt "$total" ]; do
    dd if="$file" bs="$bs" skip="$((done / bs))" count="$chunks" 2>/dev/null || return 1
    done=$((done + step))
    [ "$done" -le "$total" ] || done="$total"
    pct=$((done * 100 / total))
    filled=$((width * pct / 100))
    mb_done="$((done / 1048576)).$(((done * 10 / 1048576) % 10))"
    if [ -t 2 ]; then
      t1="$(date +%s)"; elapsed=$((t1 - t0)); [ "$elapsed" -gt 0 ] || elapsed=1
      speed="$((done / 1048576 / elapsed)).$((((done * 10 / 1048576 / elapsed)) % 10))"
      printf '\r[%s] [%s%s] %3d%% %s/%s MB %s MB/s' \
        "$label" "${fill:0:filled}" "${empty:0:width-filled}" "$pct" "$mb_done" "$mb_total" "$speed" >&2
    fi
  done
  if [ -t 2 ]; then printf '\n' >&2; else printf '[%s] 100%% %s MB\n' "$label" "$mb_total" >&2; fi
}

# ---------- 本地打包 ----------

# 对构建输入的内容和相对路径做指纹，不依赖 mtime；排除构建产物，避免指纹自激。
build_tree_fingerprint() { # <源码目录> <java|web>
  local root="$1" kind="$2" file
  local -a files=()
  (
    cd "$root" || exit 1
    # 分批sha256，兼容 Git Bash，同时避免文件过多导致命令行过长。
    while IFS= read -r -d '' file; do
      files+=("$file")
      if [ "${#files[@]}" -ge 64 ]; then
        sha256sum "${files[@]}" || exit 1
        files=()
      fi
    done < <(
      {
        if [ "$kind" = java ]; then
          find . \( -path './.git' -o -path '*/target' -o -path '*/.idea' \) -prune -o \
            -type f \( -name 'pom.xml' -o -path '*/src/*' -o -path './.mvn/*' -o -name 'mvnw*' \) -print0
        else
          find . \( -path './.git' -o -path '*/node_modules' -o -path '*/dist' -o -path '*/coverage' \
            -o -path '*/test-results' -o -path '*/playwright-report' \) -prune -o -type f -print0
        fi
      } | LC_ALL=C sort -z
    )
    [ "${#files[@]}" -eq 0 ] || sha256sum "${files[@]}" || exit 1
  ) | sha256sum | awk '{print $1}'
}

build_cache_is_stale() { # <缓存键> <当前指纹> <产物路径，可空> <标签>；返回 0 表示需要构建
  local key="$1" fp="$2" artifact="$3" label="$4" cache old
  cache="$BUILD_CACHE_DIR/$key.sha256"
  if [ "$FORCE_BUILD" = 1 ]; then
    log "--force-build：强制重建 $label"; return 0
  fi
  if [ -n "$artifact" ] && [ ! -f "$artifact" ]; then
    log "产物缺失，重建 $label"; return 0
  fi
  if [ ! -f "$cache" ]; then
    log "首次构建或缓存缺失：$label"; return 0
  fi
  old="$(cat "$cache" 2>/dev/null || true)"
  if [ "$old" != "$fp" ]; then
    log "构建输入已变化，重建 $label"; return 0
  fi
  ok "构建输入未变化，跳过 $label"
  return 1
}

save_build_cache() { # <缓存键> <构建成功时的输入指纹>
  local key="$1" fp="$2" tmp
  mkdir -p "$BUILD_CACHE_DIR" || die "创建构建缓存目录失败: $BUILD_CACHE_DIR"
  tmp="$BUILD_CACHE_DIR/.$key.$$.tmp"
  printf '%s\n' "$fp" > "$tmp" || die "写构建缓存失败: $key"
  mv -f "$tmp" "$BUILD_CACHE_DIR/$key.sha256" || die "更新构建缓存失败: $key"
}

java_jar_name() {
  local rev=""
  if [ -n "$JAVA_JAR_NAME" ]; then
    [[ "$JAVA_JAR_NAME" == */* ]] && die "JAVA_JAR_NAME 只能是 jar 文件名，不能包含路径: $JAVA_JAR_NAME"
    printf '%s\n' "$JAVA_JAR_NAME"
    return 0
  fi
  [ -f "$JAVA_RUNTIME_SRC/pom.xml" ] && rev="$(sed -n 's/.*<revision>[[:space:]]*\([^<[:space:]]*\)[[:space:]]*<\/revision>.*/\1/p' "$JAVA_RUNTIME_SRC/pom.xml" | head -1)"
  printf 'agent-service-server-%s.jar\n' "${rev:-0.1.6}"
}

java_jar_path() {
  printf '%s/service/agent-service-server/target/%s\n' "$JAVA_RUNTIME_SRC" "$(java_jar_name)"
}

build_java_jar() {
  [ -f "$JAVA_CORE_SRC/pom.xml" ] || die "缺少 agent-core-java 源码: $JAVA_CORE_SRC（在 dev.conf 配置 JAVA_CORE_SRC）"
  [ -f "$JAVA_RUNTIME_SRC/pom.xml" ] || die "缺少 agent-runtime-java 源码: $JAVA_RUNTIME_SRC（在 dev.conf 配置 JAVA_RUNTIME_SRC）"

  local jar core_fp runtime_tree_fp runtime_fp build_core=0 build_runtime=0
  jar="$(java_jar_path)"
  core_fp="$(build_tree_fingerprint "$JAVA_CORE_SRC" java)"
  runtime_tree_fp="$(build_tree_fingerprint "$JAVA_RUNTIME_SRC" java)"
  runtime_fp="$(printf 'java-runtime-v1\ncore=%s\nruntime=%s\n' "$core_fp" "$runtime_tree_fp" | sha256sum | awk '{print $1}')"
  [[ "$core_fp" =~ ^[0-9a-f]{64}$ ]] || die "计算 agent-core-java 构建指纹失败"
  [[ "$runtime_fp" =~ ^[0-9a-f]{64}$ ]] || die "计算 agent-runtime-java 构建指纹失败"

  build_cache_is_stale "java_core" "$core_fp" "" "agent-core-java" && build_core=1
  build_cache_is_stale "java_runtime" "$runtime_fp" "$jar" "agent-service-server jar" && build_runtime=1
  [ "$build_core" = 1 ] || [ "$build_runtime" = 1 ] || return 0

  command -v java >/dev/null || die "本机缺少 JDK 21"
  command -v "$MAVEN_CMD" >/dev/null 2>&1 || die "本机缺少 Maven: $MAVEN_CMD"
  if [ "$build_core" = 1 ]; then
    log "安装 agent-core-java"
    "$MAVEN_CMD" -B -f "$JAVA_CORE_SRC/pom.xml" install -DskipTests || die "agent-core-java 构建失败"
    save_build_cache "java_core" "$core_fp"
  fi
  if [ "$build_runtime" = 1 ]; then
    log "打包 agent-service-server jar"
    ( cd "$JAVA_RUNTIME_SRC" && "$MAVEN_CMD" -B -pl service/agent-service-server -am clean package -DskipTests ) \
      || die "agent-service-server 打包失败"
    save_build_cache "java_runtime" "$runtime_fp"
  fi
}

build_web_dist() { # <前端目录> <标签> <缓存键>
  local d="$1" label="$2" key="$3" tree_fp fp
  [ -d "$d" ] || { warn "跳过缺失前端: $d"; return 0; }
  if [ "$SKIP_BUILD" = 1 ]; then return 0; fi
  tree_fp="$(build_tree_fingerprint "$d" web)"
  fp="$(printf 'web-dist-v1\n%s\n' "$tree_fp" | sha256sum | awk '{print $1}')"
  [[ "$fp" =~ ^[0-9a-f]{64}$ ]] || die "计算 $label 构建指纹失败"
  build_cache_is_stale "$key" "$fp" "$d/dist/index.html" "$label dist" || return 0

  command -v npm >/dev/null || die "本机缺少 npm"
  ( cd "$d" && { [ -f package-lock.json ] && npm ci --no-audit --no-fund || npm install --no-audit --no-fund; } \
      && npm run build ) || die "$label dist 构建失败"
  save_build_cache "$key" "$fp"
}

# ---------- 同步 ----------

# 清理分片上传的本地/远端临时目录（逐文件删除，不用 rm -rf）
_chunk_cleanup() { # <本地临时目录> <远端分片目录> [远端合并临时文件]
  local ldir="$1" rdir="$2" merged="${3:-}"
  [ -n "$merged" ] && rssh "rm -f '$merged'" >/dev/null 2>&1 || true
  if [ -n "$rdir" ]; then
    rssh "rm -f '$rdir'/* 2>/dev/null; rmdir '$rdir' 2>/dev/null" >/dev/null 2>&1 || true
  fi
  if [ -d "$ldir" ]; then
    rm -f "$ldir"/res/* 2>/dev/null || true
    rmdir "$ldir/res" 2>/dev/null || true
    rm -f "$ldir"/* 2>/dev/null || true
    rmdir "$ldir" 2>/dev/null || true
  fi
}

# 上传单个分片并做逐片 SHA256 校验；结果写入 <结果文件>（0=成功，1=失败）
_upload_chunk_part() { # <本地分片> <远端分片目录> <结果文件>
  local part="$1" parts_dir="$2" res="$3" pname lsum rsum
  pname="$(basename "$part")"
  if ! rssh_pipe "cat > '$parts_dir/$pname'" < "$part"; then
    printf '1\n' > "$res"; return 0
  fi
  lsum="$(sha256sum "$part" | awk '{print $1}')"
  rsum="$(rssh "sha256sum '$parts_dir/$pname' 2>/dev/null | awk '{print \$1}'" \
          | awk 'length($1)==64 {print $1; exit}')"
  if [ -n "$lsum" ] && [ "$lsum" = "$rsum" ]; then
    printf '0\n' > "$res"
  else
    printf '1\n' > "$res"
  fi
  return 0
}

# 并发上传一个目录下的全部分片，汇总逐片结果；返回 0 全部成功，1 有失败
_upload_chunks() { # <本地分片目录> <远端分片目录> <片数>
  local tmp="$1" parts_dir="$2" n="$3" part res rc=0 pid i
  local -a pids=()
  i=0
  for part in "$tmp"/p-*; do
    i=$((i + 1))
    _upload_chunk_part "$part" "$parts_dir" "$tmp/res/$i.rc" &
    pids+=("$!")
  done
  for pid in "${pids[@]}"; do wait "$pid" || rc=1; done
  for ((i = 1; i <= n; i++)); do
    res="$(cat "$tmp/res/$i.rc" 2>/dev/null || true)"
    [ "$res" = 0 ] || rc=1
  done
  return "$rc"
}

# 流式增量同步单个目录：全量走「流式压缩→分片并发→远端合并解包」，增量走单连接流式，不落整包。
# 返回 3 表示有变化；0 表示未变化；非 0/3 表示失败。
sync_dir() { # <本地目录> <远端目录> <状态键>
  local src="$1" dest="$2" key="$3" new old changed list
  local -a temps=()
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] sync $src -> $UH:$dest ($key)"; return 0; }
  [ -d "$src" ] || die "源码目录不存在: $src"
  new="$(cd "$src" && find . \( -path './.git' -o -path '*/node_modules' -o -path '*/target' -o -path '*/dist' \
          -o -path '*/__pycache__' -o -path '*/.venv' \) -prune -o -type f -printf '%P|%s|%T@\n' 2>/dev/null | LC_ALL=C sort)"
  old="$(rssh "cat '$STATE/$key.list' 2>/dev/null || true" || true)"
  if [ "$FORCE" != 1 ] && [ "$new" = "$old" ]; then ok "未变化: $key"; return 0; fi
  rssh "mkdir -p '$dest'" || die "创建远端目录失败: $dest"
  local -a tar_excludes=(--exclude=.git --exclude='*/.git' --exclude='*/node_modules' \
      --exclude='*/target' --exclude='*/dist' --exclude='*/__pycache__' --exclude='*/.venv')
  if [ -z "$old" ] || [ "$FORCE" = 1 ]; then
    local raw est chunk tmp parts_dir n
    raw="$(printf '%s\n' "$new" | awk -F'|' '{s+=$2} END{print s+0}')"
    est=$((raw * 35 / 100))   # 源码 gzip 保守按 ~1/3 估，仅用于定片大小，不影响压缩率
    if [ "$PARALLEL" -le 1 ] || [ "$est" -lt 2097152 ]; then
      log "全量流式同步 $key"
      ( cd "$src" && tar -czf - "${tar_excludes[@]}" . ) \
        | rssh_pipe "tar -xzf - -C '$dest'" \
        || { rm -f "${temps[@]}"; die "同步失败: $key"; }
    else
      chunk=$(( (est + PARALLEL - 1) / PARALLEL ))
      [ "$chunk" -ge 2097152 ] || chunk=2097152
      tmp="/tmp/dev-sync-full-$$-$key"; parts_dir="$dest/.sync_parts.$$-$key"
      mkdir -p "$tmp/res" || die "创建分片临时目录失败: $tmp"
      rssh "rm -f '$parts_dir'/* 2>/dev/null; rmdir '$parts_dir' 2>/dev/null; mkdir -p '$parts_dir'" \
        || { _chunk_cleanup "$tmp" "$parts_dir"; die "创建远端分片目录失败: $key"; }
      if ! ( cd "$src" && tar -czf - "${tar_excludes[@]}" . ) | split -b "$chunk" -d -a 3 - "$tmp/p-"; then
        _chunk_cleanup "$tmp" "$parts_dir"; die "全量压缩切片失败: $key"
      fi
      n="$(find "$tmp" -maxdepth 1 -type f -name 'p-*' | wc -l | tr -d '[:space:]')"
      log "全量分片并发 $key：$n 片，$PARALLEL 路"
      if ! _upload_chunks "$tmp" "$parts_dir" "$n"; then
        _chunk_cleanup "$tmp" "$parts_dir"; die "同步失败: $key"
      fi
      if ! rssh "cat '$parts_dir'/p-* | tar -xzf - -C '$dest' && rm -f '$parts_dir'/* && rmdir '$parts_dir'"; then
        _chunk_cleanup "$tmp" "$parts_dir"; die "同步失败: $key"
      fi
      _chunk_cleanup "$tmp" ""
    fi
  else
    changed="$(comm -13 <(printf '%s\n' "$old") <(printf '%s\n' "$new") | cut -d'|' -f1)"
    [ -n "$changed" ] || { printf '%s\n' "$new" | rssh_pipe "cat > '$STATE/$key.list'"; return 0; }
    log "增量流式同步 $key：$(printf '%s\n' "$changed" | grep -c .) 个文件"
    list="/tmp/dev-sync-$$-$key.list"; temps+=("$list"); printf '%s\n' "$changed" > "$list"
    tar -czf - -C "$src" -T "$list" \
      | rssh_pipe "tar -xzf - -C '$dest'" \
      || { rm -f "${temps[@]}"; die "同步失败: $key"; }
  fi
  rm -f "${temps[@]}"
  printf '%s\n' "$new" | rssh_pipe "cat > '$STATE/$key.list'" || die "写同步状态失败: $key"
  return 3
}

# 多仓并发调度：每个任务 "<src>|<dest>|<key>|<组件列表>"；
# 按 PARALLEL 分批同时执行，变化组件汇总到 SYNC_CHANGED_COMPS。
SYNC_RESULT_DIR=""
SYNC_CHANGED_COMPS=""

_sync_task() { # <src> <dest> <key> <组件列表>
  local src="$1" dest="$2" key="$3" comps="$4" rc=0
  sync_dir "$src" "$dest" "$key" || rc=$?
  printf '%s\n' "$rc" > "$SYNC_RESULT_DIR/$key.rc"
  if [ "$rc" -eq 3 ]; then
    printf '%s\n' "$comps" > "$SYNC_RESULT_DIR/$key.comps"
  fi
  return 0
}

_sync_batch() { # <任务...>
  local pids=() task src dest key comps pid rc=0 trc
  for task in "$@"; do
    IFS='|' read -r src dest key comps <<< "$task"
    ( _sync_task "$src" "$dest" "$key" "$comps" ) &
    pids+=("$!")
  done
  for pid in "${pids[@]}"; do wait "$pid" || rc=1; done
  for task in "$@"; do
    IFS='|' read -r src dest key comps <<< "$task"
    trc="$(cat "$SYNC_RESULT_DIR/$key.rc" 2>/dev/null || echo 1)"
    if [ "$trc" = 3 ]; then
      SYNC_CHANGED_COMPS="$SYNC_CHANGED_COMPS $(cat "$SYNC_RESULT_DIR/$key.comps" 2>/dev/null)"
    elif [ "$trc" != 0 ]; then
      rc=1
    fi
    rm -f "$SYNC_RESULT_DIR/$key.rc" "$SYNC_RESULT_DIR/$key.comps"
  done
  return "$rc"
}

sync_dirs_parallel() { # <任务...>
  [ "$#" -gt 0 ] || { SYNC_CHANGED_COMPS=""; return 0; }
  SYNC_CHANGED_COMPS=""
  if [ "$DRY_RUN" = 1 ]; then
    local task src dest key comps
    for task in "$@"; do
      IFS='|' read -r src dest key comps <<< "$task"
      echo "[dry-run] sync $src -> $UH:$dest ($key)"
    done
    return 0
  fi
  SYNC_RESULT_DIR="/tmp/dev-sync-res-$$"
  mkdir -p "$SYNC_RESULT_DIR" || die "创建同步结果目录失败: $SYNC_RESULT_DIR"
  local batch=() task failed=0
  for task in "$@"; do
    batch+=("$task")
    if [ "${#batch[@]}" -ge "$PARALLEL" ]; then
      _sync_batch "${batch[@]}" || failed=1
      batch=()
    fi
  done
  [ "${#batch[@]}" -eq 0 ] || _sync_batch "${batch[@]}" || failed=1
  rm -f "$SYNC_RESULT_DIR"/* 2>/dev/null || true
  rmdir "$SYNC_RESULT_DIR" 2>/dev/null || true
  return "$failed"
}

sync_tool() {
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 复制官方部署工具 $ROOT -> $UH:$DEPLOY_DIR"; return 0; }
  rssh "mkdir -p '$DEPLOY_DIR'" || die "创建远端部署工具目录失败: $DEPLOY_DIR"
  local tmp="/tmp/dev-tool-$$.tgz" size
  ( cd "$ROOT" && tar -czf "$tmp" --exclude='dev.sh' --exclude='dev.conf' --exclude='dev.conf.example' \
      --exclude='README.md' --exclude='.gitignore' --exclude='.askpass.*' --exclude='__pycache__' \
      --exclude='.dev-build-cache' --exclude='conf' --exclude='.env.custom' . ) \
    || { rm -f "$tmp"; die "打包部署工具失败"; }
  size="$(wc -c < "$tmp" | tr -d '[:space:]')"
  progress_stream "$tmp" "部署工具" "$size" | rssh_pipe "flock -x '$TOOL_LOCK' tar -xzf - -C '$DEPLOY_DIR'" \
    || { rm -f "$tmp"; die "复制部署工具失败"; }
  rm -f "$tmp"
  rtool "cd '$DEPLOY_DIR' && find . -type f -name '*.sh' -exec chmod a+x {} + \
        && find . -type f \( -name '*.sh' -o -name '*.template' -o -name '*.yaml' -o -name '*.py' \) -exec sed -i 's/\r\$//' {} +" || true
  ok "部署工具已就位：$UH:$DEPLOY_DIR"
}

fix_crlf() {
  [ "$DRY_RUN" = 1 ] && return 0
  rssh "cd '$CODE_BASE' && find jiuwenswarm agent-gateway agent-runtime agent-core \
        \( -path '*/.git' -o -path '*/node_modules' -o -path '*/dist' -o -path '*/target' -o -path '*/__pycache__' \) -prune -o \
        -type f \( -name '*.sh' -o -name '*.py' -o -name '*.yaml' -o -name '*.yml' -o -name '*.conf' -o -name '*.inc' \
                   -o -name '*.ini' -o -name '*.toml' -o -name '*.json' -o -name '*.template' \) -exec sed -i 's/\r\$//' {} + \
        && find jiuwenswarm agent-gateway agent-runtime agent-core -type f -name '*.sh' -exec chmod a+x {} +" || true
  local sub
  for sub in agent-gateway/agent_gateway agent-core/openjiuwen \
             jiuwenswarm/docker/jiuwenswarm-ee/web.nginx.conf.template \
             agent-runtime/docker/jiuwenswarm-ee/manager-web.nginx.conf.template; do
    rssh "[ -e '$CODE_BASE/$sub' ] && echo OK" 2>/dev/null | grep -qx OK \
      || die "hostPath 关键路径缺失: $CODE_BASE/$sub（空目录会覆盖镜像内代码）"
  done
}

# jar 上传：大包按 PARALLEL 等分切片并发上传、逐片校验、远端合并后总 SHA256 校验再原子替换；
# 返回 3 表示 jar 内容有更新；重新打包但内容相同不重建动态 Pod。
upload_jar() {
  local jar name fp remote_fp size
  jar="$(java_jar_path)"; name="$(basename "$jar")"
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] upload jar $jar -> $UH:$CODE_BASE/（分片并发 $PARALLEL 路）"; return 3; }
  [ -f "$jar" ] || die "未找到 Java jar: $jar"
  fp="$(sha256sum "$jar" | awk '{print $1}')"
  # Git Bash/MSYS2 下 sha256sum 对含反斜杠的 Windows 路径会在整行前加一个转义用的 '\'，
  # 去掉前导反斜杠，否则与远端 64 位 SHA256 比对必然失败。
  fp="${fp#\\}"
  [ -n "$fp" ] || die "无法计算本地 jar SHA256: $jar"
  remote_fp="$(rssh "sha256sum '$CODE_BASE/$name' 2>/dev/null || true" | awk 'length($1)==64 {print $1; exit}')"
  if [ "$FORCE" != 1 ] && [ "$fp" = "$remote_fp" ]; then
    rssh "mkdir -p '$STATE' && printf '%s\n' '$fp' > '$STATE/java_jar_fp'" || true
    ok "jar 内容未变化（SHA256 相同），跳过上传"; return 0
  fi
  rssh "mkdir -p '$CODE_BASE'" || die "创建远端目录失败"
  size="$(wc -c < "$jar" | tr -d '[:space:]')"

  # 小路数或小 jar：保持单连接流式 + 进度条，避免切片开销
  if [ "$PARALLEL" -le 1 ] || [ "$size" -lt 2097152 ]; then
    progress_stream "$jar" "jar" "$size" | rssh_pipe "cat > '$CODE_BASE/$name'" || die "jar 上传失败"
    rssh "cd '$CODE_BASE' && sha256sum '$name' > SHA256SUMS.txt" || die "jar 校验失败"
    rssh "mkdir -p '$STATE' && printf '%s\n' '$fp' > '$STATE/java_jar_fp'" || true
    ok "jar 已就位：$CODE_BASE/$name"
    return 3
  fi

  # 按并发路数等分（向上取整），一批并发传完，不留批次等待
  local tmp="/tmp/dev-jar-$$" parts_dir="$CODE_BASE/.jar_parts.$$" merged="$CODE_BASE/$name.tmp.$$"
  local chunk=$(( (size + PARALLEL - 1) / PARALLEL )) n
  mkdir -p "$tmp/res" || die "创建分片临时目录失败: $tmp"
  rssh "rm -f '$parts_dir'/* 2>/dev/null; rmdir '$parts_dir' 2>/dev/null; mkdir -p '$parts_dir'" \
    || { _chunk_cleanup "$tmp" "$parts_dir"; die "创建远端分片目录失败"; }

  if ! split -b "$chunk" -d -a 3 "$jar" "$tmp/p-"; then
    _chunk_cleanup "$tmp" "$parts_dir"; die "jar 切片失败"
  fi
  n="$(find "$tmp" -maxdepth 1 -type f -name 'p-*' | wc -l | tr -d '[:space:]')"
  log "jar 分片并发上传：$name（$((size / 1048576)).$(((size * 10 / 1048576) % 10)) MB，分 $n 片，$PARALLEL 路）"

  if ! _upload_chunks "$tmp" "$parts_dir" "$n"; then
    _chunk_cleanup "$tmp" "$parts_dir" "$merged"
    die "jar 分片上传/校验失败（旧 jar 保持不变）"
  fi

  # 远端按定长编号字典序合并 → 总 SHA256 校验 → 原子替换 → 更新 SHA256SUMS.txt
  if ! rssh "cat '$parts_dir'/p-* > '$merged' && \
             m=\$(sha256sum '$merged' | awk '{print \$1}') && \
             [ \"\$m\" = '$fp' ] && \
             mv -f '$merged' '$CODE_BASE/$name' && \
             (cd '$CODE_BASE' && sha256sum '$name' > SHA256SUMS.txt) && \
             rm -f '$parts_dir'/* && rmdir '$parts_dir'"; then
    _chunk_cleanup "$tmp" "$parts_dir" "$merged"
    die "jar 分片合并校验失败（旧 jar 保持不变）"
  fi
  _chunk_cleanup "$tmp" ""
  rssh "mkdir -p '$STATE' && printf '%s\n' '$fp' > '$STATE/java_jar_fp'" || true
  ok "jar 已就位：$CODE_BASE/$name"
  return 3
}

# 按本地 .env.custom 渲染当前 ns 的部署配置，路径指向该 ns 的源码目录
render_env() {
  local src="$ROOT/.env.custom" tmp="/tmp/dev-env-$$.custom" img="${AGENTSERVER_IMAGE:-$JAVA_BASE_IMAGE}" jar_name
  [ -f "$src" ] || die "缺少 $src"
  jar_name="$(java_jar_name)"
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 生成远端配置 $ENV_FILE（REMOTE_DIR=$REMOTE_DIR CODE_BASE=$CODE_BASE AGENTSERVER_IMAGE=$img JAVA_JAR_NAME=$jar_name WEB_NODE_PORT=${WEB_NODE_PORT:-auto} MANAGER_WEB_NODE_PORT=${MANAGER_WEB_NODE_PORT:-auto}）"; return 0; }
  sed -e "s|^NAMESPACE=.*|NAMESPACE=$NS|" \
      -e "s|^#[[:space:]]*NAMESPACE=.*|NAMESPACE=$NS|" \
      -e "s|^MODE=.*|MODE=dev|" \
      -e "s|^AGENTSERVER_IMAGE=.*|AGENTSERVER_IMAGE=\"$img\"|" \
      -e "s|^SWARM_CODE_PATH=.*|SWARM_CODE_PATH=\"$CODE_BASE/jiuwenswarm\"|" \
      -e "s|^GATEWAY_CODE_PATH=.*|GATEWAY_CODE_PATH=\"$CODE_BASE/agent-gateway\"|" \
      -e "s|^RUNTIME_CODE_PATH=.*|RUNTIME_CODE_PATH=\"$CODE_BASE/agent-runtime\"|" \
      -e "s|^CORE_CODE_PATH=.*|CORE_CODE_PATH=\"$CODE_BASE/agent-core\"|" \
      -e "s|^IS_MOUNT_WEB_CODE=.*|IS_MOUNT_WEB_CODE=true|" \
      -e "s|^IS_MOUNT_MANAGER_WEB_CODE=.*|IS_MOUNT_MANAGER_WEB_CODE=true|" \
      -e '/^REMOTE_DIR=/d' -e '/^CODE_BASE=/d' -e '/^JAVA_JAR_NAME=/d' \
      -e '/^WEB_NODE_PORT=/d' -e '/^MANAGER_WEB_NODE_PORT=/d' \
      "$src" > "$tmp"
  # 供官方模板 <<REMOTE_DIR>> / <<CODE_BASE>> / <<JAVA_JAR_NAME>> 占位符替换
  printf 'REMOTE_DIR="%s"\nCODE_BASE="%s"\nJAVA_JAR_NAME="%s"\n' "$REMOTE_DIR" "$CODE_BASE" "$jar_name" >> "$tmp"
  # 多 NS 同服务器时各 NS 固定不同端口，避免自动分配竞态；留空则由官方 deploy.sh 自动选择
  [ -z "$WEB_NODE_PORT" ] || printf 'WEB_NODE_PORT="%s"\n' "$WEB_NODE_PORT" >> "$tmp"
  [ -z "$MANAGER_WEB_NODE_PORT" ] || printf 'MANAGER_WEB_NODE_PORT="%s"\n' "$MANAGER_WEB_NODE_PORT" >> "$tmp"
  rssh_pipe "cat > '$ENV_FILE'" < "$tmp" || { rm -f "$tmp"; die "写入远端配置失败"; }
  rm -f "$tmp"
  ok "远端配置已生成：$ENV_FILE"
}

# hostPath 模型兜底配置；真实配置不覆盖，占位配置可由播种参数补齐
render_java_config() {
  local src="$ROOT/agentserver-config.yaml.template" dst="$REMOTE_DIR/config/$NS/agentserver-config.yaml"
  local tmp="/tmp/dev-java-config-$$.yaml" line rc
  [ -f "$src" ] || die "缺少 $src"
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 检查/生成 $dst（播种参数只写目标服务器，不回显）"; return 0; }

  if rssh "[ -s '$dst' ] && echo OK" 2>/dev/null | grep -qx OK; then
    if ! rssh "grep -q '<<API_KEY>>' '$dst' && echo NEED" 2>/dev/null | grep -qx NEED; then
      ok "模型配置已存在，保留：$dst"
      return 0
    fi
    [ "$SEED" = 1 ] || { warn "模型配置仍为占位符，请填真实 key 或配置播种参数：$dst"; return 0; }
    log "用播种模型参数补齐占位配置"
  fi

  rssh "mkdir -p '$REMOTE_DIR/config/$NS'" || die "创建远端配置目录失败"
  if [ "$SEED" = 1 ]; then
    # 用 Bash 字符串替换，避免模型 key 出现在本地 sed 命令参数中。
    ( umask 077
      while IFS= read -r line || [ -n "$line" ]; do
        line="${line//<<MODEL_NAME>>/"$SEED_MODEL_NAME"}"
        line="${line//<<API_BASE>>/"$SEED_API_BASE"}"
        line="${line//<<API_KEY>>/"$SEED_API_KEY"}"
        printf '%s\n' "$line"
      done < "$src" > "$tmp"
    ) || die "生成模型配置失败"
    rc=0
    rssh_pipe "cat > '$dst'" < "$tmp" || rc=$?
    rm -f "$tmp"
    [ "$rc" -eq 0 ] || die "写入模型配置失败"
  else
    rssh_pipe "cat > '$dst'" < "$src" || die "写入模型配置失败"
    warn "请填写真实模型配置（api_base / api_key / model_name），或在 dev.conf 启用播种：$dst"
  fi
  ok "模型兜底配置已就位：$dst"
}

# Java AgentServer 动态 Pod 以 java -jar 启动，镜像须含 JDK 21
check_java_image() {
  local img="${AGENTSERVER_IMAGE:-$JAVA_BASE_IMAGE}"
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 检查远端镜像 $img"; return 0; }
  if rssh "ctr -n k8s.io images ls -q 2>/dev/null | grep -Fxq '$img' && echo OK" 2>/dev/null | grep -qx OK; then
    ok "Java 运行镜像已就绪：$img"
  else
    die "远端缺少 Java 运行镜像 $img（jar 启动需 JDK 21；本脚本不含镜像上传，请先导入或在 dev.conf 指定 AGENTSERVER_IMAGE）"
  fi
}

restart_comps() { # <组件名...>（对应 jiuwenswarm-<组件>）
  local c
  for c in "$@"; do
    rssh "kubectl -n '$NS' rollout restart deploy/jiuwenswarm-$c >/dev/null 2>&1 \
          || kubectl -n '$NS' rollout restart sts/jiuwenswarm-$c >/dev/null 2>&1 || true"
  done
}

# hostPath jar 被 JVM 持有，须删动态 Pod 让 runtime 按新 jar 重建（按 ns 隔离）
restart_dynamic_java() {
  local pod owner
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 重建 $NS 动态 Java Pod"; return 0; }
  while IFS= read -r pod; do
    [ -n "$pod" ] || continue
    owner="$(rssh "kubectl -n '$NS' get pod '$pod' -o jsonpath='{.metadata.labels.statefulset\\.kubernetes\\.io/pod-name}' 2>/dev/null" || true)"
    [ -z "$owner" ] || continue
    rssh "kubectl -n '$NS' delete pod '$pod' --wait=false >/dev/null" || warn "删除动态 Pod $pod 失败"
  done < <(rssh "kubectl -n '$NS' get pod -l jiuwenswarm-component=agentserver -o jsonpath='{range .items[*]}{.metadata.name}{\"\\n\"}{end}' 2>/dev/null")
}

# 官方 deploy.sh up 只做 import_defaults 写管理面 DB；补 config_sync 刷新运行面 pod_spec 与路由快照
sync_runtime_config() {
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] config_sync $NS"; return 0; }
  local conf_file="${REMOTE_CONF_DIR:-$DEPLOY_DIR/conf}/agentserver.json"
  # 首次部署时 NS 尚未拉起、模板未渲染，跳过下发而不中断源码上传流程
  if ! rssh "[ -s '$conf_file' ] && kubectl -n '$NS' get pod -l app=jiuwenswarm-agent-runtime -o name >/dev/null 2>&1 && echo OK" 2>/dev/null | grep -qx OK; then
    warn "config_sync 跳过：$NS 尚未完成部署（请先执行 bash dev.sh up --only env）"
    return 0
  fi
  local check_py='import json,sys; p,ns,base=sys.argv[1],sys.argv[2],sys.argv[3]; d=json.load(open(p)); ts=d.get("rawdata",{}).get("templates",[]); assert ts, "no templates"; assert ts[0].get("namespace")==ns, "namespace mismatch: %s != %s" % (ts[0].get("namespace"), ns); paths=[(v.get("hostPath") or {}).get("path","") for v in ts[0].get("volumes",[])]; assert any(x.startswith(base) for x in paths), "hostPath not under %s" % base'
  rssh "python3 -c '$check_py' '$conf_file' '$NS' '$CODE_BASE'" \
    || die "config_sync 中止：$conf_file 不属于 $NS（请先执行 bash dev.sh up --only env 重新渲染）"
  rssh "cd '$DEPLOY_DIR' && \
        { [ ! -f '$CODE_BASE/SHA256SUMS.txt' ] || (cd '$CODE_BASE' && sha256sum -c SHA256SUMS.txt); } && \
        [ -s '$conf_file' ] && \
        POD=\$(kubectl -n '$NS' get pod -l app=jiuwenswarm-agent-runtime -o jsonpath='{.items[0].metadata.name}') && \
        [ -n \"\$POD\" ] && \
        kubectl exec -i -n '$NS' \"\$POD\" -- python3 -c '
import sys, urllib.request, urllib.error
data = sys.stdin.read()
req = urllib.request.Request(\"http://127.0.0.1:8091/api/session/config_sync\",
    data=data.encode(\"utf-8\"), headers={\"Content-Type\": \"application/json\"}, method=\"POST\")
try:
    with urllib.request.urlopen(req, timeout=90) as r:
        print(\"[dev] config_sync HTTP\", r.status)
except urllib.error.HTTPError as e:
    print(\"[dev] config_sync HTTP\", e.code, e.read().decode(\"utf-8\", \"replace\")[:500], file=sys.stderr)
    sys.exit(1)
' < '$conf_file'" || die "config_sync 下发失败（缺 runtime Pod 或 $conf_file）"
  ok "config_sync 已下发：$NS（$conf_file）"
}

# 管理面播种：实例、模型、Agent/运行时模板、用户组织授权与集群配置版本下发（幂等）
run_seed() {
  [ "$SEED" = 1 ] || return 0
  [ "$DRY_RUN" = 1 ] && { echo "[dry-run] 播种 $NS（模型 $SEED_MODEL_NAME/$SEED_MODEL_ID，API key 不回显）"; return 0; }
  log "播种 namespace=$NS（实例/模型/Agent/运行时模板/用户组织授权/集群配置下发）"
  local base model_id model_name admin_user admin_pass
  base="$(sh_quote "$SEED_API_BASE")"
  model_id="$(sh_quote "$SEED_MODEL_ID")"
  model_name="$(sh_quote "$SEED_MODEL_NAME")"
  admin_user="$(sh_quote "$SEED_ADMIN_USER")"
  admin_pass="$(sh_quote "$SEED_ADMIN_PASSWORD")"
  # key 经 stdin 传入远端环境变量，不写入远端文件、不出现在命令行或 dry-run 输出
  printf '%s\n' "$SEED_API_KEY" | rssh_pipe "cd '$DEPLOY_DIR' && \
    IFS= read -r SEED_API_KEY && export SEED_API_KEY && \
    IDENTITY_IP=\$(kubectl -n '$NS' get svc jiuwenswarm-identity -o jsonpath='{.spec.clusterIP}') && \
    MANAGER_IP=\$(kubectl -n '$NS' get svc jiuwenswarm-manager-server -o jsonpath='{.spec.clusterIP}') && \
    [ -n \"\$IDENTITY_IP\" ] && [ -n \"\$MANAGER_IP\" ] && \
    python3 k8s_seed.py --identity \"http://\${IDENTITY_IP}:8770\" \
      --manager \"http://\${MANAGER_IP}:8765\" --ns '$NS' \
      --admin-user $admin_user --admin-password $admin_pass \
      --api-base $base --model-id $model_id --model-name $model_name" \
    || die "播种失败：请检查 identity/manager-server 是否 Ready，以及模型配置是否有效"
  ok "播种完成：$NS"
}

# ---------- 命令 ----------

# 管理员统一操作：上传官方部署工具；与开发侧 deploy.sh 共用同一把服务端 flock，避免脚本被覆盖时读到半截
cmd_tool() {
  [ "$TOOL_CMD" = up ] || die "用法: bash dev.sh tool up"
  log "统一更新部署工具 -> $UH:$DEPLOY_DIR（服务端 flock 串行）"
  sync_tool
  ok "部署工具更新完成"
}

cmd_up() {
  if [ "$DRY_RUN" != 1 ]; then
    rssh "[ -x '$DEPLOY_DIR/deploy.sh' ] && echo OK" 2>/dev/null | grep -qx OK \
      || die "部署工具未就位，请先由管理员执行 bash dev.sh tool up"
  fi
  log "namespace=$NS -> $UH:$CODE_BASE"
  log "部署工具目录=$DEPLOY_DIR"
  log "渲染产物目录=$REMOTE_CONF_DIR"
  log "更新范围=$UPDATE_ONLY"

  # 1. 只构建所选内容；--skip-build 可复用现有 dist/jar。
  if [ "$DRY_RUN" != 1 ]; then
    if want_update dist; then
      build_web_dist "$SWARM_SRC/jiuwenswarm/channels/web/frontend" "用户面 web" "dist_web"
      build_web_dist "$RUNTIME_SRC/applications/manager/manager_web" "管理面 manager-web" "dist_manager"
    fi
    if want_update jar && [ "$SKIP_BUILD" = 0 ]; then build_java_jar; fi
  fi
  rssh "mkdir -p '$STATE'" || die "创建远端状态目录失败"

  # 2. 开发侧渲染本 NS 配置；仅工具包上传由管理员 tool up 统一完成。
  if want_update env; then
    check_java_image
    render_env
    render_java_config
  elif [ "$DRY_RUN" != 1 ]; then
    rssh "kubectl -n '$NS' get deploy jiuwenswarm-agent-runtime >/dev/null 2>&1 && echo OK" 2>/dev/null \
      | grep -qx OK || die "namespace $NS 尚未完整部署；首次部署请先执行 bash dev.sh up（或 --only env）"
  fi

  # 3. 按范围流式增量同步（多仓并发），收集实际变化的固定组件。
  local repos=(
    "SWARM_SRC|jiuwenswarm|web-server web agentserver"
    "GATEWAY_SRC|agent-gateway|gateway"
    "RUNTIME_SRC|agent-runtime|runtime identity manager-server manager-web"
    "CORE_SRC|agent-core|gateway runtime"
  )
  local item var dir comps src rc=0
  local -a sync_tasks=()
  if want_update python; then
    for item in "${repos[@]}"; do
      IFS='|' read -r var dir comps <<< "$item"
      src="${!var}"
      sync_tasks+=("$src|$CODE_BASE/$dir|$dir|$comps")
    done
  fi
  if want_update dist; then
    sync_tasks+=("$SWARM_SRC/jiuwenswarm/channels/web/frontend/dist|$CODE_BASE/jiuwenswarm/jiuwenswarm/channels/web/frontend/dist|dist_web|web web-server")
    sync_tasks+=("$RUNTIME_SRC/applications/manager/manager_web/dist|$CODE_BASE/agent-runtime/applications/manager/manager_web/dist|dist_manager|manager-web")
  fi
  sync_dirs_parallel "${sync_tasks[@]}" || die "源码同步失败"
  local changed_comps="$SYNC_CHANGED_COMPS"
  want_update python && fix_crlf

  local jar_updated=0
  if want_update jar; then
    rc=0; upload_jar || rc=$?
    [ "$rc" -eq 3 ] && jar_updated=1
  fi

  # 4. 源码与 jar 落盘后再执行官方 deploy.sh，首次部署的 hostPath 前置校验才能通过；
  #    共用服务端 .tool.lock，避免与管理员 tool up 工具上传交叉。
  if want_update env; then
    rtool "cd '$DEPLOY_DIR' && DEPLOY_CONF_DIR='$REMOTE_CONF_DIR' DEPLOY_ENV_FILE='$ENV_FILE' ./deploy.sh -n '$NS' up" \
      || die "启动 namespace 失败（up）"
    rtool "cd '$DEPLOY_DIR' && DEPLOY_CONF_DIR='$REMOTE_CONF_DIR' DEPLOY_ENV_FILE='$ENV_FILE' ./deploy.sh -n '$NS' manager up" \
      || die "启动管理面失败（manager up）"
    rtool "cd '$DEPLOY_DIR' && DEPLOY_CONF_DIR='$REMOTE_CONF_DIR' DEPLOY_ENV_FILE='$ENV_FILE' ./deploy.sh -n '$NS' up runtime" \
      || warn "默认运行时模板导入失败，可在管理面手工导入 $REMOTE_CONF_DIR/agentserver.json"
  fi
  local uniq
  uniq="$(echo $changed_comps | tr ' ' '\n' | LC_ALL=C sort -u | tr '\n' ' ')"
  [ -n "$(echo "$uniq" | tr -d '[:space:]')" ] && restart_comps $uniq
  if want_update env || want_update jar; then sync_runtime_config; fi
  [ "$jar_updated" -eq 1 ] && restart_dynamic_java

  # 播种只在含 env 范围的 up 执行（各 NS 使用自己的 dev.conf 播种参数）。
  if want_update env; then run_seed; fi
  ok "namespace=$NS 更新完成（范围：$UPDATE_ONLY）"
  cmd_status
}

cmd_status() {
  rssh "kubectl -n '$NS' get pods -o wide"
  rssh "kubectl get svc -n '$NS' | grep -E 'NodePort|NAME' || true"
}

main() {
  CMD="up"
  load_conf
  apply_defaults
  parse_args "$@"
  DEPLOY_DIR="$REMOTE_DIR/jiuwenswarm-ee"
  REMOTE_CONF_DIR="$DEPLOY_DIR/conf/$NS"
  CODE_BASE="${CODE_ROOT:-$REMOTE_DIR/code}/$NS"
  STATE="$REMOTE_DIR/.sync_state/$NS"
  ENV_FILE="$REMOTE_DIR/.env.$NS"
  TOOL_LOCK="$REMOTE_DIR/.tool.lock"
  setup_ssh
  case "$CMD" in
    up)     cmd_up ;;
    tool)   cmd_tool ;;
    down)   rdep "DEPLOY_ENV_FILE='$ENV_FILE' ./deploy.sh -n '$NS' down" ;;
    status) cmd_status ;;
  esac
}

# 允许测试仅加载函数；直接执行脚本时行为不变。
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
