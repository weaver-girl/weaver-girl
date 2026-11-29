#!/usr/bin/env bash
#
# Check that every plugin jar's JPMS descriptor is self-consistent: a module descriptor must not
# require a module whose packages the shade step already relocated *into* the same jar. The
# historical bug: 'requires org.slf4j' while the jar carries the relocated SLF4J under
# com.github.cc11001100.weavergirl.shade.org.slf4j, so on a module path resolution failed with
# 'Module org.slf4j not found'.
#
# This resolves each descriptor the way the JVM would (java --module-path … --list-modules), so it
# catches any future descriptor that names a module the jar does not actually have.
#
# Usage: scripts/check-module-descriptors.sh [plugins-dir]   (default: weaver-girl-agent/target/plugins)
#
set -euo pipefail

REPO=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO"

PLUGIN_DIR="${1:-weaver-girl-agent/target/plugins}"
API_JAR=$(find weaver-girl-api/target -maxdepth 1 -name 'weaver-girl-api-*.jar' ! -name '*sources*' ! -name '*javadoc*' | head -1)
[ -n "$API_JAR" ] || { echo "FAIL: weaver-girl-api jar not built (run 'mvnw package -DskipTests')" >&2; exit 1; }
[ -d "$PLUGIN_DIR" ] || { echo "SKIP: no plugin dir at $PLUGIN_DIR (build the agent first)" >&2; exit 1; }

fail=0
count=0
for jar in "$PLUGIN_DIR"/*.jar; do
  [ -e "$jar" ] || continue
  count=$((count + 1))
  # The module name is the descriptor's declared name, not the file name.
  name=$(unzip -p "$jar" META-INF/versions/9/module-info.class 2>/dev/null \
          | javap - 2>/dev/null | grep -oE 'module [^@]+' | sed 's/module //; s/ //g' || true)
  if [ -z "$name" ]; then
    echo "SKIP (no descriptor): $(basename "$jar")"
    continue
  fi
  # Resolve exactly what the JVM would: the plugin jar next to the api jar, on a module path.
  if ! java --module-path "$jar:$API_JAR" --add-modules "$name" --list-modules >/dev/null 2>/tmp/moderr; then
    echo "FAIL: $(basename "$jar") ($name) does not resolve:"
    sed 's/^/    /' /tmp/moderr
    fail=1
  fi
done

echo ""
if [ "$fail" -eq 0 ]; then
  echo "MODULE DESCRIPTORS OK on $count plugin jar(s)"
  exit 0
fi
echo "MODULE DESCRIPTOR CHECK FAILED" >&2
exit 1
