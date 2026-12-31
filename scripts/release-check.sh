#!/usr/bin/env bash
# Reproducible release gate. Every command is a hard failure.
#
# Usage:
#   scripts/release-check.sh                    # the full gate (requires JDK 17)
#   scripts/release-check.sh --supply-chain-only # SBOM, reproducibility, wrapper pin, NOTICE
#
# `--supply-chain-only` deliberately skips the JDK 17 prerequisite: the supply-chain checks read
# a BOM and hash two jars, so they run on any JDK, and a contributor on JDK 21 keeps the ability
# to check the chain without a second toolchain. The full gate still demands 17 because the
# publication artifacts it verifies are built by the pinned release toolchain.
set -euo pipefail
cd "$(dirname "$0")/.."

supply_chain_only=false
case "${1:-}" in
  --supply-chain-only) supply_chain_only=true ;;
  "") ;;
  *) echo "FAIL: unknown argument $1 (expected --supply-chain-only)" >&2; exit 2 ;;
esac

if $supply_chain_only; then
  # The check regenerates the BOM itself (the goal is bound to `validate`), so this works from a
  # cold checkout too. `--build` additionally packages the whole reactor first.
  if [[ -n "${2:-}" ]]; then
    exec python3 scripts/supply-chain-check.py "$2"
  fi
  exec python3 scripts/supply-chain-check.py
fi

# The gate must be checkable from any shell, including one whose default `java` (and, as happens
# here, whose JAVA_HOME) is 21. Find JDK 17 ourselves and hand it to `mvnw` through JAVA_HOME, so
# the prerequisite check and the build use the same toolchain.
java_major_of() {
  "$1" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1
}
jdk17_home=""
candidates=()
if [[ -n "${JAVA_HOME:-}" ]]; then candidates+=("$JAVA_HOME"); fi
shopt -s nullglob
for candidate in "${HOME}/.sdkman/candidates/java/17"* /usr/lib/jvm/java-17-* /usr/lib/jvm/java-1.17-*; do
  candidates+=("$candidate")
done
shopt -u nullglob
for candidate in "${candidates[@]}"; do
  if [[ -x "$candidate/bin/java" && "$(java_major_of "$candidate/bin/java")" == "17" ]]; then
    jdk17_home="$candidate"
    break
  fi
done
if [[ -z "$jdk17_home" ]]; then
  echo "FAIL: release builds require JDK 17; none found in JAVA_HOME, ~/.sdkman/candidates/java or /usr/lib/jvm" >&2
  exit 1
fi
export JAVA_HOME="$jdk17_home"
export PATH="$JAVA_HOME/bin:$PATH"
echo "== JDK: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1) ($JAVA_HOME) =="

echo "== clean quality-gated build =="
./mvnw -B -Pquality-gate clean verify

echo "== required publication artifacts =="
# weaver-girl-plugins is an aggregator POM now; each built-in plugin and each optional bridge
# publishes its own jar.
modules="weaver-girl-annotation weaver-girl-annotation-runtime weaver-girl-api weaver-girl-core weaver-girl-testkit weaver-girl-bridge-micrometer weaver-girl-bridge-aopalliance weaver-girl-agent"
# Plugins are grouped under family aggregator POMs (weaver-girl-plugins/<family>/weaver-girl-plugin-*),
# so find them recursively rather than with a one-level glob.
for plugin in \
    $(find weaver-girl-plugins -mindepth 2 -maxdepth 2 -type d -name 'weaver-girl-plugin-*' | sort) \
    weaver-girl-runtime-plugins/weaver-girl-runtime-*; do
  modules="$modules $plugin"
done
for module_dir in $modules; do
  # Child modules inherit their version from the parent, so read it there. The artifact name is
  # the module directory, not the path.
  version="$(sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' pom.xml | head -1)"
  [[ -n "$version" ]] || { echo "FAIL: cannot determine version for $module_dir" >&2; exit 1; }
  module="$(basename "$module_dir")"
  for suffix in .jar -sources.jar -javadoc.jar; do
    artifact="$module_dir/target/${module}-${version}${suffix}"
    [[ -f "$artifact" ]] || { echo "FAIL: missing $artifact" >&2; exit 1; }
  done
done

