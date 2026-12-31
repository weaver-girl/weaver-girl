#!/usr/bin/env python3
"""Measure what a short-lived virtual thread costs an instrumented method — and prove the test
skips instead of failing on a JVM without virtual threads.

The engine's per-thread state (`TaintBridge`'s scope stack and counters, `ThreadContext`'s map) is
a ThreadLocal, and a virtual thread is cheap enough that this per-thread state dominates its cost.
Until there are numbers, "virtual threads are the largest structural debt" is an opinion. This gate
turns it into evidence, and refuses to pass unless all of the following are seen:

  1. a JDK 21+ VM ran `VirtualThreadProbe` over 100,000 tasks × 2 rounds: every task opened a taint
     scope, put and cleared a ThreadContext value, and called a hook-woven method. The summary must
     show one hook callback, one scope, one visible and one cleared context value and one distinct
     scope id per task, zero failures, a settled heap that does not grow between the two identical
     rounds, and a peak in-flight far above the platform thread count (proving carriers, not one
     thread per task).
  2. the same probe run with `--sabotage-weave` (engine intentionally not installed) FAILS on the
     callback assertion. A green normal run alone could be a counter nobody incremented reading
     zero; the contrast is what makes the callback number mean something.
  3. on a JVM without virtual threads (JDK 17 here) `VirtualThreadScopeTest` is SKIPPED, not
     failed, so the default suite still works and the skip is the property the fallback relies on.
  4. a source scan: the probe really opens a taint scope, touches ThreadContext and asks
     `Thread.isVirtual`, and the probe names no Java 21 API directly (test sources compile with
     `--release 8`).

Usage:
  scripts/verify-virtual-threads.sh            # full gate
  scripts/verify-virtual-threads.sh --fast     # skip the sabotaged run and the JDK 17 skip run
"""
import glob
import json
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE = 'weaver-girl-core'
CORE_REPORTS = os.path.join(REPO, CORE, 'target', 'surefire-reports')
TEST_SOURCES = os.path.join(REPO, CORE, 'src/test/java/com/github/cc11001100/weavergirl/core/'
                                   'vthread')
PROBE_CLASS = 'com.github.cc11001100.weavergirl.core.vthread.VirtualThreadProbe'

BUDGET_SECS = 300

# The two rounds must not differ by more than this. The first round pays for whatever the engine
# builds once; the second round of the same population must not add to the live set. 2 MB is a
# loose ceiling over GC noise, not a tight bound — a real leak in the per-thread state would put
# 100,000 maps on the heap and show up in the hundreds of megabytes.
MAX_ROUND_GROWTH_BYTES = 2 * 1024 * 1024

# A carrier pool, not a thread per task: virtual threads already exist, their count does not.
MAX_PLATFORM_PEAK = 200


def run(command, env, cwd=REPO):
    started = time.time()
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.time() - started


def java_major(java):
    code, output, _ = run([java, '-version'], dict(os.environ))
    if code != 0:
        return 0
    match = re.search(r'version "(\d+)(?:\.([\d]+))?', output)
    if not match:
        return 0
    major = int(match.group(1))
    if major == 1:
        return int(match.group(2) or 0)
    return major


def find_jdk21():
    """A JDK 21+ java, or None.

    WEAVER_GIRL_JDK21 wins when set; otherwise the usual distribution paths are tried. The gate
    does not guess from `java` on PATH: Maven runs on whichever JDK the wrapper resolved, and that
    is JDK 17 here on purpose (`--release 8` lives there).
    """
    explicit = os.environ.get('WEAVER_GIRL_JDK21')
    candidates = [explicit] if explicit else []
    candidates += sorted(glob.glob('/usr/lib/jvm/*/bin/java'))
    candidates += sorted(glob.glob(os.path.expanduser('~/.sdkman/candidates/java/*/bin/java')))
    for candidate in candidates:
        if candidate and os.access(candidate, os.X_OK) and java_major(candidate) >= 21:
            return candidate
    return None


