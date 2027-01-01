#!/usr/bin/env python3
"""Validate the host-level memory track switch before starting lite services."""

from __future__ import annotations

import argparse

SUPPORTED = ("jiuwen2", "lite")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("provider", nargs="?", default="jiuwen2")
    args = parser.parse_args()
    if args.provider not in SUPPORTED:
        parser.error("MEMORY_PROVIDER must be one of: " + ", ".join(SUPPORTED))
    print(args.provider)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
