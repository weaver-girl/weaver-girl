#!/usr/bin/env bash
# Wrapper so the gate can be run as `bash scripts/verify-hook-diagnostics.sh` from anywhere.
# The checks themselves are in verify-hook-diagnostics.py: surefire reports are read back class by
# class and an end-to-end probe runs on the built classes, which a one-line maven exit cannot prove.
set -u
exec python3 "$(cd "$(dirname "$0")" && pwd)/verify-hook-diagnostics.py" "$@"
