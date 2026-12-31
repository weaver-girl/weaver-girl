#!/usr/bin/env bash
#
# Check that every shipped capability jar carries its plugin metadata, and that the metadata
# agrees with the plugin it describes.
#
# The check itself lives in scripts/check-plugin-metadata.py — a jar is read with zipfile and
# properties are parsed by key, which is more honest than grepping a binary. This wrapper exists
# so the check reads the same way as the repo's other bash gates, and so a caller that only knows
# the .sh name keeps working.
#
# Usage: scripts/check-plugin-metadata.sh [plugins-dir]
#        (default: weaver-girl-agent/target/plugins; source check always runs)
#
set -euo pipefail

REPO=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO"

exec python3 scripts/check-plugin-metadata.py "$@"
