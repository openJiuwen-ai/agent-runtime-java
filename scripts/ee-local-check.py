# coding: utf-8
"""End-to-end check of the enterprise-edition local environment with the Java AgentServer.

It plays the gateway's southbound sequence against a local Runtime Manager
(``AGENT_RUNTIME_MODE=local``, ``AGENT_RUNTIME_DEPLOY_MODE=subprocess``):

1. ``config_sync``      push one container / template / wildcard scope
2. ``route``            ask for the pod of a session (the manager deploys one)
3. health               poll the readiness path of the deployed pod
4. business             create a session (temporary key, ``create_token``, ``rebind``) and read it back
5. chat                 one aggregated and one streamed turn against the mock model
6. ``touch``            keep the session alive, then check the session stays on its pod
7. affinity             another session lands on the same pod while it has room
8. reclaim              wait for session_ttl / pod_ttl to lapse and check the pod is gone
9. ``cleanup``          redeploy, then remove every pod through the operations endpoint

Exit code 0 = every check passed. Only the Python standard library is used, so the script runs
with the interpreter of the Runtime Manager.

Usage::

    python scripts/ee-local-check.py [--manager http://127.0.0.1:8091] [--mock http://127.0.0.1:50828/v1]
        [--java-exe <path to java.exe>] [--ttl 60] [--skip-reclaim]
"""

from __future__ import annotations

import argparse
import json
import socket
import sys
import time
import urllib.error
import urllib.request

RESULTS: list[tuple[bool, str]] = []
FRAME_FIELDS = ("request_id", "channel_id", "payload", "is_complete", "metadata", "sequence")


def record(ok: bool, label: str, detail: str = "") -> None:
    RESULTS.append((ok, label))
    print(f"{'PASS' if ok else 'FAIL'}  {label}" + (f"  -- {detail}" if detail else ""), flush=True)


