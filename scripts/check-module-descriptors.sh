#!/usr/bin/env bash
#
# Check the capability (plugin) jars' module identity.
#
# A capability jar is loaded through a URLClassLoader on the class path (one PluginClassLoader per
# jar). It must NOT carry a JPMS descriptor: shading copies slf4j-api's own
# META-INF/versions/9/module-info.class into the jar, and a multi-release jar whose descriptor is
# under META-INF/versions/9 has a package set equal to the versioned classes only, so the jar root's
# real classes (the plugin and the relocated SLF4J) fall outside the module and cannot load on a
# module path ('NoClassDefFoundError: ...shade.org.slf4j.LoggerFactory'). With no descriptor the
# jar is a plain class-path jar, and still resolves as an automatic module when someone puts it on
# a module path.
#
# This checks both: (1) no plugin jar carries a module-info.class, and (2) each jar is resolvable as
# an automatic module.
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
  # (1) A capability jar must carry no module descriptor (see the header for why).
  if unzip -l "$jar" 2>/dev/null | grep -q 'module-info.class'; then
    echo "FAIL: $(basename "$jar") carries a module-info.class; a class-path capability jar must not"
    fail=1
    continue
  fi
  # (2) It must still resolve as an automatic module when put on a module path.
  if ! java --module-path "$jar" --list-modules >/dev/null 2>/tmp/moderr; then
    echo "FAIL: $(basename "$jar") does not resolve as a module:"
    sed 's/^/    /' /tmp/moderr
    fail=1
  fi
done

echo ""
if [ "$fail" -eq 0 ]; then
  echo "CAPABILITY JAR IDENTITY OK on $count jar(s): no descriptor, each resolvable as an automatic module"
  exit 0
fi
echo "MODULE DESCRIPTOR CHECK FAILED" >&2
exit 1
