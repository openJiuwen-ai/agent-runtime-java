# coding: utf-8
"""直连 backend /ws 的握手探针(二分 user_web 隧道问题用)。

用法: python ws_probe.py --url ws://127.0.0.1:19013/ws?... --token <jwt> --jid <jid>
"""

import argparse
import asyncio

import websockets


async def run(url: str, token: str, jid: str) -> int:
    headers = {"Authorization": f"Bearer {token}", "Cookie": f"jiuwenclaw_id={jid}"}
    try:
        async with websockets.connect(url, open_timeout=30,
                                      additional_headers=headers) as ws:
            print("[probe] 握手成功")
            await ws.send('{"type":"req","id":"p1","method":"chat.send","params":'
                          '{"session_id":"s1","messages":[{"role":"user","content":"ping"}]}}')
            raw = await asyncio.wait_for(ws.recv(), timeout=15)
            print(f"[probe] 首帧: {raw[:150]}")
            return 0
    except Exception as exc:  # noqa: BLE001
        print(f"[probe] 失败: {type(exc).__name__}: {exc}")
        return 1


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", required=True)
    ap.add_argument("--token", required=True)
    ap.add_argument("--jid", required=True)
    a = ap.parse_args()
    raise SystemExit(asyncio.run(run(a.url, a.token, a.jid)))


if __name__ == "__main__":
    main()
