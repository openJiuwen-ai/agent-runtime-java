# coding: utf-8
"""用例执行上下文:所有用例通过 ctx 拿凭据/地址/数据库/常用操作,
不自己解析参数、不自己拼路径。新用例只用 ctx,保证可移植。"""

import json
import re
import sqlite3
import subprocess
from dataclasses import dataclass, field
from pathlib import Path
import sys

import httpx


@dataclass
class E2EContext:
    args: object            # argparse 结果(urls/db 路径/账号/超时)
    seed: dict              # SEED_JID / SEED_BOT / SEED_ORG / SEED_*_CONCURRENCY 等
    _admin_token: str = field(default="", repr=False)
    _user_token: str = field(default="", repr=False)

    # ---- 凭据 ----
    @property
    def jid(self) -> str:
        return self.seed.get("SEED_JID", "")

    @property
    def bot(self) -> str:
        return self.seed.get("SEED_BOT", "")

    @property
    def org(self) -> str:
        return self.seed.get("SEED_ORG", "")

    @property
    def pod_concurrency(self) -> int:
        return int(self.seed.get("SEED_POD_CONCURRENCY", "20"))

    @property
    def scope_concurrency(self) -> int:
        return int(self.seed.get("SEED_SCOPE_CONCURRENCY", "40"))

    def mint_token(self, user: str, password: str) -> str:
        r = httpx.post(f"{self.args.identity}/v1/auth/token",
                       data={"username": user, "password": password},
                       timeout=10)
        r.raise_for_status()
        return r.json()["access_token"]

    @property
    def admin_token(self) -> str:
        if not self._admin_token:
            self._admin_token = self.mint_token("admin", self.args.admin_password)
        return self._admin_token

    @property
    def user_token(self) -> str:
        if not self._user_token:
            self._user_token = self.mint_token(
                self.args.user, self.args.user_password)
        return self._user_token

    # ---- HTTP ----
    def get_json(self, url: str, token: str | None = None):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        r = httpx.get(url, headers=headers, timeout=10)
        return r.status_code, r.json()

    # ---- 数据库 ----
    def manager_db(self) -> sqlite3.Connection:
        return sqlite3.connect(self.args.manager_db)

    def gateway_db(self) -> sqlite3.Connection:
        return sqlite3.connect(self.args.gateway_db)

    # ---- WS ----
    def ws_headers(self) -> dict[str, str]:
        """用户面准入所需头部:token + 新旧 cluster cookie(随 tip 演进双发)。"""
        return {"Authorization": f"Bearer {self.user_token}",
                "Cookie": f"cluster_id={self.jid}; jiuwenclaw_id={self.jid}"}

    def ws_url(self, host: str) -> str:
        return (f"ws://127.0.0.1:{host}/ws"
                f"?user_id=user1&bot_id={self.bot}&group_id={self.org}")

    # ---- 全链聊天 ----
    def run_chat(self, session_id: str, content: str, timeout: float = 600.0,
                 bot: str = "", group: str = "") -> str:
        """先显式创建真实会话，再走 user_web 隧道聊天，返回 chat.final 文本。"""
        import asyncio
        import websockets

        # 复用与 61-chat.sh 相同的 session.create 协议，不复制建会话实现。
        sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
        from chat_ws import create_session

        url = (f"ws://127.0.0.1:{self.args.user_web_port}/ws"
               f"?user_id=user1&bot_id={bot or self.bot}&group_id={group or self.org}")

        async def _run() -> str:
            req_id = f"e2e-{session_id}"
            async with websockets.connect(url, open_timeout=30,
                                          additional_headers=self.ws_headers()) as ws:
                created_id = await create_session(ws, f"{req_id}-create", timeout, session_id)
                await ws.send(json.dumps({
                    "type": "req", "id": req_id, "method": "chat.send",
                    "params": {"session_id": created_id,
                               "messages": [{"role": "user", "content": content}]},
                }, ensure_ascii=False))
                deadline = asyncio.get_event_loop().time() + timeout
                while True:
                    remaining = max(1.0, deadline - asyncio.get_event_loop().time())
                    frame = json.loads(await asyncio.wait_for(ws.recv(), timeout=remaining))
                    payload = frame.get("payload") or {}
                    if frame.get("event") == "chat.error" or payload.get("event_type") == "chat.error":
                        raise RuntimeError(f"chat.error: {payload.get('error', payload)[:160]}")
                    if payload.get("event_type") == "chat.final" or frame.get("event") == "chat.final":
                        return str(payload.get("content") or "")

        return asyncio.run(_run())


def load_seed(path: str) -> dict[str, str]:
    seed = {}
    for line in open(path, encoding="utf-8", errors="replace"):
        m = re.match(r"(\w+)=(.*)", line.strip())
        if m:
            seed[m.group(1)] = m.group(2)
    return seed
