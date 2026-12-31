#!/usr/bin/env bash
# Wrapper so the gate can be run as `bash scripts/verify-virtual-threads.sh` from anywhere.
# The checks themselves are in verify-virtual-threads.py.
set -u
exec python3 "$(cd "$(dirname "$0")" && pwd)/verify-virtual-threads.py" "$@"
