#!/usr/bin/env bash
# Wrapper so the gate can be run as `bash scripts/verify-classloader-identity.sh` from anywhere.
# The checks themselves are in verify-classloader-identity.py: surefire reports are read back class
# by class, the lookup sites are scanned, and the plugin-unload test is run once with the unload
# call disabled — a one-line maven exit cannot prove any of that.
set -u
exec python3 "$(cd "$(dirname "$0")" && pwd)/verify-classloader-identity.py" "$@"
