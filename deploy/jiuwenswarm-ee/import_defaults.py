#!/usr/bin/env python3
"""Build and apply deployment-default rows from agentserver.json into Manager DB.

Used by ``./deploy.sh up`` when ``MANAGER_RUNTIME_DEFAULTS_ENABLED=true``.
Content-addressed IDs, scopes skipped, idempotent
insert by container_id / template_id. Stdlib only; SQL runs via an external
mysql/psql command provided by the deploy shell wrapper.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import logging
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, NoReturn
from uuid import NAMESPACE_URL, uuid5

_log = logging.getLogger(__name__)

_MAX_BYTES = 1_000_000
_PLACEHOLDER = re.compile(r"<<[A-Z][A-Z0-9_]*>>|\$\{[A-Z][A-Z0-9_]*\}")
_CONTAINER_FIELDS = {
    "container_id", "name", "image", "data", "ports", "env", "resources", "command", "args",
    "imagePullPolicy", "image_pull_policy", "envFrom", "env_from", "volumeMounts", "volume_mounts",
    "securityContext", "security_context", "readinessProbe", "readiness_probe",
    "restartPolicy", "restart_policy",
}
_CONTAINER_ALIASES = {
    "imagePullPolicy": "image_pull_policy", "envFrom": "env_from",
    "volumeMounts": "volume_mounts", "securityContext": "security_context",
    "readinessProbe": "readiness_probe", "restartPolicy": "restart_policy",
}
_TEMPLATE_FIELDS = {
    "template_id", "template_name", "description", "namespace", "node_name", "nodeName",
    "fs_group", "fsGroup", "pod_name", "sse_path", "kubeconfig", "ready_timeout",
    "ready_poll_interval", "main_container_id", "sidecar_container_ids",
    "init_sidecar_container_ids", "volumes", "pod_labels", "min_idle_pods",
    "pod_concurrency", "pod_ttl", "message_timeout", "scope_concurrency", "session_ttl",
    "periodic_refresh_enabled", "periodic_refresh_times", "periodic_refresh_timezone",
    "enabled", "data", "runtimeClassName",
}
_TEMPLATE_ALIASES = {"nodeName": "node_name", "fsGroup": "fs_group"}
_JSON_WIRE_KEYS = (
    ("ports", "ports"),
    ("env", "env"),
    ("env_from", "envFrom"),
    ("resources", "resources"),
    ("volume_mounts", "volumeMounts"),
    ("security_context", "securityContext"),
    ("command", "command"),
    ("args", "args"),
    ("readiness_probe", "readinessProbe"),
    ("reserve1", "restartPolicy"),
)
_CONTAINER_COLUMNS = (
    "container_id", "name", "image", "image_pull_policy", "ports", "env", "env_from",
    "resources", "volume_mounts", "security_context", "command", "args", "readiness_probe",
    "data", "created_at", "updated_at", "reserve1", "reserve2", "reserve3", "reserve4", "reserve5",
)
_TEMPLATE_COLUMNS = (
    "template_id", "template_name", "description", "namespace", "node_name", "fs_group",
    "pod_name", "sse_path", "kubeconfig", "ready_timeout", "ready_poll_interval",
    "main_container_id", "sidecar_container_ids", "volumes", "pod_labels", "min_idle_pods",
    "pod_concurrency", "pod_ttl", "scope_concurrency", "session_ttl", "message_timeout",
    "periodic_refresh_enabled", "periodic_refresh_times", "periodic_refresh_timezone",
    "enabled", "data", "created_at", "updated_at", "reserve1", "reserve2", "reserve3",
    "reserve4", "reserve5",
)


class InitError(Exception):
    """Fatal init failure; only the process entry converts this to SystemExit."""

    def __init__(self, message: str, code: int = 1) -> None:
        super().__init__(message)
        self.code = code


def _die(message: str, code: int = 1) -> NoReturn:
    _log.error("%s", message)
    raise InitError(message, code)


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _sql_dt(value: datetime, dialect: str) -> str:
    """Format a datetime for SQL literals.

    MySQL/MariaDB use naive DATETIME (UTC-by-convention wall clock).
    PostgreSQL columns are TIMESTAMPTZ: a bare naive literal is interpreted in
    the session TimeZone (often Asia/Shanghai), so append an explicit UTC offset.
    """
    utc = value.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    if dialect == "postgresql":
        return f"{utc}+00"
    return utc


def _validate_fields(wire: dict[str, Any], allowed: set[str], aliases: dict[str, str]) -> None:
    if set(wire) - allowed:
        raise ValueError("deployment configuration contains unsupported fields; update Manager and Runtime together")
    if any(left in wire and right in wire for left, right in aliases.items()):
        raise ValueError("deployment configuration contains ambiguous field aliases")
    if wire.get("data") is not None and not isinstance(wire["data"], dict):
        raise ValueError("data must be an object")


def _rows(value: Any, name: str) -> list[dict[str, Any]]:
    if not isinstance(value, list) or not value or any(not isinstance(row, dict) for row in value):
        raise ValueError(f"{name} must be a nonempty object array")
    return value


def _unique_ids(rows: list[dict[str, Any]], key: str) -> list[str]:
    ids = [row.get(key) for row in rows]
    if any(not isinstance(item, str) or not item.strip() for item in ids):
        raise ValueError(f"{key} must be a nonempty string")
    if len(set(ids)) != len(ids):
        raise ValueError(f"duplicate {key}")
    return ids


def _wire_to_row(wire: dict[str, Any]) -> dict[str, Any]:
    cid = str(wire.get("container_id") or "").strip()
    if not cid:
        raise ValueError("container_id is required")
    pull = wire.get("imagePullPolicy") or wire.get("image_pull_policy") or "IfNotPresent"
    row: dict[str, Any] = {
        "container_id": cid,
        "name": str(wire.get("name") or "agent"),
        "image": str(wire.get("image") or ""),
        "image_pull_policy": str(pull),
    }
    for db_key, wire_key in _JSON_WIRE_KEYS:
        if wire_key in wire:
            row[db_key] = wire.get(wire_key)
        elif db_key in wire:
            row[db_key] = wire.get(db_key)
        else:
            row[db_key] = None
    row["data"] = wire.get("data") if isinstance(wire.get("data"), dict) else None
    return row


def build_deployment_plan(
    document: Any, source: str, *, runtime_namespace: str | None = None,
) -> dict[str, Any]:
    if not isinstance(document, dict):
        raise ValueError("agentserver.json must contain a JSON object")
    if "rawdata" in document and document.get("type") != "config_sync":
        raise ValueError("agentserver.json envelope type must be config_sync")
    raw = document.get("rawdata", document)
    if not isinstance(raw, dict):
        raise ValueError("rawdata must be an object")
    if set(raw) - {"containers", "templates", "scopes"}:
        raise ValueError("unsupported config_sync section")
    containers = _rows(raw.get("containers"), "containers")
    templates = _rows(raw.get("templates"), "templates")
    # -n 运行面：入库前统一改写 templates[].namespace（指纹按改写后内容计算）
    if runtime_namespace:
        for wire in templates:
            wire["namespace"] = runtime_namespace
    container_ids = _unique_ids(containers, "container_id")
    _unique_ids(templates, "template_id")
    canonical = json.dumps(raw, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    if _PLACEHOLDER.search(canonical):
        raise ValueError("agentserver.json contains unresolved deployment variables")
    fingerprint = hashlib.sha256(canonical.encode()).hexdigest()
    mapped = {
        cid: f"deploy-{uuid5(NAMESPACE_URL, fingerprint + ':container:' + cid).hex}"
        for cid in container_ids
    }
    now = _utc_now()
    container_rows: list[dict[str, Any]] = []
    for wire in containers:
        _validate_fields(wire, _CONTAINER_FIELDS, _CONTAINER_ALIASES)
        if not isinstance(wire.get("image"), str) or not wire["image"].strip():
            raise ValueError("container image is required")
        row = _wire_to_row(wire)
        row["container_id"] = mapped[wire["container_id"]]
        if len(row["container_id"]) > 100 or len(row["name"]) > 128 or len(row["image"]) > 512:
            raise ValueError("container field exceeds column length")
        data = dict(row.get("data") or {})
        data["_meta"] = {
            "template_name": f"Deployment default · {row['name']} · {fingerprint[:8]}"[:128],
            "description": "Auto-generated from agentserver.json rendered by the deploy tool",
            "enabled": True,
        }
        data["deployment_default"] = {
            "fingerprint": fingerprint,
            "source_container_id": wire["container_id"],
        }
        row.update(
            data=data,
            created_at=now,
            updated_at=now,
            reserve2=None,
            reserve3=None,
            reserve4=None,
            reserve5=None,
        )
        container_rows.append(row)

    template_rows: list[dict[str, Any]] = []
    for wire in templates:
        if wire.get("runtimeClassName"):
            raise ValueError(
                "runtimeClassName is not supported by the current Runtime; cannot import this deployment safely"
            )
        _validate_fields(wire, _TEMPLATE_FIELDS, _TEMPLATE_ALIASES)
        main_cid = wire.get("main_container_id")
        sidecars = wire.get("sidecar_container_ids", [])
        if not isinstance(main_cid, str) or main_cid not in mapped:
            raise ValueError("main_container_id references a missing container")
        if not isinstance(sidecars, list) or any(
            not isinstance(cid, str) or cid not in mapped for cid in sidecars
        ):
            raise ValueError("sidecar_container_ids references a missing container")
        if len({main_cid, *sidecars}) != len([main_cid, *sidecars]):
            raise ValueError("a runtime template cannot bind the same container twice")
        init_sidecars = wire.get("init_sidecar_container_ids", [])
        if not isinstance(init_sidecars, list) or any(
            not isinstance(cid, str) or cid not in mapped for cid in init_sidecars
        ):
            raise ValueError("init_sidecar_container_ids references a missing container")
        if any(cid not in sidecars for cid in init_sidecars):
            raise ValueError(
                "init_sidecar_container_ids entries must also be listed in sidecar_container_ids"
            )
        source_name = wire.get("template_name") or wire["template_id"]
        default_description = (
            "Auto-generated from agentserver.json rendered by the deploy tool; "
            "bind to a cluster before use"
        )
        data = dict(wire.get("data") or {})
        data["deployment_default"] = {
            "fingerprint": fingerprint,
            "source_template_id": wire["template_id"],
            "source": source,
        }
        data["config_sync"] = {"source_template_id": wire["template_id"]}
        tid = str(uuid5(NAMESPACE_URL, fingerprint + ":template:" + wire["template_id"]))
        row = {
            "template_id": tid,
            "template_name": f"Deployment default · {source_name} · {fingerprint[:8]}"[:128],
            "description": wire.get("description") or default_description,
            "namespace": wire.get("namespace") or "default",
            "node_name": wire.get("nodeName", wire.get("node_name")),
            "fs_group": wire.get("fsGroup", wire.get("fs_group")),
            "pod_name": wire.get("pod_name") or "agentserver",
            "sse_path": wire.get("sse_path") or "/sse",
            "kubeconfig": wire.get("kubeconfig"),
            "ready_timeout": int(wire.get("ready_timeout", 300)),
            "ready_poll_interval": int(wire.get("ready_poll_interval", 2)),
            "main_container_id": mapped[main_cid],
            "sidecar_container_ids": [mapped[cid] for cid in sidecars],
            "volumes": wire.get("volumes"),
            "pod_labels": dict(wire.get("pod_labels") or {}),
            "min_idle_pods": int(wire.get("min_idle_pods", 0)),
            "pod_concurrency": int(wire.get("pod_concurrency", 2)),
            "pod_ttl": int(wire.get("pod_ttl", 300)),
            "message_timeout": int(wire.get("message_timeout", 600)),
            "scope_concurrency": int(wire.get("scope_concurrency", 3)),
            "session_ttl": int(wire.get("session_ttl", 60)),
            "periodic_refresh_enabled": bool(wire.get("periodic_refresh_enabled", False)),
            "periodic_refresh_times": list(wire.get("periodic_refresh_times") or []),
            "periodic_refresh_timezone": wire.get("periodic_refresh_timezone") or "Asia/Shanghai",
            "enabled": True if wire.get("enabled") is None else bool(wire["enabled"]),
            "data": data,
            "created_at": now,
            "updated_at": now,
            "reserve1": None,
            "reserve2": None,
            "reserve3": None,
            "reserve4": None,
            "reserve5": [mapped[cid] for cid in init_sidecars],
        }
        template_rows.append(row)

    return {
        "source": source,
        "fingerprint": fingerprint,
        "containers": container_rows,
        "templates": template_rows,
    }


def load_plan(path: Path, *, runtime_namespace: str | None = None) -> dict[str, Any]:
    try:
        payload = path.read_bytes()
    except FileNotFoundError:
        _die(f"未找到 {path}：请先 ./deploy.sh up runtime --render-only（或完整 up runtime）生成 agentserver.json")
    except OSError as exc:
        _die(f"无法读取 {path}: {exc}")
    if len(payload) > _MAX_BYTES:
        _die(f"{path} 超过 1MB 上限")
    try:
        document = json.loads(payload.decode("utf-8"))
    except (UnicodeError, json.JSONDecodeError) as exc:
        _die(f"无法解析 {path}: {exc}")
    try:
        plan = build_deployment_plan(document, str(path), runtime_namespace=runtime_namespace)
    except (ValueError, TypeError) as exc:
        _die(f"agentserver.json 校验失败: {exc}")
    return plan


def _sql_quote(value: Any, dialect: str) -> str:
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        if dialect == "postgresql":
            return "TRUE" if value else "FALSE"
        return "1" if value else "0"
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return str(value)
    if isinstance(value, datetime):
        literal = _sql_dt(value, dialect)
        if dialect == "postgresql":
            return f"'{literal}'::timestamptz"
        return f"'{literal}'"
    if isinstance(value, (dict, list)):
        text = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    else:
        text = str(value)
    # MySQL/MariaDB treat \ as an escape in string literals; PostgreSQL
    # (standard_conforming_strings=on) treats \ as a literal — only quote ''.
    if dialect == "postgresql":
        text = text.replace("'", "''")
    else:
        text = text.replace("\\", "\\\\").replace("'", "''")
    if dialect == "postgresql" and isinstance(value, (dict, list)):
        return f"'{text}'::json"
    return f"'{text}'"


def _row_values(row: dict[str, Any], columns: tuple[str, ...], dialect: str) -> str:
    return ", ".join(_sql_quote(row.get(col), dialect) for col in columns)


def _col_list(columns: tuple[str, ...]) -> str:
    return ", ".join(columns)


def build_probe_sql(dialect: str, *, schema: str = "") -> str:
    lines: list[str] = []
    if dialect == "postgresql":
        if schema:
            safe = schema.replace('"', "")
            lines.append(f'SET search_path TO "{safe}", public;')
        lines.append(
            "SELECT CASE WHEN to_regclass('service_config_container') IS NOT NULL "
            "AND to_regclass('service_config_template') IS NOT NULL "
            "THEN 'IMPORT_DEFAULTS_TABLES_OK' ELSE 'IMPORT_DEFAULTS_TABLES_MISSING' END;"
        )
    else:
        lines.append(
            "SELECT IF(("
            "SELECT COUNT(*) FROM information_schema.tables "
            "WHERE table_schema = DATABASE() "
            "AND table_name IN ('service_config_container','service_config_template')"
            ") >= 2, 'IMPORT_DEFAULTS_TABLES_OK', 'IMPORT_DEFAULTS_TABLES_MISSING');"
        )
    return "\n".join(lines) + "\n"


def build_sql(plan: dict[str, Any], dialect: str, *, schema: str = "") -> str:
    lines: list[str] = []
    if dialect == "postgresql":
        lines.append("BEGIN;")
        if schema:
            safe = schema.replace('"', "")
            lines.append(f'SET search_path TO "{safe}", public;')
    else:
        lines.append("START TRANSACTION;")

    cids = [c["container_id"] for c in plan["containers"]]
    tids = [t["template_id"] for t in plan["templates"]]
    cid_list = ", ".join(_sql_quote(x, dialect) for x in cids) or "NULL"
    tid_list = ", ".join(_sql_quote(x, dialect) for x in tids) or "NULL"

    if dialect == "postgresql":
        lines.append(
            "CREATE TEMP TABLE _import_defaults_before ON COMMIT DROP AS "
            "SELECT 'container'::text AS kind, container_id AS id FROM service_config_container "
            f"WHERE container_id IN ({cid_list}) "
            "UNION ALL "
            "SELECT 'template', template_id FROM service_config_template "
            f"WHERE template_id IN ({tid_list});"
        )
    else:
        lines.append("DROP TEMPORARY TABLE IF EXISTS _import_defaults_before;")
        lines.append(
            "CREATE TEMPORARY TABLE _import_defaults_before (kind VARCHAR(16), id VARCHAR(128));"
        )
        lines.append(
            "INSERT INTO _import_defaults_before (kind, id) "
            "SELECT 'container', container_id FROM service_config_container "
            f"WHERE container_id IN ({cid_list});"
        )
        lines.append(
            "INSERT INTO _import_defaults_before (kind, id) "
            "SELECT 'template', template_id FROM service_config_template "
            f"WHERE template_id IN ({tid_list});"
        )

    for row in plan["containers"]:
        cols = _col_list(_CONTAINER_COLUMNS)
        vals = _row_values(row, _CONTAINER_COLUMNS, dialect)
        cid = _sql_quote(row["container_id"], dialect)
        if dialect == "postgresql":
            lines.append(
                f"INSERT INTO service_config_container ({cols}) "
                f"SELECT {vals} WHERE NOT EXISTS ("
                f"SELECT 1 FROM service_config_container WHERE container_id = {cid});"
            )
        else:
            lines.append(
                f"INSERT INTO service_config_container ({cols}) "
                f"SELECT {vals} FROM DUAL WHERE NOT EXISTS ("
                f"SELECT 1 FROM service_config_container WHERE container_id = {cid});"
            )

    for row in plan["templates"]:
        cols = _col_list(_TEMPLATE_COLUMNS)
        vals = _row_values(row, _TEMPLATE_COLUMNS, dialect)
        tid = _sql_quote(row["template_id"], dialect)
        if dialect == "postgresql":
            lines.append(
                f"INSERT INTO service_config_template ({cols}) "
                f"SELECT {vals} WHERE NOT EXISTS ("
                f"SELECT 1 FROM service_config_template WHERE template_id = {tid});"
            )
        else:
            lines.append(
                f"INSERT INTO service_config_template ({cols}) "
                f"SELECT {vals} FROM DUAL WHERE NOT EXISTS ("
                f"SELECT 1 FROM service_config_template WHERE template_id = {tid});"
            )

    if dialect == "postgresql":
        lines.append(
            "SELECT 'IMPORT_DEFAULTS_RESULT' AS tag, "
            "GREATEST(("
            f"SELECT COUNT(*) FROM service_config_container WHERE container_id IN ({cid_list})"
            ") - (SELECT COUNT(*) FROM _import_defaults_before WHERE kind = 'container'), 0) AS created_c, "
            "(SELECT COUNT(*) FROM _import_defaults_before WHERE kind = 'container') AS skipped_c, "
            "GREATEST(("
            f"SELECT COUNT(*) FROM service_config_template WHERE template_id IN ({tid_list})"
            ") - (SELECT COUNT(*) FROM _import_defaults_before WHERE kind = 'template'), 0) AS created_t, "
            "(SELECT COUNT(*) FROM _import_defaults_before WHERE kind = 'template') AS skipped_t;"
        )
    else:
        # MySQL/MariaDB: a TEMPORARY table cannot be opened more than once in the
        # same statement (ERROR 1137 Can't reopen table). Snapshot counts first.
        lines.append(
            "SELECT COUNT(*) INTO @import_defaults_before_c "
            "FROM _import_defaults_before WHERE kind = 'container';"
        )
        lines.append(
            "SELECT COUNT(*) INTO @import_defaults_before_t "
            "FROM _import_defaults_before WHERE kind = 'template';"
        )
        lines.append(
            "SELECT 'IMPORT_DEFAULTS_RESULT' AS tag, "
            "GREATEST(("
            f"SELECT COUNT(*) FROM service_config_container WHERE container_id IN ({cid_list})"
            ") - @import_defaults_before_c, 0) AS created_c, "
            "@import_defaults_before_c AS skipped_c, "
            "GREATEST(("
            f"SELECT COUNT(*) FROM service_config_template WHERE template_id IN ({tid_list})"
            ") - @import_defaults_before_t, 0) AS created_t, "
            "@import_defaults_before_t AS skipped_t;"
        )
    lines.append("COMMIT;")
    return "\n".join(lines) + "\n"


def _preview(plan: dict[str, Any]) -> None:
    _log.info("source=%s", plan["source"])
    _log.info("fingerprint=%s", plan["fingerprint"])
    _log.info(
        "containers=%s templates=%s",
        len(plan["containers"]),
        len(plan["templates"]),
    )
    for row in plan["containers"]:
        _log.info(
            "  container id=%s name=%s image=%s",
            row["container_id"],
            row["name"],
            row["image"],
        )
    for row in plan["templates"]:
        _log.info(
            "  template id=%s name=%s namespace=%s main=%s",
            row["template_id"],
            row["template_name"],
            row["namespace"],
            row["main_container_id"],
        )


# 管理面库/表尚未由 manager up 初始化时的客户端报错（软跳过，不阻断产品面 up）
_MANAGER_DB_NOT_READY_MARKERS = (
    "doesn't exist",
    "does not exist",
    "no such table",
    "unknown database",  # MariaDB/MySQL：客户端以库名为默认库连接时（ERROR 1049）
    "unknown schema",
    "3d000",  # SQLSTATE invalid_catalog_name（PG：database does not exist）
    "3f000",  # SQLSTATE invalid_schema_name
)


def _manager_db_not_ready(err: str) -> bool:
    lowered = err.lower()
    return any(marker in lowered for marker in _MANAGER_DB_NOT_READY_MARKERS)


_MANAGER_DB_NOT_READY_MSG = (
    "管理面库或模板表尚未就绪：请先 ./deploy.sh manager up 初始化后再导入"
)


def _run_sql(sql: str, command: list[str]) -> str:
    try:
        proc = subprocess.run(
            command,
            input=sql,
            text=True,
            capture_output=True,
            check=False,
        )
    except FileNotFoundError:
        _die(f"无法执行 SQL 客户端: {command[0]}")
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()
        if _manager_db_not_ready(err):
            _die(_MANAGER_DB_NOT_READY_MSG)
        _die(f"SQL 执行失败 (exit {proc.returncode}): {err or 'no stderr'}")
    return proc.stdout or ""


def _parse_result(output: str) -> dict[str, int]:
    """Parse IMPORT_DEFAULTS_RESULT row from mysql --batch (tab) or psql -A ('|')."""
    result: dict[str, int] | None = None
    for line in output.splitlines():
        if "IMPORT_DEFAULTS_RESULT" not in line:
            continue
        # mysql --batch: tab/space separated; psql -t -A: pipe-separated (no spaces).
        parts = re.split(r"[|\s]+", line.strip())
        nums = [p for p in parts if re.fullmatch(r"\d+", p)]
        if len(nums) >= 4:
            result = {
                "created_c": int(nums[-4]),
                "skipped_c": int(nums[-3]),
                "created_t": int(nums[-2]),
                "skipped_t": int(nums[-1]),
            }
            break
    if result is None:
        # Inserts already committed before this SELECT is parsed; do not treat as
        # a hard failure that implies "nothing was written".
        _log.warning(
            "未解析到 IMPORT_DEFAULTS_RESULT（写入可能已成功），SQL 输出:\n%s",
            output,
        )
        return {
            "created_c": 0,
            "skipped_c": 0,
            "created_t": 0,
            "skipped_t": 0,
        }
    return result


def _split_sql_command_argv(argv: list[str]) -> tuple[list[str], list[str] | None]:
    """Split ``--sql-command`` and everything after it out of argv.

    ``argparse.REMAINDER`` stops at a bare ``--``, which breaks
    ``kubectl/oc exec ... -- env MYSQL_PWD=... mysql ...``.  Pull the client
    argv out before argparse so kubectl's option terminator is preserved.
    """
    try:
        idx = argv.index("--sql-command")
    except ValueError:
        return argv, None
    return argv[:idx], argv[idx + 1:]


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stderr)
    argv_rest, sql_command = _split_sql_command_argv(sys.argv[1:])
    parser = argparse.ArgumentParser(
        description="Init Manager DB defaults from agentserver.json",
        epilog=(
            "Apply mode: pass --sql-command <argv...> as the final option; "
            "everything after it is the SQL client command (may include a bare --)."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--from", dest="source", required=True, help="agentserver.json path")
    parser.add_argument(
        "--dialect",
        choices=("mariadb", "mysql", "postgresql"),
        required=True,
    )
    parser.add_argument("--schema", default="", help="PostgreSQL schema (manager ns)")
    parser.add_argument(
        "--runtime-namespace",
        default="",
        help="Runtime plane namespace written into templates[].namespace",
    )
    parser.add_argument("--dry-run", action="store_true")
    # Declared for --help only; real values are taken from _split_sql_command_argv.
    parser.add_argument(
        "--sql-command",
        nargs="*",
        default=None,
        help="External SQL client argv (must be last; reads SQL on stdin); required unless --dry-run",
    )
    args = parser.parse_args(argv_rest)
    runtime_ns = (args.runtime_namespace or "").strip() or None
    plan = load_plan(Path(args.source), runtime_namespace=runtime_ns)
    if args.dry_run:
        _preview(plan)
        return
    command = list(sql_command if sql_command is not None else (args.sql_command or []))
    if not command:
        _die("apply 模式需要 --sql-command ...")
    dialect = "postgresql" if args.dialect == "postgresql" else "mysql"
    probe_out = _run_sql(build_probe_sql(dialect, schema=args.schema), command)
    if "IMPORT_DEFAULTS_TABLES_OK" not in probe_out:
        _die(_MANAGER_DB_NOT_READY_MSG)
    sql = build_sql(plan, dialect, schema=args.schema)
    output = _run_sql(sql, command)
    stats = _parse_result(output)
    _log.info(
        "fingerprint=%s containers created=%s skipped=%s templates created=%s skipped=%s",
        plan["fingerprint"],
        stats["created_c"],
        stats["skipped_c"],
        stats["created_t"],
        stats["skipped_t"],
    )


if __name__ == "__main__":
    try:
        main()
    except InitError as exc:
        raise SystemExit(exc.code) from None
