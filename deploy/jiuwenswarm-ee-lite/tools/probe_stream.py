# coding: utf-8
"""逐帧时间戳探测：发一条天气消息，记录每个 WS 帧相对 chat.send 的到达时间。
用于判定 Java 流式是「实时分散」还是「末尾一次性倾倒」，并定位阻塞环节。
"""
import argparse
import asyncio
import json
import time
import uuid

import websockets


def etype_of(frame: dict) -> str:
    payload = frame.get("payload") or {}
    return payload.get("event_type") or frame.get("event") or ""


async def create_session(ws, req_id: str, timeout: float, model: str = "") -> str:
    params = {"create_token": uuid.uuid4().hex}
    if model:
        params["model_name"] = model
        params["model_selection"] = model
    await ws.send(json.dumps({
        "type": "req", "id": req_id, "method": "session.create",
        "params": params,
    }, ensure_ascii=False))
    loop = asyncio.get_event_loop()
    deadline = loop.time() + timeout
    while loop.time() < deadline:
        raw = await asyncio.wait_for(ws.recv(), timeout=max(1.0, deadline - loop.time()))
        frame = json.loads(raw)
        if frame.get("id") != req_id:
            continue
        payload = frame.get("payload") or frame.get("data") or {}
        sid = payload.get("session_id") or payload.get("sessionId")
        if sid:
            print(f"[probe] session.create ok: {sid}", flush=True)
            return str(sid)
        if frame.get("ok") is False:
            raise RuntimeError(f"session.create fail: {frame}")
    raise TimeoutError("session.create 超时")


async def unary(ws, req_id, method, params, timeout):
    await ws.send(json.dumps({"type": "req", "id": req_id, "method": method, "params": params}, ensure_ascii=False))
    loop = asyncio.get_event_loop()
    deadline = loop.time() + timeout
    while loop.time() < deadline:
        raw = await asyncio.wait_for(ws.recv(), timeout=max(1.0, deadline - loop.time()))
        frame = json.loads(raw)
        if frame.get("id") != req_id:
            continue
        return frame
    return {"ok": False, "err": "timeout"}


async def run(ws_url, token, jid, content, req_id, timeout, model=""):
    headers = {"Authorization": f"Bearer {token}"}
    if jid:
        headers["Cookie"] = f"cluster_id={jid}; jiuwenclaw_id={jid}"
    async with websockets.connect(ws_url, open_timeout=30, additional_headers=headers) as ws:
        session_id = await create_session(ws, f"{req_id}-create", timeout, model)
        await ws.send(json.dumps({
            "type": "req", "id": req_id, "method": "chat.send",
            "params": {"session_id": session_id, "messages": [{"role": "user", "content": content}]},
        }, ensure_ascii=False))
        t0 = time.monotonic()
        wall0 = time.strftime("%H:%M:%S")
        print(f"[probe] chat.send at wall={wall0} content={content!r}", flush=True)
        print(f"[probe] {'t_offset_s':>10}  {'event_type':<28} {'note'}", flush=True)
        loop = asyncio.get_event_loop()
        deadline = loop.time() + timeout
        counts = {}
        while loop.time() < deadline:
            try:
                raw = await asyncio.wait_for(ws.recv(), timeout=max(1.0, deadline - loop.time()))
            except asyncio.TimeoutError:
                break
            dt = time.monotonic() - t0
            frame = json.loads(raw)
            et = etype_of(frame)
            if frame.get("type") == "res" and not et:
                et = f"res(id={frame.get('id')},ok={frame.get('ok')})"
            counts[et] = counts.get(et, 0) + 1
            note = ""
            payload = frame.get("payload") or {}
            if et == "chat.delta":
                note = repr((payload.get("content") or ""))[:30]
            elif et == "chat.reasoning":
                note = "reasoning len=" + str(len(payload.get("content") or ""))
            elif et in ("chat.tool_call", "chat.tool_result"):
                note = str(payload.get("tool_name") or payload.get("name") or "")[:30]
            elif et == "chat.final":
                note = "FINAL len=" + str(len(payload.get("content") or ""))
            elif et == "chat.error":
                note = str(payload)[:60]
            # 只打印关键帧 + 每类前3帧 + 每5秒一帧心跳，避免刷屏
            key = et in ("chat.final", "chat.error", "chat.tool_call", "chat.tool_result",
                         "chat.processing_status", "chat.interrupt_result") or et.startswith("res(")
            if key or counts[et] <= 3:
                print(f"[probe] {dt:10.3f}  {et:<28} {note}", flush=True)
            if et == "chat.final":
                break
        print(f"[probe] ---- 帧统计 ----", flush=True)
        for k, v in sorted(counts.items(), key=lambda x: -x[1]):
            print(f"[probe]   {k:<28} x{v}", flush=True)
        print(f"[probe] total_elapsed={time.monotonic()-t0:.2f}s", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ws-url", required=True)
    ap.add_argument("--token", required=True)
    ap.add_argument("--jid", default="")
    ap.add_argument("--content", default="广东深圳天气")
    ap.add_argument("--req-id", default="req-probe")
    ap.add_argument("--timeout", type=float, default=90.0)
    ap.add_argument("--model", default="", help="切换到指定 model_id 再发问")
    a = ap.parse_args()
    raise SystemExit(asyncio.run(run(a.ws_url, a.token, a.jid, a.content, a.req_id, a.timeout, a.model)))


if __name__ == "__main__":
    main()
