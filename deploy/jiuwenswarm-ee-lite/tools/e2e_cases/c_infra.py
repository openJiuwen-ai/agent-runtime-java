# coding: utf-8
"""基础设施层用例:进程存活、runtime scope 参数。"""

import httpx

from e2e_cases import e2e_case


@e2e_case(id="infra/services-alive",
          title="8 个服务 HTTP 存活",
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

    def alive(url):
        try:
            return httpx.get(url, timeout=5).status_code < 500
        except Exception:
            return False

    down = [n for n, u in probes.items() if not alive(u)]
    if down:
        return False, f"未就绪: {','.join(down)}"
    return True, "全部 2xx/3xx"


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
