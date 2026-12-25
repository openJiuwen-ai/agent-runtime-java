#!/usr/bin/env bash
# 构建 Java Agent Server;仅 AGENT_SERVER_IMPLEMENTATION=java 时需要。
# 构建前回收运行中的 Java Pod:它们把旧 jar 映射在内存里,直接覆盖 jar 会让存活 Pod
# 报 NoClassDefFoundError(500)。先杀掉 Pod,Runtime 会在下一个会话用新 jar 重新拉起。
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"
source "$PID_DIR/venvs.env" 2>/dev/null || true

[[ "$AGENT_SERVER_IMPLEMENTATION" == "java" ]] || { info "Python Agent Server:跳过 Java 构建"; exit 0; }
[[ -d "$JAVA_RUNTIME_CODE_PATH" ]] || { fail "Java 源码目录不存在:$JAVA_RUNTIME_CODE_PATH"; exit 1; }
[[ -n "$JAVA_HOME" ]] && export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"

# ---- 增量判断:源码未变且 jar 与指纹基线都在,直接跳过(不回收 Pod、不跑 Maven) ----
# 指纹只覆盖 Maven 实际构建范围(根 pom.xml + service/ 下源码/资源),对应
# `-pl service/agent-service-server -am`;排除部署树 run/ 运行产物(它也在本仓内)、
# target 与 flatten POM。用 mtime(纳秒)+size 列表哈希,约 1s 完成。
JAVA_FINGERPRINT_FILE="$RUN_DIR/java/.source-fingerprint"
java_source_fingerprint() {
  local dir="$1"
  (cd "$dir" || exit 1
   find . -maxdepth 1 -name 'pom.xml' -printf '%p %s %T@\n'
   find service -type f \
      \( -name '*.java' -o -name 'pom.xml' -o -name '*.properties' \
         -o -name '*.yml' -o -name '*.yaml' -o -name '*.xml' -o -name '*.json' \) \
      -not -path '*/target/*' -not -path '*/.git/*' \
      -not -name '.flattened-pom.xml' \
      -printf '%p %s %T@\n'
  ) | LC_ALL=C sort | sha256sum | awk '{print $1}'
}
FP="$(java_source_fingerprint "$JAVA_RUNTIME_CODE_PATH")"

# ---- agent-core-java(Maven 依赖 com.openjiuwen:agent-core-java) ----
# dev 与 product 统一按 core 源码指纹增量构建,与 agent-runtime-java 行为一致:
# 源码变了就 mvn install 到本地 m2,并强制重建 Agent Server JAR(避免只更新 m2
# 而主 jar 仍用旧依赖);源码未变则跳过(不跑 Maven)。
# BUILD_AGENT_CORE=1 可忽略指纹基线强制重装(仅调试时用)。
CORE_FINGERPRINT_FILE="$RUN_DIR/java/.core-source-fingerprint"
core_source_fingerprint() {
  local dir="$1"
  (cd "$dir" || exit 1
   find . -maxdepth 1 -name 'pom.xml' -printf '%p %s %T@\n'
   find core retrieval memory -type f \
      \( -name '*.java' -o -name 'pom.xml' -o -name '*.properties' \
         -o -name '*.yml' -o -name '*.yaml' -o -name '*.xml' -o -name '*.json' \) \
      -not -path '*/target/*' -not -path '*/.git/*' \
      -not -name '.flattened-pom.xml' \
      -printf '%p %s %T@\n' 2>/dev/null
  ) | LC_ALL=C sort | sha256sum | awk '{print $1}'
}
FORCE_MAIN_BUILD=0
if [[ -d "$AGENT_CORE_CODE_PATH" ]]; then
  CORE_FP="$(core_source_fingerprint "$AGENT_CORE_CODE_PATH")"
  AGENT_CORE_VERSION="$(sed -n 's/.*<agent-core.version>\([^<]*\)<\/agent-core.version>.*/\1/p' "$JAVA_RUNTIME_CODE_PATH/pom.xml" | head -1)"
  : "${AGENT_CORE_VERSION:=0.1.19}"
  CORE_M2_JAR="$HOME/.m2/repository/com/openjiuwen/agent-core-java/$AGENT_CORE_VERSION/agent-core-java-$AGENT_CORE_VERSION.jar"
  if [[ "${BUILD_AGENT_CORE:-0}" != "1" ]] \
     && [[ -f "$CORE_M2_JAR" && -f "$CORE_FINGERPRINT_FILE" ]] \
     && [[ "$(tr -d '[:space:]' < "$CORE_FINGERPRINT_FILE")" == "$CORE_FP" ]]; then
    info "agent-core-java 源码未变,跳过 core 安装 (指纹 ${CORE_FP:0:12})"
  else
    step "Maven 构建并安装 agent-core-java $AGENT_CORE_VERSION 到本地 m2"
    "$MAVEN_CMD" -f "$AGENT_CORE_CODE_PATH/pom.xml" install -DskipTests || exit 1
    printf '%s\n' "$CORE_FP" > "$CORE_FINGERPRINT_FILE.tmp" && mv -f "$CORE_FINGERPRINT_FILE.tmp" "$CORE_FINGERPRINT_FILE"
    info "agent-core-java 已记录指纹 ${CORE_FP:0:12}"
    FORCE_MAIN_BUILD=1
  fi