def find_jdk17():
    """A JDK without virtual threads (17), or None. Used to prove the skip path."""
    explicit = os.environ.get('WEAVER_GIRL_JDK17')
    candidates = [explicit] if explicit else []
    for path in sorted(glob.glob('/usr/lib/jvm/*/bin/java')):
        version = java_major(path)
        if 17 <= version < 21:
            candidates.append(path)
    for candidate in candidates:
        if candidate and os.access(candidate, os.X_OK) and 17 <= java_major(candidate) < 21:
            return candidate
    return None


def reactor_classes():
    modules = ('weaver-girl-annotation', 'weaver-girl-annotation-runtime', 'weaver-girl-api',
               'weaver-girl-weave', 'weaver-girl-weave-native', CORE)
    base = [os.path.join(REPO, module, 'target', 'classes') for module in modules]
    base.append(os.path.join(REPO, CORE, 'target', 'test-classes'))
    return base


def classpath(env):
    command = ['./mvnw', '-B', '-q', '-o', '-pl', CORE, 'dependency:build-classpath',
               '-Dmdep.includeScope=test,runtime',
               '-Dmdep.outputFile=target/vt-classpath.txt']
    code, output, _ = run(command, env)
    if code != 0:
        raise SystemExit('FAIL: resolving the probe classpath exited %d\n%s' % (code, output))
    with open(os.path.join(REPO, CORE, 'target', 'vt-classpath.txt'), encoding='utf-8') as handle:
        extra = handle.read().strip()
    # Reactor classes first: ~/.m2 may hold another session's install, and the probe would then
    # exercise a build nobody asked about (NoSuchMethodError for a method added here).
    base = os.pathsep.join(reactor_classes())
    return base + (os.pathsep + extra if extra else '')


def parse_marks(output):
    marks = {}
    for line in output.splitlines():
        if line.startswith('MARK vt-'):
            key, _, value = line[len('MARK '):].partition('=')
            marks[key.strip()] = value.strip()
    return marks


def parse_summary(output):
    for line in output.splitlines():
        if line.startswith('VT-SUMMARY '):
            try:
                return json.loads(line[len('VT-SUMMARY '):])
            except ValueError:
                return None
    return None


def check_probe_numbers(summary, problems):
    if not summary:
        problems.append('the probe printed no VT-SUMMARY JSON, so no number can be checked')
        return
    n = summary.get('tasks', 0)
    for field in ('hookCallbacks', 'scopeOpenCount', 'scopeClosedClean', 'threadContextVisible',
                  'threadContextCleared', 'virtualCount'):
        if summary.get(field) != n:
            problems.append('%s is %s, expected one per task (%d)'
                            % (field, summary.get(field), n))
    if summary.get('scopeIdsDistinctPerRound') != summary.get('tasksPerRound'):
        problems.append('distinct scope ids per round is %s of %s tasks'
                        % (summary.get('scopeIdsDistinctPerRound'), summary.get('tasksPerRound')))
    if summary.get('failures') != 0:
        problems.append('%s task failures' % summary.get('failures'))
    growth = summary.get('heapRoundGrowthBytes')
    if growth is None or growth > MAX_ROUND_GROWTH_BYTES:
        problems.append('the second identical round grew the settled heap by %s bytes (ceiling '
                        '%d); that is a per-thread leak' % (growth, MAX_ROUND_GROWTH_BYTES))
    peak_in_flight = summary.get('peakInFlight', 0)
    if peak_in_flight < 2:
        problems.append('peak in flight was %s, so the tasks never actually overlapped' % peak_in_flight)
    if summary.get('platformPeakThreads', 0) > MAX_PLATFORM_PEAK:
        problems.append('peak platform threads was %s; that is a thread per task, not carriers'
                        % summary.get('platformPeakThreads'))
    if summary.get('nanosPerTask', 0) <= 0:
        problems.append('nanosPerTask is %s' % summary.get('nanosPerTask'))


