# coding: utf-8
"""Full-chain memory checks for the external and in-process providers.

These cases drive the same user-plane WebSocket path as the browser:
user_web -> user_backend -> Gateway -> Runtime -> Java Pod. The jiuwen2 case
inspects the real agent-memory shadow SQLite store; the lite case inspects the
Java Pod's isolated durable Markdown files.
"""

from __future__ import annotations

import sqlite3
import time
from pathlib import Path

from e2e_cases import e2e_case


def _shadow_db(ctx) -> sqlite3.Connection:
    path = (
        Path(ctx.args.agent_memory_data_dir)
        / "data" / "memory" / ".shadow" / "shadow.db"
    )
    if not path.exists():
        raise RuntimeError(f"agent-memory shadow db not found: {path}")
    return sqlite3.connect(path)


def _wait_for_memory(ctx, expected: dict[tuple[str, str, str, str], tuple[str, str]],
                     timeout: float = 30.0) -> tuple[bool, str]:
    deadline = time.monotonic() + timeout
    last_counts = ""
    while time.monotonic() < deadline:
        with _shadow_db(ctx) as connection:
            rows = connection.execute(
                "SELECT org, space, user, agent, session, unit_json FROM memory_unit "
                "WHERE lifecycle = 'active'"
            ).fetchall()
        counts: dict[tuple[str, str, str, str], int] = {}
        for org, space, user, agent, session, unit_json in rows:
            key = (str(org), str(space), str(user), str(agent))
            expected_marker = expected.get(key, ("", ""))[1]
            if expected_marker and expected_marker in str(unit_json):
                counts[key] = counts.get(key, 0) + 1
        missing = [
            key for key in expected
            if counts.get(key, 0) < 1
        ]
        last_counts = ", ".join(
            f"{key[0]}/{key[1]}/{key[2]}/{key[3]}={counts.get(key, 0)}"
            for key in expected
        )
        if not missing:
            return True, last_counts
        time.sleep(1.0)
    return False, f"missing={missing}; counts={last_counts}"


def _observed_markers(content: str) -> set[str]:
    prefix = "MEMORY_MARKER_OBSERVED:"
    if prefix not in content:
        return set()
    return {
        item for item in content.split(prefix, 1)[1].split(",")
        if item
    }


def _run_pair(ctx, marker_prefix: str, timeout: float) -> tuple[
        bool, str, str, str, str, str, str]:
    extra = ctx.memory_extra
    if not extra:
        return (
            False,
            "memory_isolation.env missing; run tools/memory_isolation_setup.py",
            "", "", "", "", "",
        )
    org1 = ctx.org
    org2 = extra["SEED_ORG2"]
    bot = ctx.bot
    stamp = str(int(time.time() * 1000))
    markers = {
        "a1": f"{marker_prefix}_TENANT_A_USER_1_{stamp}",
        "a2": f"{marker_prefix}_TENANT_A_USER_2_{stamp}",
        "b2": f"{marker_prefix}_TENANT_B_USER_2_{stamp}",
    }

    sessions: dict[str, str] = {}
    for label, user, group in (
            ("a1", "user1", org1),
            ("a2", "user2", org1),
            ("b2", "user2", org2)):
        session_id, finals = ctx.run_chat_turns(
            [markers[label]],
            timeout=timeout,
            bot=bot,
            group=group,
            user=user,
            password=user,
            session_id=f"memory-{label}-{stamp}",
        )
        if not finals:
            return False, f"{label} chat final unexpected: {finals}", "", "", "", "", ""
        sessions[label] = session_id

    expected = {
        (org1, bot, "user1", "main_agent"): (sessions["a1"], markers["a1"]),
        (org1, bot, "user2", "main_agent"): (sessions["a2"], markers["a2"]),
        (org2, bot, "user2", "main_agent"): (sessions["b2"], markers["b2"]),
    }
    ok, detail = _wait_for_memory(ctx, expected)
    if not ok:
        return False, f"memory write not observed: {detail}", "", "", "", "", ""

    # Each recall turn carries the exact marker as the user query.  The mock
    # model ignores the ordinary user text and reports only markers found in
    # the Java Pod's injected <memory-context>, so a missing injection cannot
    # produce a false positive.
    for label, user, group in (
            ("a1", "user1", org1),
            ("a2", "user2", org1),
            ("b2", "user2", org2)):
        recall_session, finals = ctx.run_chat_turns(
            [
                f"recall {markers[label]}",
                f"recall {markers[label]} again",
            ],
            timeout=timeout,
            bot=bot,
            group=group,
            user=user,
            password=user,
            session_id=f"recall-{label}-{stamp}",
        )
        if len(finals) != 2:
            return (
                False,
                f"{label} recall expected two turns, got {finals!r}",
                "", "", "", "", "",
            )
        if finals[0] != finals[1]:
            return (
                False,
                f"{label} recall changed across turns: {finals!r}",
                "", "", "", "", "",
            )
        observed = _observed_markers(finals[0] if finals else "")
        other_markers = sorted(
            marker for key, marker in markers.items()
            if key != label and marker in observed
        )
        if not finals or markers[label] not in observed or other_markers:
            return (
                False,
                f"{label} recall expected {markers[label]!r}, "
                f"observed={sorted(observed)}, other_markers={other_markers}",
                "", "", "", "", "",
            )
    return (
        True,
        f"sessions={sessions}; memory={detail}",
        markers["a1"],
        markers["a2"],
        markers["b2"],
        sessions["a1"],
        sessions["a2"],
    )


