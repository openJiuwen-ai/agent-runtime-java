# coding: utf-8
"""e2e 层用例:WS 准入握手 + 全链聊天 + pod 拉起。"""

import json

import websockets

from e2e_cases import e2e_case


@e2e_case(id="e2e/gateway-ws-handshake",
          title="gateway 用户面准入 WS 握手(直连,绕过 user_backend)",
          phase="e2e",
          requires=("infra",))
def check_gateway_ws_handshake(ctx):
    """直连 gateway /ws:验证 gateway 自身的用户面认证与实例准入
    (与 user_backend 隧道分离,便于分层定位)。"""
    import asyncio
    from urllib.parse import urlparse

    async def _handshake():
        port = urlparse(ctx.args.gateway).port or 80
        url = ctx.ws_url(port)
        async with websockets.connect(url, open_timeout=30,
                                      additional_headers=ctx.ws_headers()) as ws:
            raw = await asyncio.wait_for(ws.recv(), timeout=15)
            frame = json.loads(raw)
            return frame.get("event") == "connection.ack"

    import asyncio
    ok = asyncio.run(_handshake())
    return ok, ("connection.ack" if ok else "握手未收到 connection.ack")


@e2e_case(id="e2e/chat-final",
          title="WS 全链聊天 → chat.final(mock 台词)",
          phase="e2e",
          requires=("infra",))
def check_chat_final(ctx):
    """走 user_web 隧道的全链聊天(与浏览器发消息同链路);
    断言 final 内容为 mock 固定台词。超时 600s 容冷 pod。"""
    import time
    content = ctx.run_chat(session_id=f"verify-{int(time.time())}",
                           content="端到端验证固定台词",
                           timeout=600.0)
    ok = "你好,我是" in content and "mock-model" in content
    return ok, content[:80]


@e2e_case(id="e2e/pod-spawned",
          title="聊天后 agentserver pod 已拉起",
          phase="e2e",
          requires=("infra",))
def check_pod_spawned(ctx):
    """聊天执行过 → runtime scope 里应有 pod(空闲回收前)。"""
    st, body = ctx.get_json(f"{ctx.args.runtime}/visualization/scopes")
    pods = sum(s.get("pods") or 0 for s in (body.get("scopes") or []))
    return pods >= 1, f"pods={pods}"
