# coding: utf-8
"""e2e 用例注册与执行框架。

加新用例 = 在本包里写一个函数并挂 @e2e_case 装饰器,不改执行器。
规范见本目录 README.md。

状态语义:PASS / FAIL / SKIP(前置阶段失败时跳过,不计入失败数)。
阶段顺序:contract → infra → binding → e2e;用例可声明 requires=(前置阶段,),
前置阶段有 FAIL 时整组 SKIP。
"""

import argparse
import traceback
from dataclasses import dataclass

PHASES = ("contract", "infra", "binding", "e2e")


@dataclass(frozen=True)
class CaseDef:
    id: str            # 稳定 slug,如 "binding/gateway-db"(规范见 README)
    title: str         # 人读标题
    phase: str         # contract / infra / binding / e2e
    owner: str         # 归属人(Git user.name)
    requires: tuple    # 前置阶段名元组;任一阶段有 FAIL 则本用例 SKIP
    fn: callable       # fn(ctx) -> (ok: bool, detail: str);异常也记 FAIL


CASES: list[CaseDef] = []


def e2e_case(id: str, title: str, phase: str = "e2e", requires: tuple = ()):
    if phase not in PHASES:
        raise ValueError(f"未知阶段: {phase}(合法值 {PHASES})")

    def deco(fn):
        import subprocess
        try:
            owner = subprocess.check_output(
                ["git", "config", "user.name"], text=True,
                stderr=subprocess.DEVNULL).strip()
        except Exception:  # noqa: BLE001
            owner = ""
        CASES.append(CaseDef(id=id, title=title, phase=phase,
                             owner=owner, requires=tuple(requires), fn=fn))
        return fn

    return deco


def run_cases(ctx, cases=None) -> int:
    """按阶段顺序执行用例;返回失败数(SKIP 不计)。"""
    todo = sorted(cases if cases is not None else CASES,
                  key=lambda c: PHASES.index(c.phase))
    failed_phases: set[str] = set()
    fail_count = 0

    for case_def in todo:
        if any(p in failed_phases for p in case_def.requires):
            print(f"[SKIP] {case_def.id} —— 前置阶段失败,跳过")
            continue
        ok, detail = False, ""
        try:
            ok, detail = case_def.fn(ctx)
        except Exception as exc:  # noqa: BLE001 - 用例内异常 = 用例失败
            ok, detail = False, f"{type(exc).__name__}: {str(exc)[:160]}"
            traceback.print_exc()
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {case_def.id} —— {case_def.title}"
              + (f" —— {detail}" if detail else ""))
        if not ok:
            fail_count += 1
            failed_phases.add(case_def.phase)
    return fail_count


def _load_case_modules() -> None:
    """自动发现并导入本包内所有 c_*.py 用例模块(装饰器完成注册)。
    新增用例文件后无需任何登记——放进来即被发现。"""
    import importlib
    import pkgutil
    for m in pkgutil.iter_modules(__path__):
        if m.name.startswith("c_"):
            importlib.import_module(f"{__name__}.{m.name}")


_load_case_modules()
