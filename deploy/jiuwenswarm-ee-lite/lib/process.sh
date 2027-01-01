# jiuwenswarm-ee-lite-shell 公共函数

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=../config/env.sh
source "$ROOT/config/env.sh"

# 宿主环境检测(MSYS/Git Bash = Windows 侧;Linux 容器直接 POSIX 路径)
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) _SHELL_WINDOWS=1 ;;
  *) _SHELL_WINDOWS=0 ;;
esac
# 路径转原生格式(Windows 下转混合斜杠,Linux 原样)
_to_native() {
  if (( _SHELL_WINDOWS )); then cygpath -m "$1"; else printf '%s' "$1"; fi
}

# venv 解释器路径:Windows venv 布局 = Scripts/python.exe,Linux = bin/python。
# 以实际存在优先(卷跨平台复用时自适应),都没有则按平台缺省(供"不存在"报错)。
venv_python() {
  local dir="$1" p
  for p in "$dir/bin/python" "$dir/Scripts/python.exe"; do
    [[ -f "$p" ]] && { printf '%s' "$p"; return 0; }
  done
  if (( _SHELL_WINDOWS )); then printf '%s/Scripts/python.exe' "$dir"; else printf '%s/bin/python' "$dir"; fi
}

LOG_DIR="$LOG_DIR"; PID_DIR="$PID_DIR"; DATA_DIR="$DATA_DIR"
mkdir -p "$LOG_DIR" "$PID_DIR" "$DATA_DIR"

# ---- 日志 ----
info()  { printf '\033[32m[info]\033[0m  %s\n' "$*"; }
warn()  { printf '\033[33m[warn]\033[0m  %s\n' "$*"; }
fail()  { printf '\033[31m[fail]\033[0m  %s\n' "$*"; }
step()  { printf '\033[36m[step]\033[0m  %s\n' "$*"; }

# ---- 清理失效的 CA 证书环境变量 ----
# httpx/requests 初始化 HTTPTransport 时就调用 ssl.create_default_context(),
# 只要 SSL_CERT_FILE 指向不存在的文件,连 http://127.0.0.1 本地请求都会直接崩
# (FileNotFoundError)。Anaconda/Cmder 等终端可能预设失效路径,这里统一忽略,
# 回退到 Python 默认 CA;指向真实文件时保留不动。
for _ca_var in SSL_CERT_FILE SSL_CERT_DIR REQUESTS_CA_BUNDLE CURL_CA_BUNDLE; do
  _ca_val="${!_ca_var:-}"
  if [[ -n "$_ca_val" && ! -e "$_ca_val" ]]; then
    warn "环境变量 $_ca_var 指向不存在的路径($_ca_val),已忽略"
    unset "$_ca_var"
  fi
done
unset _ca_var _ca_val

# ---- 并行任务:par_run <name> <logfile> <cmd...>;par_wait 汇总结果 ----
_PAR_PIDS=(); _PAR_NAMES=(); _PAR_LOGS=(); PAR_FAILED=()

par_run() {
  local name="$1" log="$2"; shift 2
  (
    "$@" >>"$log" 2>&1
    rc=$?
    echo "$rc" > "$log.exit"
    exit "$rc"   # 子 shell 必须带原退出码退出——否则 par_wait 永远把失败当成功
  ) &
  _PAR_PIDS+=($!); _PAR_NAMES+=("$name"); _PAR_LOGS+=("$log")
}

par_wait() {
  local rc=0 i
  for i in "${!_PAR_PIDS[@]}"; do
    local pid="${_PAR_PIDS[$i]}" name="${_PAR_NAMES[$i]}" log="${_PAR_LOGS[$i]}"
    if wait "$pid"; then
      info "[$name] 完成"
    else
      local ec; ec=$(cat "$log.exit" 2>/dev/null || echo '?')
      fail "[$name] 失败 exit=$ec (日志: $log)"; PAR_FAILED+=("$name"); rc=1
    fi
  done
  _PAR_PIDS=(); _PAR_NAMES=(); _PAR_LOGS=()
  return $rc
}

# 串行执行变体(与 par_run 同签名):立即执行并汇报,失败计入 PAR_FAILED
run_sync() {
  local name="$1" log="$2"; shift 2
  if "$@" >>"$log" 2>&1; then
    info "[$name] 完成"
  else
    fail "[$name] 失败 (日志: $log)"; PAR_FAILED+=("$name")
  fi
}

