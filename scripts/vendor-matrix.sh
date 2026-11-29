#!/usr/bin/env bash
#
# Multi-vendor JVM compatibility matrix for weaver-girl.
#
# cross-jdk-smoke.sh proves the agent attaches and intercepts on a list of JDKs you hand it.
# This discovers every JDK on the machine, groups them by (vendor, version), and runs the smoke
# across that matrix — so a difference in class-loading or JVM internals between Zulu, Corretto,
# Temurin, system OpenJDK, OpenJ9 or GraalVM shows up as a failing row instead of an unnoticed
# gap. Every JDK is reported with its vendor so the log says which VM a PASS actually covers.
#
# Usage:
#   scripts/vendor-matrix.sh                    # discover and run every JDK found
#   scripts/vendor-matrix.sh /path/java ...     # explicit JDK binaries
#   SKIP_BUILD=1 scripts/vendor-matrix.sh       # reuse an already-built agent + sample
#
# Discovery looks in $JDK_MATRIX_DIRS (default: /usr/lib/jvm and ~/.sdkman/candidates/java),
# follows one level of subdirectories (sdkman layout is <candidate>/bin/java, /usr/lib/jvm is
# <jdk>/bin/java), and de-duplicates by canonical path.
#
set -euo pipefail

REPO=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO"

# ---- Collect candidate java binaries --------------------------------------
jdk_bins=()
if [ "$#" -gt 0 ]; then
  jdk_bins=("$@")
else
  search_dirs="${JDK_MATRIX_DIRS:-/usr/lib/jvm $HOME/.sdkman/candidates/java}"
  for base in $search_dirs; do
    [ -d "$base" ] || continue
    # <base>/bin/java and <base>/<jdk>/bin/java
    for candidate in "$base"/*/bin/java "$base"/bin/java; do
      [ -x "$candidate" ] && jdk_bins+=("$candidate")
    done
  done
fi

# De-duplicate by canonical path and drop a redundant `current` symlink target.
declare -A seen
unique=()
for j in "${jdk_bins[@]}"; do
  [ -x "$j" ] || continue
  key=$(readlink -f "$j" 2>/dev/null || echo "$j")
  case "$j" in *"/current/"*) continue;; esac
  if [ -z "${seen[$key]:-}" ]; then
    seen[$key]=1
    unique+=("$j")
  fi
done

if [ "${#unique[@]}" -eq 0 ]; then
  echo "No JDKs found. Set JDK_MATRIX_DIRS or pass java binaries as args." >&2
  exit 1
fi

# ---- Report the discovered matrix ---------------------------------------
echo "== Discovered JVM matrix =="
declare -A version_count
for j in "${unique[@]}"; do
  v=$("$j" -version 2>&1 | head -1)
  vm=$("$j" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.vendor = //p' | head -1)
  [ -n "$vm" ] || vm="?"
  echo "  $j"
  echo "      $v  [vendor: $vm]"
  version_count["$v"]=$(( ${version_count["$v"]:-0} + 1 ))
done
echo "  ${#unique[@]} JVM(s)"

# ---- Run the existing smoke over the whole set ---------------------------
# cross-jdk-smoke already builds once and loops over each JDK; handing it the discovered
# binaries is all this script adds (plus the vendor report above).
exec "$REPO/scripts/cross-jdk-smoke.sh" "${unique[@]}"
