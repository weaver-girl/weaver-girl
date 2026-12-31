#!/usr/bin/env bash
exec python3 "$(dirname "$0")/verify-alert-rules.py" "$@"