agent_jar="$(find weaver-girl-agent/target -maxdepth 1 -type f -name 'weaver-girl-agent-*.jar' ! -name '*sources*' ! -name '*javadoc*' ! -name '*attach-cli*' ! -name 'original-*' | head -1)"
[[ -n "$agent_jar" ]] || { echo "FAIL: agent jar missing" >&2; exit 1; }
# Capture output first: under `pipefail`, `unzip ... | grep -q` can report SIGPIPE (141) when
# grep exits on the first match while unzip is still writing.
manifest="$(unzip -p "$agent_jar" META-INF/MANIFEST.MF)"
[[ "$manifest" == *"Premain-Class:"* ]] || { echo "FAIL: agent jar has no Premain-Class" >&2; exit 1; }
[[ "$manifest" == *"Agent-Class:"* ]] || { echo "FAIL: agent jar has no Agent-Class" >&2; exit 1; }
# The operator CLI ships as its own jar; the agent jar must NOT carry a Main-Class (that invites
# `java -jar agent.jar`, which does nothing).
[[ "$manifest" != *"Main-Class:"* ]] || { echo "FAIL: agent jar must not declare Main-Class (the CLI is attach-cli.jar)" >&2; exit 1; }
cli_jar="$(find weaver-girl-agent/target -maxdepth 1 -type f -name 'weaver-girl-agent-*-attach-cli.jar' | head -1)"
[[ -n "$cli_jar" ]] || { echo "FAIL: attach-cli jar missing" >&2; exit 1; }
unzip -p "$cli_jar" META-INF/MANIFEST.MF | grep -q '^Main-Class:' \
  || { echo "FAIL: attach-cli jar has no Main-Class" >&2; exit 1; }
sha256sum "$agent_jar" > "$agent_jar.sha256"

# The agent carries no built-in plugin classes: it discovers them from the plugins/ directory
# next to the jar. A jar-only release would attach and instrument nothing, so the distribution
# archive is a hard requirement, not a convenience.
dist_zip="weaver-girl-agent/target/weaver-girl-agent-${version}-dist.zip"
[[ -f "$dist_zip" ]] || { echo "FAIL: missing distribution archive $dist_zip" >&2; exit 1; }
dist_listing="$(unzip -l "$dist_zip")"
[[ "$dist_listing" == *"weaver-girl-agent-${version}.jar"* ]] \
  || { echo "FAIL: distribution archive has no agent jar" >&2; exit 1; }
# The operator CLI travels with the agent: without attach-cli.jar the distribution has no
# supported way to attach to a running JVM.
[[ "$dist_listing" == *"/attach-cli.jar"* ]] \
  || { echo "FAIL: distribution archive has no attach-cli.jar" >&2; exit 1; }
plugin_count="$(printf '%s\n' "$dist_listing" | grep -c 'plugins/weaver-girl-plugin-.*\.jar$')"
[[ "$plugin_count" -gt 0 ]] || { echo "FAIL: distribution archive has no plugin jars" >&2; exit 1; }
for required in servlet jdbc; do
  [[ "$dist_listing" == *"/plugins/weaver-girl-plugin-${required}-"* ]] \
    || { echo "FAIL: distribution archive is missing the ${required} plugin" >&2; exit 1; }
done
echo "distribution archive: $dist_zip ($plugin_count plugin jars)"
sha256sum "$dist_zip" > "$dist_zip.sha256"

# Every plugin jar's JPMS descriptor must resolve on a module path: a descriptor that names a
# module the shade step relocated into the jar (the earlier 'requires org.slf4j' bug) is a
# descriptor a consumer cannot use. This resolves each descriptor the way the JVM would.
bash scripts/check-module-descriptors.sh || { echo "FAIL: a plugin module descriptor does not resolve" >&2; exit 1; }

echo "== documentation =="
python3 scripts/check-docs-links.py

echo "== plugin catalogue =="
# Generated from the sources and cross-checked against the jars the build just produced, so this
# belongs after `clean verify` and after the dist archive: a plugin the catalogue lists but the
# package does not carry is a failure, not a silently smaller catalogue.
python3 scripts/gen-plugin-catalogue.py --check

echo "== supply chain =="
# The aggregate BOM was written by the `clean verify` above; this only hashes and cross-checks.
# It runs last because the reproducibility proof needs a clean rebuild of two modules, and that
# rebuild would otherwise invalidate the artifacts the checks above just verified.
python3 scripts/supply-chain-check.py

echo "RELEASE CHECK PASSED"
