# coding: utf-8
"""按命令行签名树杀进程(跨平台:Windows Git Bash / Linux 容器通用)。

用法: python kill_tree.py <cmdline签名> [<签名2> ...]
在 psutil 进程表里找 cmdline 含签名的进程,连同其全部子孙一起 terminate
(子先父后,避免 supervisor 类进程重生子进程)。替代 Windows 专属的
netstat/taskkill 组合;签名由 lib/process.sh 的 kill_pidfile 传入。
"""

import sys

import psutil


def ancestor_pids(me) -> set:
    """自身全部祖先的 pid 集合——祖先调用了本进程,绝不能被签名误杀。"""
    ancestors = set()
    try:
        cur = me.parent()
        while cur is not None:
            ancestors.add(cur.pid)
            cur = cur.parent()
    except psutil.Error:
        pass
    return ancestors


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: kill_tree.py <cmdline签名>...", file=sys.stderr)
        return 2
    signatures = [s.replace("\\", "/").lower() for s in sys.argv[1:] if s.strip()]
    if not signatures:
        print("usage: kill_tree.py <cmdline签名>...", file=sys.stderr)
        return 2
    me = psutil.Process()
    me_pid = me.pid
    protected = ancestor_pids(me) | {me_pid}
    protected_cmdline_tools = ("kill_tree.py", "status_data.py")
    killed = 0
    targets = []
    for proc in psutil.process_iter(["pid", "cmdline"]):
        try:
            if proc.info["pid"] in protected:
                continue
            cl = proc.info["cmdline"]
            if not cl:
                continue
            # Windows 原生进程的 cmdline 使用反斜杠，而调用方传入 POSIX
            # 形式签名（如 tools/agent_memory_local.py）。统一分隔符后再匹配。
            joined = " ".join(cl).replace("\\", "/").lower()
            # 排除同类工具进程(签名会作为 argv 出现在它们的进程里)
            if any(t in joined for t in protected_cmdline_tools):
                continue
            if any(sig in joined for sig in signatures):
                targets.append(proc)
        except psutil.Error:
            continue
    for proc in targets:
        try:
            children = proc.children(recursive=True)
        except psutil.Error:
            children = []
        # 子先父后(深者先), terminate 后统一 wait,防止 supervisor 重生
        for child in reversed(children):
            try:
                child.terminate()
                killed += 1
            except psutil.Error:
                pass
        try:
            proc.terminate()
            killed += 1
        except psutil.Error:
            pass
    psutil.wait_procs([p for proc in targets for p in
                       [proc] + _children_of(proc)], timeout=5)
    print(f"[kill_tree] 按 {len(signatures)} 个签名终止 {killed} 个进程")
    return 0


def _children_of(proc):
    try:
        return proc.children(recursive=True)
    except psutil.Error:
        return []


if __name__ == "__main__":
    raise SystemExit(main())