def source_scan(problems):
    probe_path = os.path.join(TEST_SOURCES, 'VirtualThreadProbe.java')
    test_path = os.path.join(TEST_SOURCES, 'VirtualThreadScopeTest.java')
    for path in (probe_path, test_path):
        if not os.path.isfile(path):
            problems.append('%s is missing' % os.path.relpath(path, REPO))
            return
        with open(path, encoding='utf-8') as handle:
            text = handle.read()
        # Test sources compile with --release 8: a Java 21 API named directly would not compile,
        # so every virtual-thread access has to be reflection.
        for marker, what in (('Taint.openScope();', 'opens a taint scope'),
                             ('ThreadContext.put(', 'puts a ThreadContext value'),
                             ('Taint.currentScopeId()', 'reads the scope id')):
            if marker not in text:
                problems.append('%s no longer %s' % (os.path.basename(path), what))
        if 'startVirtualThread' not in text:
            problems.append('%s does not start a virtual thread' % os.path.basename(path))
        if text.count('getMethod("startVirtualThread"') == 0:
            problems.append('%s names startVirtualThread without going through reflection'
                            % os.path.basename(path))
    with open(probe_path, encoding='utf-8') as handle:
        text = handle.read()
    # Javadoc names the API on purpose ("virtual threads are reached through reflection
    # (Thread.startVirtualThread)"); only code lines are scanned, or the comment fails the gate.
    code = '\n'.join(line for line in text.splitlines()
                     if not line.strip().startswith(('*', '//', '/*')))
    if 'Thread.startVirtualThread' in code:
        problems.append('VirtualThreadProbe names Thread.startVirtualThread in code, which cannot '
                        'compile with --release 8')
    if '.isVirtual()' in code:
        problems.append('VirtualThreadProbe calls Thread.isVirtual() directly instead of through '
                        'the reflection accessor')