def call(manager: str, path: str, body: dict | None = None, timeout: float = 180.0) -> dict:
    data = None if body is None else json.dumps(body).encode("utf-8")
    request = urllib.request.Request(
        manager + path, data=data, method="POST" if data is not None else "GET",
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return {"http_status": exc.code, "body": exc.read().decode("utf-8", "replace")}


def envelope(kind: str, request_id: str, session_id: str | None = None, rawdata: dict | None = None,
             user_id: str = "user-ee-local", bot_id: str = "bot-ee-local", group_id: str = "group-ee-local") -> dict:
    metadata: dict = {"request_id": request_id, "user_id": user_id, "bot_id": bot_id,
                      "chat_id": None, "session_id": session_id, "channel": None, "trace_id": None}
    if group_id:
        metadata["extra"] = {"group_id": group_id}
    return {"type": kind, "metadata": metadata, "rawdata": rawdata or {}}


def http(method: str, url: str, body: dict | None = None, headers: dict | None = None, timeout: float = 30.0) -> tuple[int, object]:
    data = None if body is None else json.dumps(body).encode("utf-8")
    request = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            text = response.read().decode("utf-8", "replace")
            return response.status, (json.loads(text) if text.strip() else None)
    except urllib.error.HTTPError as exc:
        text = exc.read().decode("utf-8", "replace")
        try:
            return exc.code, json.loads(text)
        except ValueError:
            return exc.code, text


def stream_chat(url: str, body: dict, headers: dict | None = None, timeout: float = 180.0) -> tuple[int, str, list[dict]]:
    """POST with ``Accept: text/event-stream`` and read the frames until the stream closes.

    Unlike the push channel, a chat stream ends on its own: the last frame is ``chat.final``
    with ``is_complete=true``, so the whole body can be read.
    """
    data = json.dumps(body).encode("utf-8")
    request = urllib.request.Request(
        url, data=data, method="POST",
        headers={"Content-Type": "application/json", "Accept": "text/event-stream", **(headers or {})},
    )
    frames: list[dict] = []
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            content_type = response.headers.get("Content-Type", "")
            for raw in response:
                line = raw.decode("utf-8", "replace").strip()
                if line.startswith("data:"):
                    text = line[5:].strip()
                    if text:
                        frames.append(json.loads(text))
            return response.status, content_type, frames
    except urllib.error.HTTPError as exc:
        content_type = exc.headers.get("Content-Type", "") if exc.headers else ""
        return exc.code, content_type, frames
    except (OSError, TimeoutError, ValueError) as exc:
        return 0, str(exc), frames


def event_type(frame: dict) -> str:
    """``chat.delta`` frames carry the text as a bare string payload; every other event carries
    an object with ``event_type``. Read the way the gateway's runtime client reads them."""
    payload = frame.get("payload")
    return payload.get("event_type") if isinstance(payload, dict) else "chat.delta"


def push_handshake(base: str, timeout: float = 4.0) -> tuple[int, str]:
    """Open the gateway's push channel and read only its first frame.

    The channel is a server-sent-events stream that stays open (a keepalive comment
    every 15 s), so the whole body can never be read; the first data line is the
    handshake frame and is all the gateway waits for.
    """
    request = urllib.request.Request(base + "/api/v1/events/stream", method="GET", headers={"Accept": "text/event-stream"})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            for _ in range(5):
                line = response.readline().decode("utf-8", "replace").strip()
                if line.startswith("data:"):
                    return response.status, line[5:].strip()
            return response.status, ""
    except (OSError, TimeoutError) as exc:
        return 0, str(exc)


def port_open(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(1.0)
        return sock.connect_ex(("127.0.0.1", port)) == 0


def wait_until(predicate, timeout: float, step: float = 1.0):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(step)
    return None


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--manager", default="http://127.0.0.1:8091")
    parser.add_argument("--mock", default="http://127.0.0.1:50828/v1")
    parser.add_argument("--ttl", type=int, default=60, help="session_ttl / pod_ttl pushed in the template")
    parser.add_argument("--java-exe", default="", help="java.exe for the pods; pushed in the container env of the template")
    parser.add_argument("--skip-reclaim", action="store_true", help="do not wait for the pod to time out (quick check)")
    args = parser.parse_args()
    manager = args.manager
    # The manager answers a repeated request_id from its idempotent cache. Running the check a
    # second time against the same manager must not get the answer of the previous run (which
    # names a pod that has been cleaned up since), so every run gets its own request ids.
    run = str(int(time.time()))[-6:]

    container_id, template_id, scope_id = "c-java-ee-local", "tpl-java-ee-local", "scope-java-ee-local"

    # 1. config_sync -------------------------------------------------------------------
    # The pod environment is a whitelist plus this container env, so everything the launcher
    # needs travels here (the model endpoint, and java.exe because PATH is not inherited).
    container_env = [{"name": "EE_MOCK_MODEL_BASE", "value": args.mock}]
    if args.java_exe:
        container_env.append({"name": "EE_JAVA_EXE", "value": args.java_exe})
    config = {
        "containers": [{
            "container_id": container_id, "name": "agent", "image": "local/java-agent-server",
            "ports": [{"name": "sse", "containerPort": 8766}],
            "readinessProbe": {"httpGet": {"path": "/api/v1/health", "port": 8766}},
            "env": container_env,
        }],
        "templates": [{
            "template_id": template_id, "template_name": "java-ee-local", "main_container_id": container_id,
            "scope_concurrency": 4, "pod_concurrency": 4, "min_idle_pods": 0,
            "session_ttl": args.ttl, "pod_ttl": args.ttl,
        }],
        "scopes": [{"scope_id": scope_id, "index": 0, "template_id": template_id, "routing_rules": ""}],
    }
    sync = call(manager, "/api/session/config_sync", envelope("config_sync", f"ee-local-config-sync-{run}", rawdata=config))
    sync_ok = sync.get("ok") is True and (sync.get("rawdata") or {}).get("ok") is True
    record(sync_ok, "config_sync accepted the container, template and scope", json.dumps(sync.get("rawdata") or sync, ensure_ascii=False)[:160])

    # 2. route (deploys) ---------------------------------------------------------------
    session_a = f"ee-local-session-a-{run}"
    route = call(manager, "/api/session/route", envelope("route", f"ee-local-route-{run}-1", session_a))
    route_ok = route.get("ok") is True and bool((route.get("rawdata") or {}).get("pod_sse_url"))
    pod_a = (route.get("rawdata") or {}).get("pod_id") or ""
    pod_url = (route.get("rawdata") or {}).get("pod_sse_url") or ""
    pod_port = int(pod_url.split(":")[2].split("/")[0]) if pod_url else 0
    record(route_ok, "route deployed a Java pod and answered its address", f"pod={pod_a} url={pod_url}")

    if not route_ok:
        print(json.dumps(route, ensure_ascii=False, indent=2)[:800])
        return 1

    # 3. health ------------------------------------------------------------------------
    base = f"http://127.0.0.1:{pod_port}"
    status, health = http("GET", base + "/api/v1/health")
    record(status == 200 and isinstance(health, dict) and health.get("ok") is True,
           "pod readiness endpoint answers ok", f"status={status} body={health}")

    identity = {"X-User-Id": "user-ee-local", "X-Group-Id": "group-ee-local", "X-Bot-Id": "bot-ee-local"}

    # 4. business, in the order the gateway calls a pod ---------------------------------
    # The gateway opens the push channel before the first business request.
    status, push_frame = push_handshake(base)
    record(status == 200 and '"event_type"' in push_frame, "push channel handshake on the pod", f"status={status} frame={push_frame[:120]}")

    # Session creation: route under a temporary key, create with that key as create_token,
    # then rebind the temporary key to the real id (what the gateway does after create).
    temp_key = f"ee-local-temp-key-{run}"
    pre = call(manager, "/api/session/route", envelope("route", f"ee-local-route-{run}-create", temp_key))
    record((pre.get("rawdata") or {}).get("pod_id") == pod_a, "route under the temporary create key lands on the same pod",
           f"pod={(pre.get('rawdata') or {}).get('pod_id')}")

    status, created = http("POST", base + "/api/v1/sessions", {"create_token": temp_key, "title": "ee-local"}, identity)
    created_data = created.get("data") if isinstance(created, dict) else None
    created_id = created_data.get("session_id") if isinstance(created_data, dict) else None
    record(status == 200 and isinstance(created, dict) and created.get("ok") is True and bool(created_id),
           "session.create on the pod", f"status={status} id={created_id}"
           + ("" if created_id else f" body={json.dumps(created, ensure_ascii=False)[:200]}"))

    rebound = call(manager, "/api/session/rebind", envelope("rebind", f"ee-local-rebind-{run}", temp_key, {"to": created_id or ""}))
    rebound_raw = rebound.get("rawdata") or {}
    # The manager answers the past tense ("rebound"); "noop" means the temporary key was gone.
    record(rebound.get("ok") is True and str(rebound_raw.get("action") or "") == "rebound",
           "rebind moved the routing key to the real session id", json.dumps(rebound, ensure_ascii=False)[:200])

    pinned = call(manager, "/api/session/route", envelope("route", f"ee-local-route-pin-{run}", created_id or "x"))
    record((pinned.get("rawdata") or {}).get("pod_id") == pod_a, "the real session id is pinned to the pod that created it",
           f"pod={(pinned.get('rawdata') or {}).get('pod_id')}")

    # Idempotency of create: the same create_token must answer the same session.
    status, again = http("POST", base + "/api/v1/sessions", {"create_token": temp_key, "title": "ee-local"}, identity)
    again_id = (again.get("data") or {}).get("session_id") if isinstance(again, dict) else None
    record(status == 200 and again_id == created_id, "session.create is idempotent for the same create_token",
           f"status={status} id={again_id}")

    status, listed = http("GET", base + "/api/v1/sessions", None, identity)
    ids = [s.get("session_id") for s in ((listed.get("data") or {}).get("sessions") or [])] if isinstance(listed, dict) else []
    record(status == 200 and created_id in ids, "session.list on the pod returns the session", f"status={status} ids={ids}")

    status, other = http("GET", base + "/api/v1/sessions", None,
                         {"X-User-Id": "someone-else", "X-Group-Id": "group-ee-local", "X-Bot-Id": "bot-ee-local"})
    other_ids = [s.get("session_id") for s in ((other.get("data") or {}).get("sessions") or [])] if isinstance(other, dict) else []
    record(status == 200 and bool(ids) and created_id not in other_ids, "another tenant cannot see the session",
           f"status={status} ids={other_ids}")

    status, meta = http("GET", base + f"/api/v1/sessions/{created_id}", None, identity)
    meta_data = meta.get("data") if isinstance(meta, dict) else None
    record(status == 200 and isinstance(meta_data, dict) and meta_data.get("session_id") == created_id,
           "session.get_metadata on the pod", f"status={status}")

    status, renamed = http("PATCH", base + f"/api/v1/sessions/{created_id}", {"title": "ee-local-renamed"}, identity)
    record(status == 200 and isinstance(renamed, dict) and renamed.get("ok") is True, "session.rename on the pod", f"status={status}")
    status, meta = http("GET", base + f"/api/v1/sessions/{created_id}", None, identity)
    renamed_title = (meta.get("data") or {}).get("title") if isinstance(meta, dict) else None
    record(renamed_title == "ee-local-renamed", "the rename is visible in the metadata", f"title={renamed_title}")

    status, history = http("GET", base + f"/api/v1/sessions/{created_id}/history?limit=50", None, identity)
    record(status == 200 and isinstance(history, dict) and history.get("ok") is True, "history.get on the pod", f"status={status}")

    # 5. chat: one aggregated turn and one streamed turn -----------------------------------
    # Same path and body as the gateway (rest_map.py chat.send -> POST /chat/completions); the
    # streamed form is chosen by the Accept header.
    text = "hello from the enterprise local check"
    status, aggregated = http("POST", base + "/api/v1/chat/completions", {"session_id": created_id, "query": text},
                              {**identity, "X-Request-Id": "ee-local-agg-1"}, timeout=180.0)
    agg_data = aggregated.get("data") if isinstance(aggregated, dict) else None
    agg_ok = status == 200 and isinstance(aggregated, dict) and aggregated.get("ok") is True
    record(agg_ok, "aggregated chat turn is 200 ok=true",
           f"status={status} body={json.dumps(aggregated, ensure_ascii=False)[:200]}")
    # The mock model answers "mock-reply: <last user message>", so the reply proves the turn reached the model.
    record("mock-reply: " + text in json.dumps(agg_data or {}, ensure_ascii=False),
           "the aggregated answer carries the mock reply", json.dumps(agg_data, ensure_ascii=False)[:160])

    status, content_type, frames = stream_chat(base + "/api/v1/chat/completions", {"session_id": created_id, "query": text},
                                               {**identity, "X-Request-Id": "ee-local-sse-1"})
    types = [event_type(f) for f in frames]
    record(status == 200 and content_type.startswith("text/event-stream"),
           "streamed chat turn is 200 text/event-stream", f"status={status} content-type={content_type}")
    record("chat.delta" in types, "the stream carries delta frames", f"{len(frames)} frames: {types}")
    record(bool(types) and types[-1] == "chat.final", "the stream ends with chat.final", str(types[-3:]))
    six = all(k in f for f in frames for k in FRAME_FIELDS)
    record(six, "every frame carries the six gateway fields", json.dumps(frames[0], ensure_ascii=False)[:160] if frames else "no frames")
    record(bool(frames) and frames[-1].get("is_complete") is True, "the last frame has is_complete=true",
           str(frames[-1].get("is_complete")) if frames else "no frames")
    record(bool(frames) and all(f.get("request_id") == "ee-local-sse-1" for f in frames), "the frames echo X-Request-Id",
           str({f.get("request_id") for f in frames}))
    delta_text = "".join(f.get("payload") for f in frames if event_type(f) == "chat.delta" and isinstance(f.get("payload"), str))
    record("mock-reply: " + text in delta_text, "the streamed deltas carry the mock reply", delta_text[:160])

    # 6. touch + affinity --------------------------------------------------------------
    touched = call(manager, "/api/session/touch", envelope("touch", f"ee-local-touch-{run}", created_id or "x"))
    record((touched.get("rawdata") or {}).get("touched") is True, "touch renewed the session", json.dumps(touched)[:120])

    same = call(manager, "/api/session/route", envelope("route", f"ee-local-route-{run}-2", created_id or "x"))
    record((same.get("rawdata") or {}).get("pod_id") == pod_a, "the same session keeps its pod (affinity)",
           f"pod={(same.get('rawdata') or {}).get('pod_id')}")

    # 7. a second session reuses the pod while it has room ------------------------------
    session_b = f"ee-local-session-b-{run}"
    other_route = call(manager, "/api/session/route", envelope("route", f"ee-local-route-{run}-3", session_b))
    other_pod = (other_route.get("rawdata") or {}).get("pod_id")
    record(other_pod == pod_a, "a second session reuses the pod while it has room", f"pod={other_pod}")

    # 8. reclaim -----------------------------------------------------------------------
    pod_gone = lambda: not port_open(pod_port)  # noqa: E731
    if not args.skip_reclaim:
        started = time.monotonic()
        gone = wait_until(pod_gone, timeout=args.ttl * 4 + 90)
        record(gone is True, "pod reclaimed after session_ttl / pod_ttl lapsed",
               f"waited={time.monotonic() - started:.0f}s")
        after = call(manager, "/api/session/route", envelope("route", f"ee-local-route-{run}-4", created_id or session_a))
        after_raw = after.get("rawdata") or {}
        after_pod = after_raw.get("pod_id") or ""
        after_port = int((after_raw.get("pod_sse_url") or "http://x:0/sse").split(":")[2].split("/")[0])
        record(bool(after_pod) and after_pod != pod_a and port_open(after_port),
               "routing the session again deploys a fresh pod", f"pod={after_pod} port={after_port}")
        if after_port:
            # The fresh pod has its own data directory, so the session created on the old pod
            # must not be there any more (each pod has an isolated workspace).
            status, lost = http("GET", f"http://127.0.0.1:{after_port}/api/v1/sessions/{created_id}", None, identity)
            lost_code = ((lost.get("error") or {}).get("code") if isinstance(lost, dict) else None)
            record(status in (200, 404) and lost_code in ("NOT_FOUND", "SESSION_NOT_FOUND"),
                   "the session of the reclaimed pod is gone with its workspace",
                   f"status={status} code={lost_code}")
            pod_port = after_port
            base = f"http://127.0.0.1:{after_port}"

    # 9. cleanup -----------------------------------------------------------------------
    # Short timeouts: the manager waits for each termination to finish.
    cleaned = call(manager, "/api/session/cleanup", envelope("cleanup", f"ee-local-cleanup-{run}", None, {"namespace": "default"}),
                   timeout=120.0)
    cleaned_value = (cleaned.get("rawdata") or {}).get("cleaned")
    record(cleaned.get("ok") is True and isinstance(cleaned_value, int) and cleaned_value >= 1,
           "cleanup removed the remaining pods", json.dumps(cleaned, ensure_ascii=False)[:160])
    gone_after = wait_until(lambda: not port_open(pod_port), timeout=30)
    record(gone_after is True, "no pod port answers after cleanup", f"port={pod_port}")

    failed = [label for ok, label in RESULTS if not ok]
    print(f"\n{len(RESULTS) - len(failed)}/{len(RESULTS)} passed", flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
