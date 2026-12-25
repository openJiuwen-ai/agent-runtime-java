#!/usr/bin/env python3
"""Start the Java Agent Server from the Runtime subprocess launcher.

Runtime passes its historical --port argument for Python, but Java E2A shares the
HTTP/SSE listener. JAVA_LITE_AGENT_JAR supplies the deployment artifact.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", default="0", help="Legacy Python WebSocket port; unused by Java")
    args, _ = parser.parse_known_args()
    del args
    jar = Path(os.environ["JAVA_LITE_AGENT_JAR"])
    if not jar.is_file():
        raise SystemExit(f"Java Agent Server JAR does not exist: {jar}")
    port = os.environ.get("AGENT_HTTP_PORT")
    if not port or int(port) < 1:
        raise SystemExit("Runtime did not allocate a valid AGENT_HTTP_PORT")
    host = os.environ.get("AGENT_SERVER_HOST", "127.0.0.1")
    java = Path(os.environ.get("JAVA_HOME", "")) / "bin" / (
        "java.exe" if os.name == "nt" else "java")
    if not java.is_file():
        java = Path(os.environ.get("JAVA_LITE_JAVA", "java"))
    command = [str(java), "-jar", str(jar), f"--server.port={port}",
               f"--server.address={host}"]
    print(f"Starting Java Agent Server on {host}:{port}", flush=True)
    completed = subprocess.run(command, env=os.environ.copy(), check=False)
    return completed.returncode


if __name__ == "__main__":
    sys.exit(main())
