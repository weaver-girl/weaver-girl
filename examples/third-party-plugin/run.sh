#!/usr/bin/env bash
#
# Builds this plugin, unpacks the agent distribution, drops the plugin jar into its plugins/
# directory, and runs the demo under -javaagent.
#
#   ./run.sh                                   # build, unpack, attach, run the demo, exit
#   AGENT_ZIP=/path/to/weaver-girl-agent-1.1.0-dist.zip ./run.sh
#
# The agent distribution is a zip, not a bare jar: the agent discovers its plugins from the
# plugins/ directory next to the jar. The plugin jar is copied into that directory — it is not put
# on the demo's class path, because a deployment never does that.
#
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
cd "$HERE"

# --- 1. the plugin itself -------------------------------------------------------------------
echo "==> Building the plugin (api=provided, no weaver-girl parent)"
"$ROOT/mvnw" -B -q -f "$HERE/pom.xml" package -DskipTests
PLUGIN_JAR=$(ls "$HERE"/target/weaver-girl-example-third-party-plugin-*.jar | grep -v -- '-sources\|-javadoc\|-pluginjar' | head -1)

# --- 2. the agent distribution --------------------------------------------------------------
AGENT_ZIP="${AGENT_ZIP:-}"
if [ -z "$AGENT_ZIP" ]; then
  CANDIDATE=$(ls "$ROOT"/weaver-girl-agent/target/weaver-girl-agent-*-dist.zip 2>/dev/null | head -1 || true)
  if [ -z "$CANDIDATE" ]; then
    echo "ERROR: no agent distribution found at $ROOT/weaver-girl-agent/target/*-dist.zip" >&2
    echo "       Build it first, or point AGENT_ZIP at a released one:" >&2
    echo "         (cd \"$ROOT\" && ./mvnw -pl weaver-girl-agent -am package -DskipTests \\" >&2
    echo "            -Djacoco.skip=true -Dcheckstyle.skip=true -Dspotbugs.skip=true)" >&2
    exit 1
  fi
  AGENT_ZIP="$CANDIDATE"
fi
if [ ! -f "$AGENT_ZIP" ]; then
  echo "ERROR: AGENT_ZIP=$AGENT_ZIP does not exist" >&2
  exit 1
fi

UNPACK="$HERE/target/agent"
echo "==> Unpacking $AGENT_ZIP"
rm -rf "$UNPACK"
mkdir -p "$UNPACK"
unzip -q "$AGENT_ZIP" -d "$UNPACK"

AGENT_JAR=$(find "$UNPACK" -maxdepth 3 -name 'weaver-girl-agent-*.jar' \
  ! -name '*sources*' ! -name '*javadoc*' ! -name '*attach-cli*' | head -1)
PLUGIN_DIR=$(find "$UNPACK" -maxdepth 3 -type d -name plugins | head -1)
if [ -z "$AGENT_JAR" ] || [ ! -d "$PLUGIN_DIR" ]; then
  echo "ERROR: the distribution does not contain the agent jar and plugins/ beside it" >&2
  exit 1
fi

echo "==> Dropping $PLUGIN_JAR into $PLUGIN_DIR"
cp "$PLUGIN_JAR" "$PLUGIN_DIR/"

# --- 3. the demo, under the agent -----------------------------------------------------------
# The demo runs on a directory holding only Clock and ClockDemo. Using target/classes wholesale
# would also put the plugin's own class and its META-INF/services entry on the application class
# path, where the agent's bootstrap finds them through SPI — loading the plugin a second time and
# proving nothing about the jar in plugins/.
APP_CLASSES="$HERE/target/app-classes"
rm -rf "$APP_CLASSES"
mkdir -p "$APP_CLASSES/com/example/clock"
cp "$HERE/target/classes/com/example/clock/Clock.class" \
   "$HERE/target/classes/com/example/clock/ClockDemo.class" \
   "$APP_CLASSES/com/example/clock/"

echo
echo "The demo calls Clock.now() three times. Each call prints one line labelled [clock-plugin]"
echo "before the ClockDemo line that carries the same value — that interleaving is the hook."
echo

exec java \
  -javaagent:"$AGENT_JAR"="plugins=$PLUGIN_DIR,enabledPlugins=clock-plugin" \
  -cp "$APP_CLASSES" \
  com.example.clock.ClockDemo
