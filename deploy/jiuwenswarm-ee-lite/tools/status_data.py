# coding: utf-8
"""状态采集(跨平台):按命令行签名找服务原生 PID + runtime pod 池概览。

被 lib/services.sh 的 render_status/render_pods 每帧调用一次。输出:
  __PID__ name=pid        (服务原生 PID;psutil 按 cmdline 签名匹配)
  __PODS__
  (pod 池文本段,来自 runtime /visualization/* 诊断接口)
psutil 缺失(首次 sync 前调用)或 runtime 不可达时优雅降级。
"""

import json
import sys
import urllib.request

SIGS = {
    "mock_llm": "tools/mock_llm.py",
    "agent_memory": "tools/agent_memory_local.py",
    "runtime": "agent_runtime.cli",
    "gateway": "agent_gateway.app_gateway",
    "identity": "identity_center.main",
    "manager": "manager_server.main",
    "manager_web": "manager_server.manager_web",
    "user_backend": "enterprise_backend:create_app",
    "user_web": "channels.web.app_web",
}


def find_pids() -> dict[str, int]:
    try:
        import psutil
    except ImportError:
        return {}
    me = psutil.Process()
    # 排除自身与全部祖先(调用方的 cmdline 可能恰好嵌着签名,如调试命令)
    protected = {me.pid}
    cur = me.parent()
    while cur is not None:
        protected.add(cur.pid)
        cur = cur.parent()
    out: dict[str, int] = {}
    for proc in psutil.process_iter(["pid", "cmdline"]):
        try:
            if proc.info["pid"] in protected:
                continue
            cl = proc.info["cmdline"]
            if not cl:
                continue
            normalized = [part.replace("\\", "/").lower() for part in cl]
            for name, sig in SIGS.items():
                # manager_web 与 manager 签名有公共前缀,精确段匹配防串
                if name in out:
                    continue
                sig_lower = sig.lower()
                if any(part.endswith(sig_lower) or sig_lower in part
                       for part in normalized):
                    out[name] = proc.info["pid"]
        except psutil.Error:
            continue
    return out


def pod_section(port: str) -> str:
    def get(path):
        try:
            with urllib.request.urlopen(
                    f"http://127.0.0.1:{port}{path}", timeout=3) as r:
                return json.load(r)
        except Exception:
            return None

    lines = []
    scopes = get("/visualization/scopes")
    if not scopes or not scopes.get("ok"):
        lines.append("  (runtime 不可达,pod 状态未知)")
        return "\n".join(lines)
    rows = scopes.get("scopes") or []
    if not rows:
        lines.append("  (无活动 scope —— 当前没有 agentserver pod)")
        return "\n".join(lines)
    total = 0
    for s in rows:
        n = int(s.get("pods") or 0)
        total += n
        sid = str(s.get("scope_id") or "")
        detail = get(f"/visualization/scope?scope_id={sid}") or {}
        pods = ((detail.get("rm") or {}).get("pods")) or []
        lines.append(
            f"  scope {sid[:13]}…  pods={n}(空闲 {s.get('idle', 0)} "
            f"部署中 {s.get('deploying', 0)})  会话 {s.get('session_count', 0)}")
        for p in pods:
            state = "空闲" if p.get("idle") else str(p.get("phase") or "工作中")
            lines.append(f"    ├ {p.get('pod_id')}  {state}  "
                         f"sse:{p.get('sse_port') or ''}")
    lines.append(f"  agentserver pod 合计 {total}")
    return "\n".join(lines)


def main() -> int:
    port = sys.argv[1] if len(sys.argv) > 1 else "8091"
    for name, pid in find_pids().items():
        print(f"__PID__ {name}={pid}")
    print("__PODS__")
    print(pod_section(port))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
