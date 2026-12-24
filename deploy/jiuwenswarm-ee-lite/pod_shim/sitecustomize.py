# coding: utf-8
"""轻量版 pod 兼容垫片（随 PYTHONPATH 注入 agentserver 子进程，解释器启动即生效）。

workswarm(371ddd791 一系)的 ``runtime/checkpointer._enterprise_db_client``
在企业模式硬拒 SQLite 回退（要求 GATEWAY_DB_HOST + mysql/pg 引擎，配置不符
直接 RuntimeError）。轻量单机 pod 是 enterprise + sqlite 组合（无 MySQL/PG），
聊天链的 ensure_persistent_checkpointer 会当场抛错 → 在 sitecustomize 阶段
把该函数替换为恒返 ``None``（调用方语义 = 使用本地 SQLite，旧版行为）。

仅 pod 子进程加载：lite-service.json 模板 env 的
``PYTHONPATH=${LITE_POD_COMPAT_PATH}`` 由 spec.py 的 runtime 服务注入展开源；
identity/manager/runtime/gateway 等主服务不经本目录，不受影响。
"""


def _apply_lite_pod_compat() -> None:
    def _patch_module(module_name: str, attr: str, replacement: object) -> None:
        try:
            import importlib

            module = importlib.import_module(module_name)
        except Exception:  # pragma: no cover - 启动极早期，导入失败不阻断解释器
            return
        setattr(module, attr, replacement)

    async def _no_shared_db_client() -> tuple[str, object] | None:
        # 旧语义：企业模式也允许本地 SQLite checkpointer（无共享引擎）。
        # 注意必须保持 async——checkpointer 以 `await _enterprise_db_client()`
        # 调用，换成普通函数会 'NoneType' can't be used in 'await'。
        return None

    def _no_shared_team_store() -> bool:
        # 旧语义：企业模式遇未登记 DB 类型时退回各进程本地 SQLite 团队库，
        # 而不是 fail-fast。gateway 进程自身同库时也是这个行为（其 TeamQuota
        # 循环遇 sqlite 仅记 ERROR 并 disable）。
        return False

    # ① checkpointer：企业模式硬拒 sqlite 回退（GATEWAY_DB_HOST + mysql/pg
    #    才行）→ 恒返 None = 调用方走本地 SQLite。
    _patch_module(
        "jiuwenswarm.runtime.checkpointer",
        "_enterprise_db_client",
        _no_shared_db_client,
    )
    # ② team store：enterprise + GATEWAY_DB_TYPE=sqlite 会在
    #    use_shared_team_store() 直接 RuntimeError（agentserver 启动路径
    #    _start_team_store_before_traffic 不接异常 → exit 70）。
    #    jiuwenswarm.infrastructure.db.team_store_actor 是 agent_gateway
    #    同名模块的星号导入 shim——两个命名空间都要替换。
    _patch_module(
        "agent_gateway.enterprise.db.team_store_actor",
        "use_shared_team_store",
        _no_shared_team_store,
    )
    _patch_module(
        "jiuwenswarm.infrastructure.db.team_store_actor",
        "use_shared_team_store",
        _no_shared_team_store,
    )


# 兼容补丁的 import 必须吞掉 stdout:workswarm develop tip 在 import
# jiuwenswarm.runtime.checkpointer 等模块时向 stdout 打 INFO 日志
# ("Registered connector pool ..."),会打穿 stdout JSON 协议:
# supervisor.identity_probe 的父进程 json.loads(子进程整个 stdout),
# 数字开头的日志行 "2026-..." 恰好解析到 char 4 → "Extra data"
# → worker bring-up 永久失败 → 聊天链 NO_POD_AVAILABLE。
# 日志 StreamHandler 在 import 期捕获 redirect 后的 StringIO,不会漏。
import contextlib
import io

with contextlib.redirect_stdout(io.StringIO()):
    _apply_lite_pod_compat()