def read_reports(directory):
    seen = {}
    for path in glob.glob(os.path.join(directory, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        name = root.get('name', '').rsplit('.', 1)[-1]
        seen[name] = (int(root.get('tests', 0)), int(root.get('failures', 0)),
                      int(root.get('errors', 0)), int(root.get('skipped', 0)))
    return seen


def maven_test(env, jdk_home=None):
    command = ['./mvnw', '-B', '-q', '-o', '-pl', CORE, '-am', 'test',
               '-Dtest=VirtualThreadScopeTest', '-Dsurefire.failIfNoSpecifiedTests=false',
               '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']
    child = dict(env)
    if jdk_home:
        child['JAVA_HOME'] = jdk_home
    return run(command, child)


def main(fast):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    total_started = time.time()
    problems = []

    # ---- 1. build this tree ---------------------------------------------------------------
    code, output, elapsed = run(
        ['./mvnw', '-B', '-q', '-o', '-pl', CORE, '-am', 'test-compile', '-DskipTests',
         '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip'], env)
    if code != 0:
        print('FAIL: compiling api and core exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return 1
    cp = classpath(env)

    # ---- 2. the real measurement, on a JDK 21+ VM ------------------------------------------
    jdk21 = find_jdk21()
    if jdk21 is None:
        problems.append('no JDK 21+ was found (set WEAVER_GIRL_JDK21), so the gate cannot produce '
                        'a real virtual-thread measurement; the unit test skip alone is not the '
                        'claim this gate makes')
    else:
        print('  measuring with %s' % jdk21)
        code, output, elapsed = run(
            [jdk21, '-XX:+EnableDynamicAgentLoading', '-Djdk.attach.allowAttachSelf=true',
             '-cp', cp, PROBE_CLASS], env)
        marks = parse_marks(output)
        summary = parse_summary(output)
        for key in ('vt-tasks', 'vt-hook-callbacks', 'vt-scope-open-count',
                    'vt-scope-ids-distinct-per-round', 'vt-heap-delta-bytes',
                    'vt-heap-round-growth-bytes', 'vt-peak-in-flight',
                    'vt-platform-peak-threads', 'vt-nanos-per-task'):
            if key not in marks:
                problems.append('the probe printed no %s mark' % key)
        if code != 0 or 'PROBE VERDICT OK' not in output:
            problems.append('the probe exited %d without PROBE VERDICT OK after %.1fs:\n%s'
                            % (code, elapsed, '\n'.join(output.strip().splitlines()[-25:])))
        check_probe_numbers(summary, problems)
        if summary:
            print('  %d tasks in %d rounds, %.2f µs/task, peak %d in flight on %d platform '
                  'threads, settled heap +%d bytes between rounds'
                  % (summary['tasks'], summary['rounds'], summary['nanosPerTask'] / 1000.0,
                     summary['peakInFlight'], summary['platformPeakThreads'],
                     summary['heapRoundGrowthBytes']))

    if fast:
        source_scan(problems)
        return finish(problems, total_started, fast=True)

    # ---- 3. the callback number is load-bearing: without a weave the probe must fail ---------
    if jdk21 is not None:
        code, output, elapsed = run(
            [jdk21, '-XX:+EnableDynamicAgentLoading', '-Djdk.attach.allowAttachSelf=true',
             '-cp', cp, PROBE_CLASS, '--tasks', '5000', '--wave', '5000', '--sabotage-weave'],
            env)
        if code == 0:
            problems.append('the sabotaged run (no engine installed) passed, so the probe\'s '
                            'hook-callback assertion proves nothing about the weave')
        elif 'hook callbacks did not hold' not in output:
            problems.append('the sabotaged run failed for another reason than the callback count:\n'
                            '\n'.join(output.strip().splitlines()[-20:]))
        else:
            print('  sabotaged run failed on the callback count as expected (%.1fs)' % elapsed)

    # ---- 4. the skip path: no virtual threads, no failure ------------------------------------
    jdk17 = find_jdk17()
    if jdk17 is None:
        problems.append('no JDK 17 was found (set WEAVER_GIRL_JDK17); the skip path cannot be '
                        'proven, and skipping is the property the fallback relies on')
    else:
        if os.path.isdir(CORE_REPORTS):
            shutil.rmtree(CORE_REPORTS)
        home = os.path.dirname(os.path.dirname(jdk17))
        code, output, elapsed = maven_test(env, jdk_home=home)
        if code != 0:
            problems.append('VirtualThreadScopeTest failed under JDK 17 (%s) instead of skipping:\n%s'
                            % (jdk17, '\n'.join(output.strip().splitlines()[-25:])))
        reports = read_reports(CORE_REPORTS)
        row = reports.get('VirtualThreadScopeTest')
        if row is None:
            problems.append('no surefire report for VirtualThreadScopeTest under JDK 17, so the '
                            'skip was not observed')
        elif row[1] or row[2]:
            problems.append('VirtualThreadScopeTest: %d failures, %d errors under JDK 17'
                            % (row[1], row[2]))
        elif row[3] < 1:
            problems.append('VirtualThreadScopeTest ran instead of skipping under JDK 17, so the '
                            'VM does have virtual threads and this is not the skip path')
        else:
            print('  JDK 17 (%s) skipped the virtual-thread test, %d case(s)' % (jdk17, row[3]))

    source_scan(problems)
    return finish(problems, total_started, fast=False)


def finish(problems, total_started, fast):
    if problems:
        print('FAIL: virtual-thread gate')
        for problem in problems:
            print('  - ' + problem)
        return 1
    total = time.time() - total_started
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1
    if fast:
        print('VIRTUAL-THREAD GATE OK (fast): measurement and source scan, %.1fs' % total)
    else:
        print('VIRTUAL-THREAD GATE OK: measurement, sabotaged run, and the skip path, %.1fs' % total)
        print('  every task got exactly one scope, one context value, one hook callback')
        print('  a second identical round does not grow the settled heap')
        print('  without a weave the probe fails on the callback count')
        print('  on a JVM without virtual threads the test skips instead of failing')
    return 0


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
