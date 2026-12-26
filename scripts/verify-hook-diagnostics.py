#!/usr/bin/env python3
"""Prove the two silent-failure fixes fire, on the real engine and not only in unit tests.

Two surfaces had no signal at all before 2026-12-26:

  * a definition that is registered and never runs — the plugin says it is loaded, the registry
    lists the definition, nothing ever fires. The watchdog (`ZeroHitWatch`) now reports it after a
    grace window on three channels: a WARN line, GET /diagnostics, and Prometheus series.
  * an `if()` condition the runtime evaluator cannot parse — it used to answer true at dispatch,
    so a typo silently widened the hook to every call of the selected methods. It now answers
    false and the registration path names it.

This gate refuses to pass unless both fixes are seen working through the real components:

  1. the unit tests of both fixes ran (surefire reports read back class by class — a `-Dtest=`
     pattern that matches nothing still exits 0);
  2. an end-to-end run of the *built* classes: a real ClassFileTransformer weave, a hook that
     fires (and is therefore not reported) and one whose class never loads (and is reported),
     a WARN line captured from the logger, a diagnostics report rendered from the API registry and
     a Prometheus scrape rendered by the exporter;
  3. the off switch: with `-Dweavergirl.hook.zeroHitSeconds=0` no thread is started and nothing is
     reported.

Step 2 runs a small probe main class (`ZeroHitDiagnosticsProbe`) with the same classpath the tests
use, so the check does not depend on the test runner's lifecycle either.

Usage:
  scripts/verify-hook-diagnostics.sh            # full gate
  scripts/verify-hook-diagnostics.sh --fast     # skip the end-to-end probe (unit tests only)
"""
import os
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import glob

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE = 'weaver-girl-core'
CORE_REPORTS = os.path.join(REPO, CORE, 'target', 'surefire-reports')
API_REPORTS = os.path.join(REPO, 'weaver-girl-api', 'target', 'surefire-reports')
PROM_REPORTS = os.path.join(REPO, 'weaver-girl-runtime-plugins',
                            'weaver-girl-runtime-prometheus', 'target', 'surefire-reports')

# Class -> (minimum case count, minimum methods). Surefire turns a method that takes a parameter
# (a JUnit @ParameterizedTest, or one of a handful of odd shapes) into one test case per invocation,
# so a count alone can be met by one method running many times; the method floor proves the
# distinct behaviours the gate claims are covered each still have a test of their own.
EXPECTED = {
    API_REPORTS: {
        'PointcutExpressionTest': (26, 20),
        'PointcutParserTest': (20, 18),
    },
    CORE_REPORTS: {
        'ZeroHitWatchTest': (14, 14),
        'DefaultInterceptorRegistryTest': (50, 45),
        'AgentDiagnosticsTest': (10, 10),
    },
    PROM_REPORTS: {
        'PrometheusExporterTest': (40, 35),
    },
}

BUDGET_SECS = 115


