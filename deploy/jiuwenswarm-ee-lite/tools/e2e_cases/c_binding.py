# coding: utf-8
"""绑定层用例:管理面是否把实例链完整落库(gateway.db + 用户面可见性)。"""

from e2e_cases import e2e_case


@e2e_case(id="binding/gateway-db",
          title="管理面绑定落库(模板/资源/cluster_identity)",
          phase="binding",
          requires=("infra",))
def check_gateway_db(ctx):
    """gateway.db 里:启用的模型/Agent 模板、本实例的 Agent 资源、
    cluster_identity 与 seed jid 匹配——缺一即绑定不完整。"""
    conn = ctx.gateway_db()
    mt = conn.execute("SELECT COUNT(*) FROM model_template WHERE enabled=1").fetchone()[0]
    at = conn.execute("SELECT COUNT(*) FROM agent_template WHERE enabled=1").fetchone()[0]
    ar = conn.execute(
        "SELECT COUNT(*) FROM instance_agent_resource WHERE resource_id=? AND enabled=1",
        (ctx.bot,)).fetchone()[0]
    ci = conn.execute(
        "SELECT cluster_id FROM cluster_identity").fetchall()
    conn.close()
    ok = mt >= 1 and at >= 1 and ar >= 1 and any(r[0] == ctx.jid for r in ci)
    detail = (f"模型模板={mt} Agent模板={at} Agent资源={ar} "
              f"cluster_identity匹配={any(r[0] == ctx.jid for r in ci)}")
    return ok, detail


@e2e_case(id="binding/user-console-contexts",
          title="用户面 agent-contexts 含本实例绑定",
          phase="binding",
          requires=("infra",))
def check_user_console_contexts(ctx):
    """带 user1 token 走正式 API(等价前端登录后拉 agent 列表的请求)。"""
    st, body = ctx.get_json(
        f"{ctx.args.user_backend}/api/v1/user-console/agent-contexts",
        token=ctx.user_token)
    items = (body.get("data") or {}).get("contexts") or []
    mine = [c for c in items
            if (c.get("cluster_id") or c.get("jiuwenclaw_id")) == ctx.jid
            and c.get("bot_id") == ctx.bot]
    ok = bool(items) and bool(mine)
    detail = (f"contexts={len(items)} 本实例绑定={len(mine)}"
              + (f" agent_name={mine[0]['agent_name']}" if mine else ""))
    return ok, detail
