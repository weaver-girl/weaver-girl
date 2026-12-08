#!/bin/bash
# Attributes JIT deoptimizations to pointcut edits, using the JVM's own compilation log.
#
# The claim this checks: adding a hook to an already-woven method, or replacing that hook's
# implementation, must not make the JVM discard the method's compiled code. The first pointcut on a
# method that was never woven is the one edit that must change bytecode, so it is expected to
# deoptimize once.
#
# Why an external script: -Xlog and PrintCompilation are written by the VM thread and the file lags
# the instant a probe reads it, so counting from inside the process under-reports. The probe prints
# "MARK editN-begin/end <millis>" lines; this script splits the log on them and counts the target's
# "made not entrant" between each pair.
#
# Usage: scripts/audit-pointcut-deopt.sh [warmupMs]
set -u

BASE="$(cd "$(dirname "$0")/.." && pwd)"
WARMUP="${1:-8000}"
LOG=/tmp/wg-pointcut-audit.log
COMP=/tmp/wg-pointcut-audit-pc.log

CP="$BASE/weaver-girl-core/target/test-classes:$BASE/weaver-girl-core/target/classes:$BASE/weaver-girl-api/target/classes"
if [ -f /tmp/wg-core-cp.txt ]; then
  CP="$CP:$(cat /tmp/wg-core-cp.txt)"
fi

rm -f "$LOG" "$COMP"
JAVA_TOOL_OPTIONS= java -XX:+EnableDynamicAgentLoading -XX:+UnlockDiagnosticVMOptions \
  -cp "$CP" \
  -Xlog:deoptimization=debug:file="$LOG" \
  -XX:+PrintCompilation \
  -Dwg.deoptLog="$LOG" -DwarmupMs="$WARMUP" \
  com.github.cc11001100.weavergirl.core.bench.PointcutEditAuditProbe \
  > "$COMP" 2> "$COMP.probe"

echo "=== probe output ==="
grep -E "MARK|edit1|edit2|edit3|VERDICT" "$COMP.probe"

echo
echo "=== target compilation events, attributed by edit window ==="
# Window boundaries come from the probe (JVM uptime), events from the compilation log. Column 2 of
# a PrintCompilation line is the same clock.
awk -v probe="$COMP.probe" '
  BEGIN {
    while ((getline line < probe) > 0) {
      if (line ~ /MARK edit1-begin/) { split(line, a, " "); w1a = a[3] }
      if (line ~ /MARK edit1-end/)   { split(line, a, " "); w1b = a[3] }
      if (line ~ /MARK edit2-begin/) { split(line, a, " "); w2a = a[3] }
      if (line ~ /MARK edit2-end/)   { split(line, a, " "); w2b = a[3] }
      if (line ~ /MARK edit3-begin/) { split(line, a, " "); w3a = a[3] }
      if (line ~ /MARK edit3-end/)   { split(line, a, " "); w3b = a[3] }
    }
    close(probe)
    printf "windows: edit1=[%s,%s] edit2=[%s,%s] edit3=[%s,%s]\n", w1a, w1b, w2a, w2b, w3a, w3b
  }
  /DynamicPointcutTarget::business/ {
    t = $1 + 0
    w = "outside-edits"
    if (t >= w1a && t <= w1b) w = "edit1"
    else if (t >= w2a && t <= w2b) w = "edit2"
    else if (t >= w3a && t <= w3b) w = "edit3"
    if ($0 ~ /made not entrant/) {
      print "  [" w "] DEOPT: " $0
      n[w]++
    } else {
      print "  [" w "] compiled: " $0
    }
  }
  END {
    print ""
    print "deopts per window: edit1=" (n["edit1"]+0) " edit2=" (n["edit2"]+0) \
          " edit3=" (n["edit3"]+0) " outside=" (n["outside-edits"]+0)
  }
' "$COMP"

echo
echo "=== hook hit counts (each edit is followed by 200k calls) ==="
grep -E "hook[AB] calls" "$COMP.probe"
