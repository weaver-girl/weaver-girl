#!/usr/bin/env bash
# The plugin-evidence gate: run the PluginTestHarness end-to-end suite against the *packaged* plugin
# jars and refuse to pass unless it really ran. The work lives in the sibling .py (surefire XML is
# read back class by class, stale jars are reinstalled, the run has a wall-clock budget); this
# wrapper only makes the gate callable as `bash scripts/check-plugin-harness.sh`, the way the other
# scripts/verify-*.sh gates are.
exec python3 "$(dirname "$0")/check-plugin-harness.py" "$@"
