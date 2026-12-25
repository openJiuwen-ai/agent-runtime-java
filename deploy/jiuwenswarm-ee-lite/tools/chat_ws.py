# coding: utf-8
"""经用户面前端反代发一轮聊天,校验全链(WS → 前端隧道 → 后端 → gateway → pod → LLM)。

用法:
  python chat_ws.py --ws-url "ws://127.0.0.1:19012/ws?user_id=user1&bot_id=<bot>&group_id=<jid>" \
      --token <user1 access token> --content "固定台词" [--timeout 300]
"""

import argparse
import asyncio
import json
import uuid

import websockets


def event_type(frame: dict) -> str:
    payload = frame.get("payload") or {}
    return payload.get("event_type") or frame.get("event") or ""


def response_error(frame: dict) -> dict:
    return frame.get("payload") or frame.get("error") or {}


async def create_session(ws, req_id: str, timeout: float, requested_id: str = "") -> str:
    """经用户面标准 session.create 取得服务端分配的会话 ID。

    Java 和当前 Python 企业版都只接受服务端分配的 ID；requested_id 仅用于
    定位验证场景，不作为会话目录或授权依据传入服务端。
    """
    await ws.send(json.dumps({
        "type": "req", "id": req_id, "method": "session.create",
        "params": {"create_token": uuid.uuid4().hex},
    }, ensure_ascii=False))
    deadline = asyncio.get_event_loop().time() + timeout
    while asyncio.get_event_loop().time() < deadline:
        raw = await asyncio.wait_for(
            ws.recv(), timeout=max(1.0, deadline - asyncio.get_event_loop().time()))
        frame = json.loads(raw)
        if frame.get("id") != req_id:
            continue
        payload = frame.get("payload") or frame.get("data") or {}
        if frame.get("ok") is False or event_type(frame) == "chat.error":
            raise RuntimeError(f"session.create 失败: {response_error(frame)}")
        session_id = payload.get("session_id") or payload.get("sessionId")
        if session_id:
            print(f"[chat] session.create 成功: {session_id}"
                  + (f" (验证场景 {requested_id})" if requested_id else ""))
            return str(session_id)
    raise TimeoutError("session.create 超时")


async def unary_request(ws, req_id: str, method: str, params: dict, timeout: float) -> dict:
    """发送一条普通 RPC 并返回其业务负载。"""
    await ws.send(json.dumps({
        "type": "req", "id": req_id, "method": method, "params": params,
    }, ensure_ascii=False))
    deadline = asyncio.get_event_loop().time() + timeout
    while asyncio.get_event_loop().time() < deadline:
        raw = await asyncio.wait_for(
            ws.recv(), timeout=max(1.0, deadline - asyncio.get_event_loop().time()))
        frame = json.loads(raw)
        if frame.get("id") != req_id:
            continue
        payload = frame.get("payload") or frame.get("data") or {}
        if frame.get("ok") is False or event_type(frame) == "chat.error":
            error = response_error(frame)
            if not isinstance(error, dict):
                error = {"error": str(error)}
            error.setdefault("code", frame.get("code", ""))
            raise RuntimeError(json.dumps(error, ensure_ascii=False))
        return payload
    raise TimeoutError(f"{method} 超时")


async def run(ws_url: str, token: str, content: str, session_id: str, req_id: str,
              timeout: float, jid: str = "") -> int:
    headers = {"Authorization": f"Bearer {token}"}
    if jid:
        # 新旧 cookie 名都发:tip 的 _CLUSTER_COOKIE 已改为 cluster_id,
        # 旧名 jiuwenclaw_id 仅部分路径兼容
        headers["Cookie"] = f"cluster_id={jid}; jiuwenclaw_id={jid}"
    async with websockets.connect(ws_url, open_timeout=30, additional_headers=headers) as ws:
        session_id = await create_session(ws, f"{req_id}-create", timeout, session_id)
        await ws.send(json.dumps({
            "type": "req", "id": req_id, "method": "chat.send",
            "params": {"session_id": session_id, "messages": [{"role": "user", "content": content}]},
        }, ensure_ascii=False))
        final = None
        loop = asyncio.get_event_loop()
        deadline = loop.time() + timeout
        while loop.time() < deadline:
            raw = await asyncio.wait_for(ws.recv(), timeout=max(1.0, deadline - loop.time()))
            frame = json.loads(raw)
            if frame.get("type") == "res":
                if not frame.get("ok"):
                    print(f"[chat] 请求被拒: {frame}")
                    return 1
            payload = frame.get("payload") or {}
            etype = payload.get("event_type") or frame.get("event") or ""
            if etype == "chat.error":
                print(f"[chat] chat.error: {payload}")
                return 1
            if etype == "chat.final":
                final = frame
                break
        if final is None:
            print("[chat] 超时未收到 chat.final")
            return 1
        content_out = (final.get("payload") or {}).get("content", "")
        if not content_out:
            print(f"[chat] chat.final 缺少回复内容: {final}")
            return 1
        print(f"[chat] final content: {content_out[:80]}")
        return 0


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--ws-url", required=True)
    ap.add_argument("--token", required=True)
    ap.add_argument("--jid", default="", help="jiuwenclaw_id;设置时以 Cookie 传给用户面后端做准入")
    ap.add_argument("--content", default="你好,请原样回复:OK")
    ap.add_argument("--session-id", default="sess-1")
    ap.add_argument("--req-id", default="req-1")

    ap.add_argument("--timeout", type=float, default=300.0)
    ap.add_argument("--create-only", action="store_true", help="仅创建会话并打印服务端分配的 session_id")
    a = ap.parse_args()
    if a.create_only:
        async def create() -> int:
            headers = {"Authorization": f"Bearer {a.token}"}
            if a.jid:
                headers["Cookie"] = f"cluster_id={a.jid}; jiuwenclaw_id={a.jid}"
            async with websockets.connect(a.ws_url, open_timeout=30,
                                          additional_headers=headers) as ws:
                await create_session(ws, f"{a.req_id}-create", a.timeout, a.session_id)
            return 0
        raise SystemExit(asyncio.run(create()))
    raise SystemExit(asyncio.run(run(a.ws_url, a.token, a.content, a.session_id, a.req_id, a.timeout, a.jid)))


if __name__ == "__main__":
    main()
