# coding: utf-8
"""契约层用例:上游代码与数据库视图/落库状态的强耦合校验。"""

from e2e_cases import e2e_case


@e2e_case(id="contract/view-columns",
          title="视图契约校验(Catalog 列 vs 视图列)",
          phase="contract")
def check_view_columns(ctx):
    """上游 Catalog 的 Table 列集合必须与 manager.db 视图实际列一致
    (契约见 .agents/agent-docs/specs/deploy/S_01_lite-user-plane-view-contract.md)。"""
    from jiuwenswarm.channels.web.enterprise_web_server.enterprise_catalog import Catalog

    conn = ctx.manager_db()
    catalog = Catalog(None)   # 仅取 Table 列定义,不连库
    mismatches, checked = [], 0
    for table in catalog.tables():
        expected = [c.name for c in table.columns]
        actual = [r[1] for r in conn.execute(f"PRAGMA table_info({table.name})")]
        checked += 1
        missing = [c for c in expected if c not in actual]
        extra = [c for c in actual if c not in expected]
        if missing or extra:
            mismatches.append(f"{table.name}: 缺{missing} 多{extra}")
    conn.close()
    # 校验范围以 Catalog.tables() 为准(上游可能将视图移出契约,数量不硬编码)
    ok = checked > 0 and not mismatches
    detail = (f"校验 {checked} 个视图; " + ("; ".join(mismatches) if mismatches else "列集合一致"))
    return ok, detail


@e2e_case(id="contract/language-default",
          title="用户面默认语言 = zh(gateway user_preference 兜底行)",
          phase="contract")
def check_language_default(ctx):
    """locale.get_conf 解析链 用户行→__default__行→yaml→"en"——
    首登无行会被切英文;seed 必须写入 __default__ 的 zh 兜底行。"""
    conn = ctx.gateway_db()
    rows = conn.execute(
        "SELECT preferred_language FROM user_preference WHERE user_id='__default__'"
    ).fetchall()
    conn.close()
    ok = bool(rows) and rows[0][0] == "zh"
    return ok, f"__default__ preferred_language={rows[0][0] if rows else '缺行'}"
