#!/usr/bin/env bash
# 并行确保 runtime / gateway / jiuwenswarm / agent-memory 与(Java 实现下)agent-runtime-java / agent-core-java 就位
# (缺则克隆,在则更新到分支最新;product 分支见 config/env.sh)
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

GIT_ENV=(GIT_LFS_SKIP_SMUDGE=1)

ensure_repo() {
  local name="$1" dir="$2" url="$3" branch="$4"
  if [[ -d "$dir/.git" ]]; then
    git -C "$dir" config core.longpaths true
    git -C "$dir" remote set-url origin "$url"
    par_run "update:$name" "$LOG_DIR/repos-$name.log" \
      bash -c "cd '$dir' && GIT_LFS_SKIP_SMUDGE=1 git fetch --depth 1 origin '$branch' && git reset --hard FETCH_HEAD"
  elif [[ -d "$dir" ]]; then
    warn "[$name] 目录已存在但不是 git 仓: $dir(跳过克隆,请人工处理)"
  else
    par_run "clone:$name" "$LOG_DIR/repos-$name.log" \
      bash -c "GIT_LFS_SKIP_SMUDGE=1 git clone --depth 1 -b '$branch' '$url' '$dir' && git -C '$dir' config core.longpaths true"
  fi
}

step "并行准备服务仓(缺则克隆,在则更新;dev 检出跳过)"
mkdir -p "$RUN_DIR/repos"

# dev 模式(.env.custom:MODE=dev + 对应 *_CODE_PATH)的仓直接使用开发检出,
# 不做克隆/更新——开发者对检出的分支/改动全权负责。
prepare_repo() {
  local name="$1" dir="$2" url="$3" branch="$4" dev="$5"
  if (( dev )); then
    info "[$name] dev 模式:使用开发检出 $dir(跳过克隆/更新)"
    return 0
  fi
  ensure_repo "$name" "$dir" "$url" "$branch"
}

prepare_repo runtime     "$REPO_RUNTIME"    "$RUNTIME_URL"     "$RUNTIME_BRANCH"     "$REPO_DEV_RUNTIME"
prepare_repo gateway     "$REPO_GATEWAY"    "$GATEWAY_URL"     "$GATEWAY_BRANCH"     "$REPO_DEV_GATEWAY"
prepare_repo jiuwenswarm "$REPO_JIUWENCLAW" "$JIUWENCLAW_URL"  "$JIUWENCLAW_BRANCH"  "$REPO_DEV_JIUWENCLAW"
prepare_repo agent-memory "$REPO_AGENT_MEMORY" "$AGENT_MEMORY_REPO_URL" "$AGENT_MEMORY_BRANCH" "$REPO_DEV_AGENT_MEMORY"
if [[ "${AGENT_SERVER_IMPLEMENTATION:-python}" == "java" ]]; then
  prepare_repo java-agent "$REPO_JAVA_AGENT" "$JAVA_AGENT_URL"   "$JAVA_AGENT_BRANCH"   "$REPO_DEV_JAVA_AGENT"
  prepare_repo agent-core "$REPO_AGENT_CORE" "$AGENT_CORE_URL"   "$AGENT_CORE_BRANCH"   "$REPO_DEV_AGENT_CORE"
else
  info "[java-agent] Python Agent Server:跳过 agent-runtime-java / agent-core-java 仓准备"
fi
par_wait || PAR_FAILED_REPOS=1

if par_has_failed; then
  fail "服务仓准备失败,请检查上方日志"
  exit 1
fi
info "服务仓就绪: runtime=$REPO_RUNTIME gateway=$REPO_GATEWAY jiuwenswarm=$REPO_JIUWENCLAW"
if [[ "${AGENT_SERVER_IMPLEMENTATION:-python}" == "java" ]]; then
  info "Java 构建源: $JAVA_RUNTIME_CODE_PATH (core: $AGENT_CORE_CODE_PATH)"
fi
log_repo_versions
