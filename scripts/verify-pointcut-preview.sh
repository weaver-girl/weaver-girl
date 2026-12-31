#!/usr/bin/env bash
# Wrapper so the gate can be run as `bash scripts/verify-pointcut-preview.sh` from anywhere.
# The checks themselves are in verify-pointcut-preview.py.
set -u
exec python3 "$(cd "$(dirname "$0")" && pwd)/verify-pointcut-preview.py" "$@"