@e2e_case(
    id="e2e/memory-scope-isolation",
    title="全链记忆隔离(同租户不同用户/跨租户同用户)",
    phase="e2e",
    requires=("infra",),
)
def check_memory_scope_isolation(ctx):
    """Assert full user-plane writes and scope isolation in agent-memory."""
    ok, detail, marker_a1, marker_a2, marker_b2, session_a1, session_a2 = (
        _run_pair(ctx, "E2E_MEMORY_ISOLATION", timeout=600.0)
    )
    if not ok:
        return False, detail

    extra = ctx.memory_extra
    with _shadow_db(ctx) as connection:
        rows = connection.execute(
            "SELECT org, space, user, agent, session, unit_json "
            "FROM memory_unit WHERE lifecycle='active'"
        ).fetchall()
    matching = [
        row for row in rows
        if any(marker in str(row[5]) for marker in (marker_a1, marker_a2, marker_b2))
    ]
    if len(matching) < 3:
        return False, f"expected >=3 full-chain rows, got {len(matching)}"

    by_scope = {(str(r[0]), str(r[1]), str(r[2]), str(r[3]), str(r[4])): r
                for r in matching}
    org1 = ctx.org
    org2 = extra["SEED_ORG2"]
    bot = ctx.bot
    wanted = {
        (org1, bot, "user1", "main_agent", session_a1),
        (org1, bot, "user2", "main_agent", session_a2),
    }
    if not wanted.issubset(by_scope):
        return False, f"same-tenant scopes missing: {sorted(wanted)}"
    tenant_b = [
        row for row in matching
        if row[0] == org2 and row[2] == "user2"
    ]
    if not tenant_b:
        return False, f"second tenant scope missing: {org2}/user2"

    # The write above used the same bot and user2 in both tenants.  A shared
    # query path must not collapse those rows into one org.
    if by_scope[(org1, bot, "user2", "main_agent", session_a2)] is \
            tenant_b[0]:
        return False, "cross-tenant memory rows collapsed"
    return True, detail


@e2e_case(
    id="e2e/memory-personal-isolation",
    title="个人版进程内记忆(不同用户/跨租户隔离与跨会话召回)",
    phase="e2e",
    requires=("infra",),
)
def check_personal_memory_isolation(ctx):
    """Assert the in-process lite memory path over the real user-plane chain."""
    if getattr(ctx.args, "memory_provider", "jiuwen2") != "lite":
        return True, f"provider={ctx.args.memory_provider}; lite-only case"
    extra = ctx.memory_extra
    if not extra:
        return False, "memory_isolation.env missing; run tools/memory_isolation_setup.py"

    org1 = ctx.org
    org2 = extra["SEED_ORG2"]
    bot = ctx.bot
    stamp = str(int(time.time() * 1000))
    markers = {
        "a1": f"E2E_MEMORY_ISOLATION_PERSONAL_A_USER_1_{stamp}",
        "a2": f"E2E_MEMORY_ISOLATION_PERSONAL_A_USER_2_{stamp}",
        "b2": f"E2E_MEMORY_ISOLATION_PERSONAL_B_USER_2_{stamp}",
    }
    sessions: dict[str, str] = {}
    for label, user, group in (
            ("a1", "user1", org1),
            ("a2", "user2", org1),
            ("b2", "user2", org2)):
        session_id, finals = ctx.run_chat_turns(
            [markers[label]],
            timeout=180.0,
            bot=bot,
            group=group,
            user=user,
            password=user,
            session_id=f"personal-write-{label}-{stamp}",
        )
        if not finals:
            return False, f"{label} chat final unexpected: {finals}"
        sessions[label] = session_id

    roots = list(
        (
            Path(ctx.args.agent_memory_data_dir)
            / ".." / "agentserver_pods" / "pods"
        ).resolve().rglob("memory/durable.md")
    )
    root_hits: dict[str, list[str]] = {}
    for marker in markers.values():
        root_hits[marker] = [
            str(path)
            for path in roots
            if marker in path.read_text(encoding="utf-8", errors="replace")
        ]
    if any(len(paths) != 1 for paths in root_hits.values()):
        return False, f"lite durable roots are not isolated: {root_hits}"

    for label, user, group in (
            ("a1", "user1", org1),
            ("a2", "user2", org1),
            ("b2", "user2", org2)):
        recall_session, finals = ctx.run_chat_turns(
            [markers[label], f"{markers[label]} again"],
            timeout=180.0,
            bot=bot,
            group=group,
            user=user,
            password=user,
            session_id=f"personal-recall-{label}-{stamp}",
        )
        if len(finals) != 2:
            return False, f"{label} recall expected two turns, got {finals!r}"
        if any(markers[label] not in final for final in finals):
            return False, f"{label} recall did not inject {markers[label]!r}: {finals!r}"
        for other_label, other_marker in markers.items():
            if other_label != label and any(other_marker in final for final in finals):
                return False, f"cross-scope recall: {label} saw {other_label}"

    return True, (
        f"sessions={sessions}; durable_roots={root_hits}; "
        "lite write + isolated roots + cross-session recall passed"
    )
