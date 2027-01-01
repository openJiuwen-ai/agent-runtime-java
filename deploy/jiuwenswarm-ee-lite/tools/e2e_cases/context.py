# coding: utf-8
"""E2E execution context.

All cases obtain URLs, credentials, databases and user-plane operations from
this object so a case does not parse arguments or duplicate protocol code.
"""

import json
import re
import sqlite3
import sys
from dataclasses import dataclass, field
from pathlib import Path

import httpx


@dataclass
class E2EContext:
    args: object
    seed: dict
    _admin_token: str = field(default="", repr=False)
    _user_token: str = field(default="", repr=False)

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
        response = httpx.post(
            f"{self.args.identity}/v1/auth/token",
            data={"username": user, "password": password},
            timeout=10,
        )
        response.raise_for_status()
        return response.json()["access_token"]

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

    def token_for(self, user: str, password: str) -> str:
        if user == self.args.user and password == self.args.user_password:
            return self.user_token
        return self.mint_token(user, password)

    def get_json(self, url: str, token: str | None = None):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        response = httpx.get(url, headers=headers, timeout=10)
        return response.status_code, response.json()

    @property
    def memory_extra(self) -> dict[str, str]:
        env_path = Path(self.args.seed_env).with_name("memory_isolation.env")
        if not env_path.exists():
            return {}
        extra = {
            key: value
            for line in env_path.read_text(encoding="utf-8").splitlines()
            if "=" in line
            for key, value in [line.split("=", 1)]
        }
        # The manager can return the agent resource id as the bot id.  Keep
        # SEED_BOT from seed.env authoritative for all WebSocket turns.
        extra.setdefault("SEED_BOT", self.bot)
        return extra

    def manager_db(self) -> sqlite3.Connection:
        return sqlite3.connect(self.args.manager_db)

    def gateway_db(self) -> sqlite3.Connection:
        return sqlite3.connect(self.args.gateway_db)

    def ws_headers(self, user: str = "", password: str = "") -> dict[str, str]:
        token = self.token_for(user, password) if user else self.user_token
        return {
            "Authorization": f"Bearer {token}",
            "Cookie": f"cluster_id={self.jid}; jiuwenclaw_id={self.jid}",
        }

    def ws_url(self, host: str, user: str = "", bot: str = "",
               group: str = "") -> str:
        target_user = user or self.args.user
        target_bot = bot or self.bot
        target_group = group or self.org
        return (
            f"ws://127.0.0.1:{host}/ws"
            f"?user_id={target_user}&bot_id={target_bot}"
            f"&group_id={target_group}"
        )

    def run_chat_turns(self, turns: list[str], timeout: float = 600.0,
                       bot: str = "", group: str = "", user: str = "",
                       password: str = "", session_id: str = "verify",
                       existing_session_id: str = "") -> tuple[str, list[str]]:
        """Run one or more chat turns in one real user-plane session."""
        import asyncio
        import websockets

        sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
        from chat_ws import create_session

        target_user = user or self.args.user
        target_password = password
        if not target_password:
            target_password = (
                self.args.user_password
                if target_user == self.args.user else target_user
            )
        url = (
            f"ws://127.0.0.1:{self.args.user_web_port}/ws"
            f"?user_id={target_user}&bot_id={bot or self.bot}"
            f"&group_id={group or self.org}"
        )

        async def _run() -> tuple[str, list[str]]:
            async with websockets.connect(
                    url,
                    open_timeout=30,
                    additional_headers=self.ws_headers(
                        target_user, target_password),
            ) as ws:
                created_id = existing_session_id
                if not created_id:
                    created_id = await create_session(
                        ws, f"e2e-{session_id}-create", timeout, session_id)
                finals: list[str] = []
                for index, content in enumerate(turns):
                    req_id = f"e2e-{session_id}-{index}"
                    await ws.send(json.dumps({
                        "type": "req",
                        "id": req_id,
                        "method": "chat.send",
                        "params": {
                            "session_id": created_id,
                            "messages": [
                                {"role": "user", "content": content},
                            ],
                        },
                    }, ensure_ascii=False))
                    deadline = asyncio.get_event_loop().time() + timeout
                    final = ""
                    while True:
                        remaining = max(
                            1.0, deadline - asyncio.get_event_loop().time())
                        frame = json.loads(
                            await asyncio.wait_for(
                                ws.recv(), timeout=remaining))
                        payload = frame.get("payload") or {}
                        if (frame.get("event") == "chat.error"
                                or payload.get("event_type") == "chat.error"):
                            raise RuntimeError(
                                "chat.error: "
                                + str(payload.get("error", payload))[:160])
                        if (payload.get("event_type") == "chat.final"
                                or frame.get("event") == "chat.final"):
                            final = str(payload.get("content") or "")
                            break
                    finals.append(final)
                return created_id, finals

        return asyncio.run(_run())

    def run_chat(self, session_id: str, content: str, timeout: float = 600.0,
                 bot: str = "", group: str = "", user: str = "",
                 password: str = "") -> str:
        """Run one real chat turn and return the final assistant text."""
        _, finals = self.run_chat_turns(
            [content],
            timeout=timeout,
            bot=bot,
            group=group,
            user=user,
            password=password,
            session_id=session_id,
        )
        return finals[0]


def load_seed(path: str) -> dict[str, str]:
    seed = {}
    for line in open(path, encoding="utf-8", errors="replace"):
        match = re.match(r"(\w+)=(.*)", line.strip())
        if match:
            seed[match.group(1)] = match.group(2)
    return seed
