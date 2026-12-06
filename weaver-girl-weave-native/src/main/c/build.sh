#!/usr/bin/env bash
#
# Builds the native hook bridge for the host platform and stages it where NativeBridge
# loads it from: <classes>/com/github/cc11001100/weavergirl/weave/nativehook/lib/.
#
# Usage: src/main/c/build.sh <stage-dir>
#
# Exit codes:
#   0  built and staged
#   3  this host cannot build it (no gcc / no JDK headers / no libffi); the caller skips
#   1  a real build failure (the source is broken, not the host)
#
set -euo pipefail

STAGE_DIR="${1:?usage: build.sh <stage-dir>}"
HERE=$(cd "$(dirname "$0")" && pwd)
RESOURCE_DIR="$STAGE_DIR/com/github/cc11001100/weavergirl/weave/nativehook/lib"

unavailable() {
  echo "native hook bridge: $* — skipping" >&2
  exit 3
}

command -v gcc >/dev/null 2>&1 || unavailable "gcc not found"
[ -f /usr/include/ffi.h ] || [ -f /usr/include/x86_64-linux-gnu/ffi.h ] \
  || [ -n "${LIBFFI_INCLUDE:-}" ] || unavailable "libffi headers not found"

# Locate the JDK whose jni.h/jvmti.h match the one Maven builds with. JAVA_HOME wins.
if [ -n "${JAVA_HOME:-}" ] && [ -f "$JAVA_HOME/include/jni.h" ]; then
  JDK_INC="$JAVA_HOME/include"
elif [ -n "${JAVA_HOME:-}" ] && [ -f "$JAVA_HOME/../include/jni.h" ]; then
  JDK_INC="$(cd "$JAVA_HOME/.." && pwd)/include"
else
  # Fall back to javac's own JDK.
  JAVAC=$(command -v javac || true)
  [ -n "$JAVAC" ] || unavailable "no JDK found"
  JDK_INC="$(dirname "$(dirname "$(readlink -f "$JAVAC")")")/include"
  [ -f "$JDK_INC/jni.h" ] || unavailable "jni.h not found"
fi

mkdir -p "$RESOURCE_DIR"

# Map this machine to the name NativeBridge asks for.
OS=$(uname -s | tr '[:upper:]' '[:lower:]')
ARCH=$(uname -m)
case "$OS-$ARCH" in
  linux-x86_64|linux-amd64)  LIB="libweaver_native_hook-linux-x86_64" ;;
  linux-aarch64|linux-arm64) LIB="libweaver_native_hook-linux-aarch64" ;;
  *) unavailable "platform $OS-$ARCH not supported" ;;
esac

gcc -shared -fPIC -O2 -Wall \
    -o "$RESOURCE_DIR/$LIB.so" "$HERE/weaver_native_hook.c" \
    -I"$JDK_INC" -I"$JDK_INC/linux" -lffi \
  || { echo "native hook bridge: gcc failed" >&2; exit 1; }

echo "native hook bridge: built $RESOURCE_DIR/$LIB.so"
exit 0
