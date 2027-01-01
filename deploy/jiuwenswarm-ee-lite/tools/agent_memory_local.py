#!/usr/bin/env python3
"""Run the real agent-memory trusted HTTP server on a loopback port.

The checkout's production EE entrypoint binds all interfaces and hardcodes port
8137.  Lite runs on one machine and must keep its listener on loopback, so this
launcher composes the same trusted authenticator/server classes with an explicit
host and port.  The gateway credential is read from the environment and never
written into configuration.
"""
import argparse
import importlib.util
import os
from pathlib import Path
import sys
from dataclasses import replace


def _load_entrypoint(repo: Path):
    script = repo / "docker" / "jiuwenswarm-ee" / "serve.py"
    if not script.is_file():
        raise SystemExit(f"agent-memory trusted entrypoint not found: {script}")
    spec = importlib.util.spec_from_file_location("agent_memory_ee_serve", script)
    if spec is None or spec.loader is None:
        raise SystemExit(f"cannot load agent-memory trusted entrypoint: {script}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True)
    parser.add_argument("--config", required=True)
    parser.add_argument("--memory-data-root", default="")
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()

    repo = Path(args.repo).resolve()
    sys.path.insert(0, str(repo))
    sys.path.insert(0, str(repo / "jiuwen_memory_entry" / "core"))
    module = _load_entrypoint(repo)
    # The current EE entrypoint does not list delete in its internal verb set.
    # Lite nevertheless needs the delete assertion for S3; keep this narrow
    # compatibility shim here instead of modifying the read-only reference
    # checkout. The production S4 entrypoint must carry the equivalent verb.
    module._MEMORY_VERBS = frozenset((*module._MEMORY_VERBS, "delete"))

    gateway_key = os.environ.get("JIUWEN_MEMORY_API_KEY", "").strip()
    if not gateway_key:
        raise SystemExit("JIUWEN_MEMORY_API_KEY is required for trusted agent-memory")
    layer = module.load_layer(args.config)
    authenticator = layer["memory_api"]["security"]["default"]["params"]["authenticator"]
    if authenticator.get("target") != "trusted":
        raise SystemExit("agent-memory lite config must use trusted authentication")
    if args.memory_data_root:
        try:
            markdown_params = layer["memory_api"]["markdown_store"]["default"]["params"]
        except (KeyError, TypeError) as exc:
            raise SystemExit("agent-memory config must define markdown_store.default.params") from exc
        if not isinstance(markdown_params, dict):
            raise SystemExit("agent-memory markdown_store.default.params must be an object")
        markdown_params["root"] = args.memory_data_root
    # The Secret bypasses the rendered config and node overrides, as in EE.
    authenticator["params"] = {"gateway_key": gateway_key, "key_store": {"target": "memory"}}
    config = module.load_config([module.OFFLINE, layer])
    server = module.EnterpriseHttpServer.build(replace(config, config_paths=(args.config,)))
    server.gateway_key = gateway_key
    server.portal_enabled = False
    server.serve("127.0.0.1", args.port)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
