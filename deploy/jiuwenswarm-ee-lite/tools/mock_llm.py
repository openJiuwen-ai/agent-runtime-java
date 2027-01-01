# coding: utf-8
"""Mock LLM:OpenAI 兼容 /v1/chat/completions 假端点(shell 版,常驻进程)。

从 ee-lite e2e tests/helpers/mock_llm.py 移植为独立服务:固定端口(缺省
65501)供 seed_instance.py 的模型模板 api_base 指向,流式/非流式都支持,
用于验证 pod → LLM 全链穿透。

回复选择(两级):
1. 映射表优先:config/mock_llm_replies.json 里按序匹配【最后一条 user 消息
   文本】(子串包含;以 "re:" 开头为正则),首个命中的固定回复生效——
   用例作者加"触发串→回复"只需编辑该文件(每次请求热读,改完即生效);
2. 都不命中 → 默认台词 f"你好,我是{model}助手"(model 取请求体,
   便于从回复内容确认 pod 解析到了哪个模型模板)。

启动:python tools/mock_llm.py
  (PORT_MOCK_LLM 覆盖端口;PORT_MOCK_HOST 覆盖监听地址,容器内为 0.0.0.0)
"""

import json
import os
import re
import time
from pathlib import Path
from typing import Any, AsyncIterator

import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

# 请求→固定回复映射表(config/mock_llm_replies.json;每次请求热读,改完即生效)
_REPLIES_FILE = os.environ.get(
    "MOCK_LLM_REPLIES",
    str(Path(__file__).resolve().parents[1] / "config" / "mock_llm_replies.json"))


def _load_replies() -> tuple[list[dict], str]:
    try:
        with open(_REPLIES_FILE, encoding="utf-8") as fh:
            data = json.load(fh)
        return (data.get("rules") or []), str(data.get("default") or "")
    except Exception:
        return [], ""


def _last_user_text(messages: list[dict]) -> str:
    for msg in reversed(messages or []):
        if msg.get("role") == "user":
            content = msg.get("content")
            if isinstance(content, list):
                content = " ".join(
                    str(part.get("text") or "") for part in content
                    if isinstance(part, dict))
            return str(content or "")
    return ""


def _pick_reply(user_text: str) -> str | None:
    rules, _default = _load_replies()
    for rule in rules:
        expr = str(rule.get("match") or "")
        reply = str(rule.get("reply") or "")
        if not reply:
            continue
        if expr.startswith("re:"):
            if re.search(expr[3:], user_text):
                return reply
        elif expr and expr in user_text:
            return reply
    return None


_MEMORY_MARKER = re.compile(
    r"E2E_MEMORY_ISOLATION_[A-Za-z0-9]+_[A-Z0-9_]+_\d{13}")


def _memory_markers(user_text: str) -> list[str]:
    """Return full-chain isolation markers visible in the model prompt."""
    return sorted(set(_MEMORY_MARKER.findall(user_text)))


def _last_user_text_and_prompt(messages: list[dict]) -> tuple[str, str]:
    """Return the last user text and all prompt text for memory injection."""
    parts: list[str] = []
    for msg in messages or []:
        content = msg.get("content")
        if isinstance(content, list):
            content = " ".join(
                str(part.get("text") or "") for part in content
                if isinstance(part, dict))
        parts.append(str(content or ""))
    return _last_user_text(messages), "\n".join(parts)


app = FastAPI()
_req_no = 0


@app.get("/healthz")
async def healthz() -> dict[str, bool]:
    return {"ok": True}


@app.post("/v1/chat/completions")
async def chat_completions(request: Request):
    global _req_no
    body = await request.json()
    _req_no += 1
    n = _req_no
    print(f"[mock-llm] request #{n} model={body.get('model')!r} "
          f"stream={body.get('stream')!r} msgs={len(body.get('messages') or [])}",
          flush=True)
    model = (body or {}).get("model", "mock-model")
    messages = (body or {}).get("messages") or []
    user_text, _prompt_text = _last_user_text_and_prompt(messages)
    # Only the memory context is trusted for isolation assertions.  Keep the
    # marker out of the ordinary chat text so a prompt containing the token
    # cannot create a false positive in the model's answer.
    memory_text = "\n".join(
        str((msg.get("content") or "")) for msg in messages
        if "<memory-context>" in str(msg.get("content") or "")
    )
    markers = _memory_markers(memory_text)
    reply = _pick_reply(user_text) or (
        "MEMORY_MARKER_OBSERVED:" + ",".join(markers)
        if markers else f"你好,我是{model}助手")
    created = int(time.time())
    base: dict[str, Any] = {
        "id": f"chatcmpl-mock-{n}",
        "object": "chat.completion",
        "created": created,
        "model": model,
    }
    # 流式请求(OpenAI SSE:data: chunk 行 + data: [DONE])——agentserver
    # 模型配置默认 enable_streaming,非流式 JSON 会被解析成空内容。
    if (body or {}).get("stream"):
        async def sse() -> AsyncIterator[str]:
            def chunk(delta_content: str | None, finish: str | None) -> str:
                return "data: " + json.dumps({
                    **base,
                    "object": "chat.completion.chunk",
                    "choices": [{
                        "index": 0,
                        "delta": (
                            {"role": "assistant"}
                            if delta_content is None
                            else {"content": delta_content}),
                        **({"finish_reason": finish} if finish else {}),
                    }],
                }, ensure_ascii=False) + "\n\n"

            yield chunk(None, None)          # role 首块
            for i in range(0, len(reply), 32):
                yield chunk(reply[i:i + 32], None)
            yield chunk("", "stop")
            yield "data: [DONE]\n\n"

        return StreamingResponse(
            sse(), media_type="text/event-stream",
            headers={"Cache-Control": "no-cache"})
    return JSONResponse({
        **base,
        "choices": [{
            "index": 0,
            "message": {"role": "assistant", "content": reply},
            "finish_reason": "stop",
        }],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
    })


if __name__ == "__main__":
    port = int(os.environ.get("PORT_MOCK_LLM", "65501"))
    uvicorn.run(app, host=os.environ.get("PORT_MOCK_HOST", "127.0.0.1"),
                port=port, log_level="warning")
