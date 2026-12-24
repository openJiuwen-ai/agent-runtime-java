#!/usr/bin/env bash
# 并行构建两个前端 dist。
# 跳过判据:dist 入口存在 且 没有任何源码文件比它新;FORCE_BUILD=1 强制重建。
# 仅凭「dist 目录存在」跳过会用过期产物(后端删了某接口、前端 src 已改但 dist 未重建 → 运行时 404)。
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$ROOT/lib/process.sh"

: "${FORCE_BUILD:=0}"

# _web_stale <src_dir> <dist_dir>:dist 缺失/入口缺失/有源码比入口新 → 返回 0(需要重建)。
_web_stale() {
  local src="$1" dist="$2" entry="$2/index.html"
  [[ -d "$dist" && -f "$entry" ]] || return 0
  # src 下任意源码/配置文件比 dist 入口新,即视为过期。排除 node_modules 与 dist 自身。
  if find "$src" -type f \
      \( -path '*/node_modules' -o -path '*/node_modules/*' -o -path '*/dist' -o -path '*/dist/*' \) -prune \
      -o -type f -newer "$entry" -print -quit 2>/dev/null | grep -q .; then
    return 0
  fi
  return 1
}

step "并行构建前端 dist"
# manager_web(React,monorepo 内)
MANAGER_WEB_SRC="$REPO_RUNTIME/applications/manager/manager_web"
if [[ "$FORCE_BUILD" != 1 ]] && ! _web_stale "$MANAGER_WEB_SRC" "$MANAGER_WEB_DIST"; then
  info "[manager_web] dist 为最新,跳过"
else
  [[ "$FORCE_BUILD" == 1 ]] && info "[manager_web] FORCE_BUILD=1,强制重建"
  [[ -d "$MANAGER_WEB_DIST" ]] && info "[manager_web] 检测到源码更新,重建 dist"
  par_run "build:manager_web" "$LOG_DIR/build-manager_web.log" \
    bash -c "cd '$MANAGER_WEB_SRC' && npm install --no-audit --no-fund && npm run build"
fi

# user_web(jiuwenswarm 克隆内的前端)
if [[ "$FORCE_BUILD" != 1 ]] && ! _web_stale "$USER_WEB_FRONTEND_DIR" "$USER_WEB_DIST"; then
  info "[user_web] dist 为最新,跳过"
else
  [[ "$FORCE_BUILD" == 1 ]] && info "[user_web] FORCE_BUILD=1,强制重建"
  [[ -d "$USER_WEB_DIST" ]] && info "[user_web] 检测到源码更新,重建 dist"
  par_run "build:user_web" "$LOG_DIR/build-user_web.log" \
    bash -c "cd '$USER_WEB_FRONTEND_DIR' && npm install --no-audit --no-fund && npm run build"
fi

par_wait || PAR_FAILED_BUILDS=1
if par_has_failed; then
  fail "前端构建失败"
  exit 1
fi
info "前端 dist 就绪(manager_web / user_web)"