else
  warn "agent-core-java 源码目录不存在:$AGENT_CORE_CODE_PATH,跳过 core 安装"
fi

if (( ! FORCE_MAIN_BUILD )) && [[ -f "$JAVA_AGENT_JAR" && -f "$JAVA_FINGERPRINT_FILE" ]] \
   && [[ "$(tr -d '[:space:]' < "$JAVA_FINGERPRINT_FILE")" == "$FP" ]]; then
  info "Java 源码未变,跳过 JAR 构建: $JAVA_AGENT_JAR (指纹 ${FP:0:12})"
  exit 0
fi
info "Java 源码指纹变化或尚无基线 (${FP:0:12}),开始构建"

step "回收运行中的 Java Pod(避免覆盖存活 Pod 正在加载的 jar)"
if [[ -x "${VENV_JIUWENCLAW_PY:-}" ]]; then
  # 与 90-stop.sh 一致:子先父后树杀,避免 p.kill() 只杀 launcher 父进程留下 java.exe
  "$VENV_JIUWENCLAW_PY" "$ROOT/tools/kill_tree.py" \
    "jiuwenswarm.server.app_agentserver" \
    "java_agent_launcher.py" \
    "agent-lite-server.jar" \
    | while IFS= read -r line; do info "[sweep] $line"; done
else
  warn "未找到 VENV_JIUWENCLAW_PY(run/pids/venvs.env 尚未生成),跳过 Pod 回收;若有存活 Pod 请在构建后重启 runtime"
fi

mkdir -p "$(dirname "$JAVA_AGENT_JAR")"
step "Maven 构建 Agent Server(JDK ${JAVA_HOME:-系统默认})"
"$MAVEN_CMD" -f "$JAVA_RUNTIME_CODE_PATH/pom.xml" \
  -pl service/agent-service-server -am install -DskipTests || exit 1
jar="$JAVA_RUNTIME_CODE_PATH/service/agent-service-server/target/agent-service-server-0.1.6.jar"
[[ -f "$jar" ]] || { fail "未生成:$jar"; exit 1; }
cp "$jar" "$JAVA_AGENT_JAR" || exit 1
printf '%s\n' "$FP" > "$JAVA_FINGERPRINT_FILE.tmp" && mv -f "$JAVA_FINGERPRINT_FILE.tmp" "$JAVA_FINGERPRINT_FILE"
info "Java Agent Server:$JAVA_AGENT_JAR (指纹 ${FP:0:12} 已记录)"

# 回收 Pod 只杀了子进程;Runtime 的会话→Pod 路由表仍指向已死的 Pod,不会自动重建
# (表现为 route deadline exceeded)。必须重启 Runtime 清路由,下个会话才用新 jar 拉起新 Pod。
if [[ "${LITE_SKIP_RUNTIME_RESTART:-0}" == "1" ]]; then
  info "由 30-start.sh 统一拉起 Runtime"
elif [[ -f "$PID_DIR/runtime.pid" ]] && kill -0 "$(cat "$PID_DIR/runtime.pid" 2>/dev/null)" 2>/dev/null; then
  info "检测到 Runtime 存活,重启它以清掉指向旧 Pod 的路由(新 jar 才生效)"
  source "$PID_DIR/venvs.env" 2>/dev/null || true
  source "$ROOT/lib/services.sh"
  init_service_paths
  kill_pidfile runtime "$PID_DIR/runtime.pid" "agent_runtime.cli"
  start_runtime
  wait_http "http://127.0.0.1:$PORT_RUNTIME/healthz" 60 runtime || exit 1
else
  info "Runtime 未运行;下次 30-start.sh 启动后,首个会话即用新 jar 拉起新 Pod"
fi