def run(command, env, cwd=REPO, budget=None):
    started = time.time()
    result = subprocess.run(command, cwd=cwd, env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.time() - started


def read_reports(directory):
    seen = {}
    for path in glob.glob(os.path.join(directory, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        name = root.get('name', '').rsplit('.', 1)[-1]
        seen[name] = (
            int(root.get('tests', 0)),
            int(root.get('failures', 0)),
            int(root.get('errors', 0)),
            int(root.get('skipped', 0)),
            len({case.get('classname', '') + '#' + case.get('name', '').split('(')[0].strip()
                 for case in root.iter('testcase')}),
        )
    return seen


def maven_test(module, pattern, env):
    # `-am` is not optional: a single-module reactor compiles against the jars in ~/.m2, so on an
    # uninstalled working tree the module under test would link against another session's build of
    # its dependencies (and fail to find a type added here) rather than against this tree's.
    command = ['./mvnw', '-B', '-q', '-o', '-pl', module, '-am', 'test',
               '-Dtest=' + pattern, '-Dsurefire.failIfNoSpecifiedTests=false',
               '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']
    return run(command, env)


def classpath(env):
    """The runtime classpath the probe needs, assembled from what Maven just built.

    Every module of this reactor that core depends on is prepended as target/classes, ahead of the
    jars `dependency:build-classpath` resolves from ~/.m2. Without that order the probe would run
    against whatever another session last installed: the compile step is `-am`, so this tree's
    bytecode is on disk, but the classpath file still names the repository jar. The failure that
    produces is a NoSuchMethodError for a method this tree added — the probe then tests a build
    nobody asked about.

    The exporter is a runtime-plugin module core does not depend on, so it is appended by its own
    target/classes (plus the API and slf4j jars it needs from core's test classpath) rather than
    through a core dependency that would drag a runtime plugin into the engine.
    """
    command = ['./mvnw', '-B', '-q', '-o', '-pl', CORE, '-am', 'compile', '-DskipTests',
               '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']
    code, output, _ = run(command, env)
    if code != 0:
        raise SystemExit('FAIL: compiling the reactor exited %d\n%s' % (code, output))
    command = ['./mvnw', '-B', '-q', '-o', '-pl', CORE,
               'dependency:build-classpath',
               '-Dmdep.includeScope=test,runtime',
               '-Dmdep.outputFile=target/probe-classpath.txt']
    code, output, _ = run(command, env)
    if code != 0:
        raise SystemExit('FAIL: resolving the probe classpath exited %d\n%s' % (code, output))
    path_file = os.path.join(REPO, CORE, 'target', 'probe-classpath.txt')
    with open(path_file, encoding='utf-8') as handle:
        extra = handle.read().strip()
    exporter = os.path.join(REPO, 'weaver-girl-runtime-plugins',
                            'weaver-girl-runtime-prometheus', 'target', 'classes')
    if not os.path.isdir(exporter):
        raise SystemExit('FAIL: the Prometheus exporter was not compiled; the scrape channel '
                         'cannot be checked without it (%s)' % exporter)
    reactor_modules = ('weaver-girl-annotation', 'weaver-girl-annotation-runtime',
                       'weaver-girl-api', 'weaver-girl-weave', 'weaver-girl-weave-native')
    reactor = [os.path.join(REPO, module, 'target', 'classes') for module in reactor_modules]
    reactor.append(os.path.join(REPO, CORE, 'target', 'test-classes'))
    reactor.append(os.path.join(REPO, CORE, 'target', 'classes'))
    reactor.append(exporter)
    base = os.pathsep.join(reactor)
    return base + (os.pathsep + extra if extra else '')


def main(fast):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    total_started = time.time()
    problems = []

    # ---- 1. the unit tests of both fixes ----
    for directory in (API_REPORTS, CORE_REPORTS, PROM_REPORTS):
        if os.path.isdir(directory):
            shutil.rmtree(directory)

    code, output, elapsed = maven_test(
        'weaver-girl-api',
        'PointcutExpressionTest,PointcutParserTest', env)
    if code != 0:
        print('FAIL: weaver-girl-api tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-25:]))
        return 1

    code, output, elapsed = maven_test(
        CORE,
        'ZeroHitWatchTest,DefaultInterceptorRegistryTest,AgentDiagnosticsTest', env)
    if code != 0:
        print('FAIL: weaver-girl-core tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-25:]))
        return 1

    code, output, elapsed = maven_test(
        'weaver-girl-runtime-plugins/weaver-girl-runtime-prometheus',
        'PrometheusExporterTest', env)
    if code != 0:
        print('FAIL: prometheus exporter tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-25:]))
        return 1

    for directory, expected in sorted(EXPECTED.items()):
        reports = read_reports(directory)
        for name, (cases, case_methods) in sorted(expected.items()):
            if name not in reports:
                problems.append('missing report for %s in %s' % (name, os.path.basename(directory)))
                continue
            tests, failures, errors, skipped, methods = reports[name]
            if failures or errors:
                problems.append('%s: %d failures, %d errors' % (name, failures, errors))
            if tests < cases:
                problems.append('%s ran %d of at least %d cases' % (name, tests, cases))
            if methods < case_methods:
                problems.append('%s has %d distinct test methods of at least %d'
                                % (name, methods, case_methods))

    if fast:
        if problems:
            print('FAIL: hook diagnostics gate')
            for problem in problems:
                print('  - ' + problem)
            return 1
        print('HOOK DIAGNOSTICS GATE OK (fast): unit tests only, %.1fs'
              % (time.time() - total_started))
        return 0

    # ---- 2. the end-to-end probe on the built classes ----
    cp = classpath(env)
    probe = 'com.github.cc11001100.weavergirl.core.status.ZeroHitDiagnosticsProbe'
    java_home = os.environ.get('JAVA_HOME')
    java_bin = os.path.join(java_home, 'bin', 'java') if java_home else 'java'
    code, output, elapsed = run(
        [java_bin, '-XX:+EnableDynamicAgentLoading', '-cp', cp, probe],
        env, cwd=REPO)
    if code != 0:
        problems.append('the end-to-end probe exited %d:\n%s'
                        % (code, '\n'.join(output.strip().splitlines()[-30:])))

    required = [
        'MARK wove-hit-plugin',
        'MARK fired-hit-hook',
        'MARK hit-hook-unreported',
        'MARK never-hit-reported',
        'MARK warn-line-present',
        'MARK diagnostics-lists-definition',
        'MARK prometheus-counter-present',
        'MARK prometheus-gauge-present',
        'MARK disabled-no-thread',
        'MARK disabled-nothing-reported',
        'PROBE VERDICT OK',
    ]
    for marker in required:
        if marker not in output:
            problems.append('the probe did not print %r; it is the evidence for that assertion' % marker)

    if problems:
        print('FAIL: hook diagnostics gate')
        for problem in problems:
            print('  - ' + problem)
        print('\nprobe output:\n' + '\n'.join(output.strip().splitlines()[-40:]))
        return 1

    total = time.time() - total_started
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1

    print('HOOK DIAGNOSTICS GATE OK: unit tests + end-to-end probe, %.1fs' % total)
    print('  never-hit: WARN line, GET /diagnostics, Prometheus counter and gauge all observed')
    print('  if(): an unparseable condition answers false and never widens the hook')
    print('  off switch: weavergirl.hook.zeroHitSeconds=0 starts no thread and reports nothing')
    return 0


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
