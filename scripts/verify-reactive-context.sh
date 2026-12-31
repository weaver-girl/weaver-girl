#!/usr/bin/env bash
# Prove the reactor and kotlin plugins carry the caller's context across the threads those
# libraries run on — and that the tests fail when the hook is disabled.
exec python3 "$(dirname "$0")/verify-reactive-context.py" "$@"