par_has_failed() { ((${#PAR_FAILED[@]} > 0)); }

# ---- 服务进程:spawn <name> <pidfile> <logfile> <cmd...> ----
spawn() {
  local name="$1" pidfile="$2" log="$3"; shift 3
  (
    "$@" >>"$log" 2>&1
  ) &
  echo $! > "$pidfile"
  info "[$name] 已拉起 pid=$(cat "$pidfile") 日志=$log"
}

# ---- 启动前检查端口是否已被其它进程占用 ----
# healthz 只能证明“端口上有一个实例”，不能证明它是本次 spawn 的新实例。
# 端口被旧进程占用时继续启动会形成 PID 文件指向新实例、实际请求落到旧实例
# 的假成功；这里显式拒绝，让调用方先执行 90-stop.sh。
port_in_use() {
  local port="$1"
  if command -v python >/dev/null 2>&1; then
    python - "$port" <<'PY'
import socket
import sys

s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.settimeout(0.5)
try:
    sys.exit(0 if s.connect_ex(("127.0.0.1", int(sys.argv[1]))) == 0 else 1)
finally:
    s.close()
PY
    return $?
  fi
  local code
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 1 \
    "http://127.0.0.1:$port/healthz" 2>/dev/null || true)
  [[ "$code" != "000" && -n "$code" ]]
}

# ---- 就绪等待:wait_http <url> <timeout_sec> <name> ----
wait_http() {
  local url="$1" timeout="$2" name="${3:-$url}" i
  for i in $(seq 1 "$timeout"); do
    local code
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$url" 2>/dev/null)
    if [[ "$code" =~ ^[23] ]]; then
      info "[$name] 就绪 ($url → $code)"
      return 0
    fi
    sleep 1
  done
  fail "[$name] 就绪超时 ${timeout}s: $url"
  return 1
}

# ---- 按服务名停进程(读 pidfile + 按命令行签名树杀) ----
# pidfile 记录的是 MSYS/包装层 pid,对原生 python 进程不可靠(Windows 上
# kill 只达包装层,Linux 上也无树杀语义)——统一走 psutil 树杀
# (tools/kill_tree.py,按命令行签名匹配服务进程,连同子孙一起终止,
# Windows Git Bash 与 Linux 容器通用),再补一刀 pidfile 清理。
# 第 3 参数 = 该服务的命令行签名(见 tools/status_data.py SIGS 表)。
kill_pidfile() {
  local name="$1" pidfile="$2" sig="$3"
  if [[ -n "${sig:-}" && -n "${VENV_JIUWENCLAW_PY:-}" && -f "${VENV_JIUWENCLAW_PY}" \
        && -f "$ROOT/tools/kill_tree.py" ]]; then
    "$VENV_JIUWENCLAW_PY" "$ROOT/tools/kill_tree.py" "$sig" \
      | while IFS= read -r line; do info "[$name] $line"; done
  else
    warn "[$name] psutil 树杀不可用(venv 未同步),仅清 pidfile——如有原生残留请手动处理"
  fi
  local pid
  pid=$(cat "$pidfile" 2>/dev/null) || return 0
  [[ -z "$pid" ]] && return 0
  if kill "$pid" 2>/dev/null; then
    info "[$name] 已停止 pid=$pid"
  fi
  rm -f "$pidfile"
}

# ---- 启动版本说明:打印并追加记录各仓实际分支/commit(终端 + run/logs/startup.log) ----
# dev 模式显示本地检出分支;product 模式应与下方预期分支一致。
log_repo_versions() {
  local ts mode impl item name dir br commit
  ts="$(date '+%Y-%m-%d %H:%M:%S')"
  mode="${MODE:-product}"
  impl="${AGENT_SERVER_IMPLEMENTATION:-python}"
  {
    printf '[%s] [step] 代码版本: MODE=%s AGENT=%s | product 分支: agent-runtime/agent-gateway/jiuwenswarm/agent-core-java=develop, agent-runtime-java=%s\n' \
      "$ts" "$mode" "$impl" "${JAVA_AGENT_BRANCH:-feat-workswarm}"
    for item in \
      "agent-runtime|$REPO_RUNTIME" \
      "agent-gateway|$REPO_GATEWAY" \
      "jiuwenswarm|$REPO_JIUWENCLAW" \
      "agent-runtime-java|${JAVA_RUNTIME_CODE_PATH:-}" \
      "agent-core-java|${AGENT_CORE_CODE_PATH:-}"; do
      name="${item%%|*}"; dir="${item#*|}"
      if [[ -n "$dir" && -d "$dir/.git" ]]; then
        br="$(git -C "$dir" rev-parse --abbrev-ref HEAD 2>/dev/null || printf '?')"
        commit="$(git -C "$dir" rev-parse --short HEAD 2>/dev/null || printf '?')"
        printf '[%s] [info]   %-18s branch=%-16s commit=%-9s dir=%s\n' \
          "$ts" "$name" "$br" "$commit" "$dir"
      else
        printf '[%s] [warn]   %-18s 非 git 检出: %s\n' "$ts" "$name" "${dir:-未设置}"
      fi
    done
  } | tee -a "$LOG_DIR/startup.log"
}
