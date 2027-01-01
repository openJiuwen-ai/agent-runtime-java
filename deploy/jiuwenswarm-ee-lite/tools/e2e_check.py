# coding: utf-8
"""e2e 校验入口:发现并执行注册的用例(用例定义在 tools/e2e_cases/ 包)。

加新用例的规范见 tools/e2e_cases/README.md —— 核心执行器不因新增用例而修改。
"""

import argparse
import sys

# GBK 等传统控制台打不出部分符号——统一 UTF-8 输出,缺字替换
for _stream in (sys.stdout, sys.stderr):
    if hasattr(_stream, "reconfigure"):
        _stream.reconfigure(encoding="utf-8", errors="replace")

from e2e_cases import CASES, run_cases            # noqa: E402
from e2e_cases.context import E2EContext, load_seed  # noqa: E402


def main() -> int:
    ap = argparse.ArgumentParser(description="lite 端到端校验")
    ap.add_argument("--manager", required=True)
    ap.add_argument("--identity", required=True)
    ap.add_argument("--gateway", required=True)
    ap.add_argument("--runtime", required=True)
    ap.add_argument("--user-backend", required=True)
    ap.add_argument("--user-web", required=True)
    ap.add_argument("--user-web-port", required=True)
    ap.add_argument("--manager-web", required=True)
    ap.add_argument("--mock", required=True)
    ap.add_argument("--agent-memory", required=True)
    ap.add_argument("--agent-memory-data-dir", required=True)
    ap.add_argument("--gateway-db", required=True)
    ap.add_argument("--manager-db", required=True)
    ap.add_argument("--seed-env", required=True)
    ap.add_argument("--user", default="user1")
    ap.add_argument("--user-password", required=True)
    ap.add_argument("--admin-password", required=True)
    ap.add_argument("--agent-memory-key", required=True)
    ap.add_argument("--memory-provider", default="jiuwen2")
    ap.add_argument("--list", action="store_true", help="只列出已注册用例,不执行")
    ap.add_argument(
        "--case",
        action="append",
        default=[],
        help="只执行指定用例 id,可重复传入;例如 --case e2e/memory-scope-isolation",
    )
    a = ap.parse_args()

    if a.list:
        for c in CASES:
            print(f"{c.phase:8} {c.id:36} owner={c.owner} {c.title}")
        return 0

    ctx = E2EContext(args=a, seed=load_seed(a.seed_env))
    if not ctx.jid:
        print("seed.env 缺 SEED_JID —— 先跑 60-seed.sh / deploy.sh bind")
        return 1

    try:
        ctx.user_token  # 预热:identity 未就绪/密码错在此暴露
    except Exception as exc:
        print(f"user1 token 签发失败: {exc}")
        return 1

    selected = CASES
    if a.case:
        wanted = set(a.case)
        selected = [case for case in CASES if case.id in wanted]
        missing = sorted(wanted - {case.id for case in selected})
        if missing:
            print(f"未知用例: {', '.join(missing)}")
            return 1
    fail_count = run_cases(ctx, cases=selected)
    return 1 if fail_count else 0


if __name__ == "__main__":
    raise SystemExit(main())
