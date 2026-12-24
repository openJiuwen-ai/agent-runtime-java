# coding: utf-8
"""Launcher that lets the Runtime Manager (deploy_mode=subprocess) start the Java AgentServer.

The manager calls ``<python> <this script> --port <AGENT_SERVER_PORT>`` and waits until a TCP
connection to ``AGENT_HTTP_PORT`` succeeds (that port becomes the published ``pod_sse_url``).
Each pod gets its own ``JIUWENSWARM_DATA_DIR``, so the sessions and the projects of different
pods never mix. This script:

1. writes ``<data dir>/config/config.yaml`` pointing at the mock model (``EE_MOCK_MODEL_BASE``),
2. starts the Java jar with ``--server.port=<AGENT_HTTP_PORT> --server.address=127.0.0.1``
   (Spring Boot command-line overrides; the Java server does not read ``AGENT_HTTP_PORT`` itself,
   and without the address it would listen on every network interface),
3. blocks until the Java process exits and returns its exit code, so the manager's
   ``taskkill /T`` ends the server together with this launcher.

The manager starts this script with a whitelisted environment that does not inherit the
environment of the manager process. Everything the pod needs therefore arrives in the ``env``
of the container in the scope template (``POST /api/session/config_sync``):

  ``EE_MOCK_MODEL_BASE``  OpenAI-compatible base URL of the model, required
  ``EE_JAVA_EXE``         path of java.exe; the PATH of the pod environment is not reliable
  ``EE_JAVA_MODEL_NAME``  model name written into the pod config, default ``mock-model``
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import time
from pathlib import Path

# scripts/<this file> -> <repository root>
REPO = Path(__file__).resolve().parents[1]
MODEL_NAME = os.environ.get("EE_JAVA_MODEL_NAME", "mock-model")


def log(message: str) -> None:
    # line-buffered on purpose: the manager redirects this stream to the pod's agent.log and reads
    # it when a deploy fails, so a launcher that exits early must have flushed its reason already.
    sys.stdout.write(f"[java-launcher] {time.strftime('%H:%M:%S')} {message}\n")
    sys.stdout.flush()
    sys.stderr.flush()


def find_jar() -> Path | None:
    """The server jar, named after the ``revision`` property of the root pom."""
    pom = REPO / "pom.xml"
    try:
        match = re.search(r"<revision>\s*([^<\s]+)\s*</revision>", pom.read_text(encoding="utf-8"))
    except OSError:
        return None
    if not match:
        return None
    jar = REPO / "service" / "agent-service-server" / "target" / f"agent-service-server-{match.group(1)}.jar"
    return jar if jar.is_file() else None


def write_model_config(data_dir: Path, mock_base: str) -> Path:
    config_dir = data_dir / "config"
    config_dir.mkdir(parents=True, exist_ok=True)
    config_file = config_dir / "config.yaml"
    config_file.write_text(
        "\n".join(
            [
                "models:",
                "  defaults:",
                "    - is_default: true",
                "      alias: default",
                "      model_client_config:",
                f"        model_name: {MODEL_NAME}",
                f"        api_base: {mock_base}",
                "        api_key: mock-key",
                "        client_provider: OpenAI",
                "        timeout: 120",
                "",
            ]
        ),
        encoding="utf-8",
    )
    return config_file


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", default="0", help="AGENT_SERVER_PORT allocated by the manager (unused by Java)")
    args = parser.parse_args()

    http_port = os.environ.get("AGENT_HTTP_PORT", "").strip()
    data_dir = os.environ.get("JIUWENSWARM_DATA_DIR", "").strip()
    mock_base = os.environ.get("EE_MOCK_MODEL_BASE", "").strip()
    if not http_port:
        log("AGENT_HTTP_PORT is not set; the manager must allocate the HTTP port first")
        return 2
    if not mock_base:
        log("EE_MOCK_MODEL_BASE is not set; put it in the container env of the scope template")
        return 2
    jar = find_jar()
    if not jar:
        log(f"jar not found under {REPO / 'service' / 'agent-service-server' / 'target'}; build the server module first")
        return 2

    if data_dir:
        pod_data_dir = Path(data_dir)
    else:
        pod_data_dir = Path(os.environ.get("HOME", ".")).resolve() / "profile"
        os.environ["JIUWENSWARM_DATA_DIR"] = str(pod_data_dir)
    config_file = write_model_config(pod_data_dir, mock_base)

    command = [
        os.environ.get("EE_JAVA_EXE", "java"),
        "-Dfile.encoding=UTF-8",
        "-jar",
        str(jar),
        f"--server.port={http_port}",
        "--server.address=127.0.0.1",
    ]
    log(f"data dir   : {pod_data_dir}")
    log(f"config     : {config_file}")
    log(f"http port  : {http_port} on 127.0.0.1 (ws port argument ignored: {args.port})")
    log(f"model      : {MODEL_NAME} @ {mock_base}")
    sys.stdout.flush()
    return subprocess.call(command)


if __name__ == "__main__":
    try:
        code = main()
    except SystemExit as exc:
        # argparse and sys.exit inside main() are not errors; keep their exit code.
        code = exc.code if isinstance(exc.code, int) else 1
    except BaseException:  # noqa: BLE001 - the pod log is the only place a failed deploy can explain itself
        import traceback

        sys.stderr.write("[java-launcher] uncaught error\n")
        sys.stderr.write(traceback.format_exc())
        sys.stderr.flush()
        code = 3
    sys.stdout.flush()
    sys.stderr.flush()
    sys.exit(code)
