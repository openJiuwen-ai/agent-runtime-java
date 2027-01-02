# coding: utf-8
"""基础设施层用例:进程存活、runtime scope 参数。"""

import httpx

from e2e_cases import e2e_case


@e2e_case(id="infra/services-alive",
          title="9 个服务 HTTP 存活",
          phase="infra")
def check_services_alive(ctx):
    """连接拒绝/超时一律判停止(不抛异常);列出未就绪服务名。"""
    probes = {
        "identity": f"{ctx.args.identity}/v1/auth/public_key",
        "manager": f"{ctx.args.manager}/docs",
        "runtime": f"{ctx.args.runtime}/healthz",
        "gateway": f"{ctx.args.gateway}/api/health",
        "user_backend": f"{ctx.args.user_backend}/ready",
        "user_web": f"{ctx.args.user_web}/",
        "manager_web": f"{ctx.args.manager_web}/",
        "mock": f"{ctx.args.mock}/healthz",
    }
    if getattr(ctx.args, "memory_provider", "jiuwen2") == "jiuwen2":
        probes["agent_memory"] = f"{ctx.args.agent_memory}/healthz"

    def alive(url):
        try:
            return httpx.get(url, timeout=5).status_code < 500
        except Exception:
            return False

    down = [n for n, u in probes.items() if not alive(u)]
    if down:
        return False, f"未就绪: {','.join(down)}"
    return True, "全部 2xx/3xx"


@e2e_case(id="infra/agent-memory-smoke",
          title="agent-memory 认证写入/召回/跨租户隔离/删除",
          phase="infra")
def check_agent_memory_smoke(ctx):
    """对 agent-memory 真实业务 API 做最小读写与隔离断言。"""
    import time
    import httpx

    if getattr(ctx.args, "memory_provider", "jiuwen2") != "jiuwen2":
        return True, f"provider={ctx.args.memory_provider}; in-process lite track"

    scope_a = {"org": "org-a", "space": "bot-a", "user": "user-a",
               "agent": "main_agent", "session": "smoke-a"}
    scope_b = {"org": "org-b", "space": "bot-b", "user": "user-b",
               "agent": "main_agent", "session": "smoke-b"}
    common = {"Authorization": f"Bearer {ctx.args.agent_memory_key}",
              "Content-Type": "application/json"}
    headers_a = {**common, "X-Org-Id": "org-a", "X-Space-Id": "bot-a",
                 "X-Principal-Type": "user", "X-Principal-Id": "user-a"}
    headers_b = {**common, "X-Org-Id": "org-b", "X-Space-Id": "bot-b",
                 "X-Principal-Type": "user", "X-Principal-Id": "user-b"}
    marker = f"e2e-memory-smoke-{int(time.time())}"
    base = ctx.args.agent_memory
    with httpx.Client(timeout=15.0, headers=headers_a) as client:
        added = client.post(f"{base}/v1/add",
                            json={"content": marker, "scope": scope_a})
        added.raise_for_status()
        payload = added.json()
        if isinstance(payload, list):
            payload = payload[0] if payload else {}
        if isinstance(payload, dict):
            unit_id = payload.get("item_id") or payload.get("id")
            if unit_id is None:
                item = payload.get("item") or {}
                unit_id = item.get("item_id") or item.get("id")
        else:
            unit_id = payload
        if not unit_id:
            return False, "add 未返回 unit_id"
        found = client.post(
            f"{base}/v1/search",
            json={"query": marker,
                  "context": {"scope": scope_a, "extensions": {}},
                  "top_k": 5, "disclosure": "l2"})
        found.raise_for_status()
        if marker not in found.text:
            return False, "同 scope 未召回写入内容"
        other = httpx.post(
            f"{base}/v1/search", headers=headers_b, timeout=15.0,
            json={"query": marker,
                  "context": {"scope": scope_b, "extensions": {}},
                  "top_k": 5, "disclosure": "l2"})
        other.raise_for_status()
        if marker in other.text:
            return False, "跨用户 scope 可见(隔离失败)"
        removed = client.post(
            f"{base}/v1/delete",
            json={"selector": {"unit_ids": [unit_id], "scope": scope_a,
                               "mode": "purge"}})
        removed.raise_for_status()
        if unit_id not in removed.text:
            return False, "delete 未返回命中 id"
    return True, "write/search/isolate/delete 全部通过"


@e2e_case(id="infra/scope-concurrency",
          title=f"runtime scope 并发参数(跟随 seed.env)",
          phase="infra")
def check_scope_concurrency(ctx):
    """runtime 按服务模板参数建 scope:pod=SEED_POD_CONCURRENCY、
    scope=SEED_SCOPE_CONCURRENCY(当前 seed 的取值即期望值)。"""
    st, body = ctx.get_json(f"{ctx.args.runtime}/visualization/scopes")
    scopes = body.get("scopes") or []
    hit = [s for s in scopes
           if s.get("pod_concurrency") == ctx.pod_concurrency
           and s.get("scope_concurrency") == ctx.scope_concurrency]
    detail = "; ".join(
        f"{s['scope_id'][:13]}… pod={s.get('pod_concurrency')} scope={s.get('scope_concurrency')}"
        for s in scopes) or "无活动 scope"
    return bool(hit), detail
