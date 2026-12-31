#!/usr/bin/env python3
"""Prove the reactive / coroutine context seam carries the caller's context across threads — and
that the tests can notice when it does not.

Two plugins now rewrite a library's callback argument so the caller's captured context is restored
where the library runs the pipeline:

  * reactor: `Flux.subscribe(Subscriber)` / `Mono.subscribe(Subscriber)` and every operator's
    `subscribe(CoreSubscriber)` get a wrapped downstream subscriber.
  * kotlin: `CoroutineDispatcher.dispatch(CoroutineContext, Runnable)` gets a wrapped Runnable.

A green test is not enough here. The interesting failure mode is the plugin registering hooks that
never fire, or firing hooks whose write-back is discarded — both leave every assertion reading
"nothing propagated", which looks exactly like a test that never ran. So this gate refuses to pass
unless all of the following are seen:

  1. both integration test classes produced surefire reports with the expected case counts and zero
     failures/errors (read class by class: `-Dtest` with a no-match pattern exits 0);
  2. the same classes, run with `-Dweavergirl.reactive.sabotage=true`, FAIL on the propagation
     assertions. The sabotage switch registers the plugins with `propagateContext=false`, so the
     only difference is the rewritten argument — proving the green run's values arrived through the
     hook and not through something else;
  3. a source scan: each integration test really captures before it clears, really asserts on a
     scheduler/dispatcher thread, and the plugins keep no compile dependency on the instrumented
     library (no `import reactor.` / `import kotlin.` in plugin main sources);
  4. the tests ran against THIS tree's plugin jars, not a stale `~/.m2` artifact (the module is
     installed before the run when its sources are newer than the installed jar);

Usage:
  scripts/verify-reactive-context.sh           # full gate
  scripts/verify-reactive-context.sh --fast    # skip the sabotage run
"""
import glob
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TESTS_MODULE = 'weaver-girl-plugins/weaver-girl-plugins-tests'
REPORTS = os.path.join(REPO, TESTS_MODULE, 'target', 'surefire-reports')
TEST_SOURCES = os.path.join(
    REPO, TESTS_MODULE, 'src/test/java/com/github/cc11001100/weavergirl/plugins')

REACTOR_PLUGIN = 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-reactor'
KOTLIN_PLUGIN = 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-kotlin'

REACTOR_TEST = 'ReactorContextPropagationIntegrationTest'
KOTLIN_TEST = 'KotlinContextPropagationIntegrationTest'

# Case counts per class. A class absent from the reports means its tests did not run, not that they
# passed; a lower count means a case was deleted.
EXPECTED = {REACTOR_TEST: 4, KOTLIN_TEST: 3}

# The sabotage run must fail on these specific surfaces; any other failure (a missing dependency,
# an attach problem) would not be the contrast this gate claims.
GREEN_MARKERS = {
    REACTOR_TEST: 'the terminal consumer must see the tenant captured at subscribe time',
    KOTLIN_TEST: 'the Runnable must see the trace captured when dispatch was called',
}

BUDGET_SECS = 240

MVN_FLAGS = ['-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']


def run(command, env, cwd=REPO):
    started = time.time()
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.time() - started


def project_version():
    for line in open(os.path.join(REPO, 'pom.xml'), encoding='utf-8'):
        text = line.strip()
        if text.startswith('<version>') and text.endswith('</version>'):
            return text[len('<version>'):-len('</version>')]
    raise SystemExit('FAIL: cannot read the project version from the root pom')


def installed_jar(module_dir, version):
    artifact = os.path.basename(module_dir)
    return os.path.join(os.path.expanduser('~'), '.m2', 'repository', 'io', 'github',
                        'cc11001100', artifact, version, '%s-%s.jar' % (artifact, version))


def newest_source(module_dir):
    newest = os.path.getmtime(os.path.join(REPO, module_dir, 'pom.xml'))
    for root, _, files in os.walk(os.path.join(REPO, module_dir, 'src', 'main')):
        for name in files:
            path = os.path.join(root, name)
            newest = max(newest, os.path.getmtime(path))
    return newest


def module_is_stale(module_dir, version):
    jar = installed_jar(module_dir, version)
    return not os.path.isfile(jar) or newest_source(module_dir) > os.path.getmtime(jar)


def install_modules(modules, env):
    code, output, elapsed = run(
        ['./mvnw', '-B', '-q', '-o', '-pl', ','.join(modules), 'install', '-DskipTests']
        + MVN_FLAGS, env)
    if code != 0:
        print('FAIL: installing %s exited %d after %.1fs' % (','.join(modules), code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return False
    return True


def read_reports():
    seen = {}
    for path in glob.glob(os.path.join(REPORTS, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        name = root.get('name', '').rsplit('.', 1)[-1]
        seen[name] = (int(root.get('tests', 0)), int(root.get('failures', 0)),
                      int(root.get('errors', 0)), int(root.get('skipped', 0)))
    return seen


def maven_tests(env, sabotage):
    command = ['./mvnw', '-B', '-q', '-o', '-pl', TESTS_MODULE,
               '-Dtest=%s,%s' % (REACTOR_TEST, KOTLIN_TEST),
               '-Dsurefire.failIfNoSpecifiedTests=false']
    if sabotage:
        command.append('-Dweavergirl.reactive.sabotage=true')
    command += ['test'] + MVN_FLAGS
    return run(command, env)


def check_green_run(env, problems):
    if os.path.isdir(REPORTS):
        shutil.rmtree(REPORTS)
    code, output, elapsed = maven_tests(env, sabotage=False)
    if code != 0:
        problems.append('the propagation tests failed in the normal run after %.1fs:\n%s'
                        % (elapsed, '\n'.join(output.strip().splitlines()[-30:])))
        return
    reports = read_reports()
    for name, expected in EXPECTED.items():
        row = reports.get(name)
        if row is None:
            problems.append('no surefire report for %s, so its tests did not run' % name)
            continue
        if row[0] != expected and row[1] == 0 and row[2] == 0:
            problems.append('%s ran %d cases, expected %d' % (name, row[0], expected))
        if row[1] or row[2]:
            problems.append('%s: %d failures, %d errors' % (name, row[1], row[2]))
        if row[3]:
            problems.append('%s skipped %d case(s); a skipped propagation test proves nothing'
                            % (name, row[3]))
    print('  %s: %s' % (REACTOR_TEST, reports.get(REACTOR_TEST)))
    print('  %s: %s' % (KOTLIN_TEST, reports.get(KOTLIN_TEST)))


def report_text(simple_name):
    """The raw XML of this class's surefire report, or the whole output when no report matched."""
    for path in glob.glob(os.path.join(REPORTS, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        if root.get('name', '').rsplit('.', 1)[-1] == simple_name:
            with open(path, encoding='utf-8') as handle:
                return handle.read()
    return None


def check_sabotage_run(env, problems):
    """The contrast: the same tests, the hook disabled, must fail on the propagation assertion."""
    if os.path.isdir(REPORTS):
        shutil.rmtree(REPORTS)
    code, output, elapsed = maven_tests(env, sabotage=True)
    if code == 0:
        problems.append('the sabotaged run (propagateContext=false) passed, so the propagation '
                        'assertions prove nothing about the hook')
        return
    for name, marker in GREEN_MARKERS.items():
        text = report_text(name)
        if text is None:
            problems.append('the sabotaged run produced no report for %s' % name)
            continue
        root = ET.fromstring(text)
        if not (int(root.get('failures', 0)) or int(root.get('errors', 0))):
            problems.append('%s did not fail in the sabotaged run' % name)
            continue
        if marker not in text:
            problems.append('%s failed in the sabotaged run for another reason than the '
                            'propagation assertion' % name)
    print('  sabotaged run failed as expected (%.1fs)' % elapsed)


def source_scan(problems):
    reactor_test = os.path.join(TEST_SOURCES, 'reactor', REACTOR_TEST + '.java')
    kotlin_test = os.path.join(TEST_SOURCES, 'kotlin', KOTLIN_TEST + '.java')
    for path, markers in (
        (reactor_test, [('ThreadContext.put(', 'puts a context value before subscribing'),
                        ('publishOn', 'delivers the value on a scheduler thread'),
                        ('ThreadContext.clear();', 'clears the subscribing thread so only the hook '
                                                   'can carry the value'),
                        ('subscribe(', 'subscribes to a publisher')]),
        (kotlin_test, [('ThreadContext.put(', 'puts a context value before dispatching'),
                       ('dispatch(', 'hands the runnable to a dispatcher'),
                       ('ThreadContext.clear();', 'clears the dispatching thread so only the hook '
                                                  'can carry the value')])):
        if not os.path.isfile(path):
            problems.append('%s is missing' % os.path.relpath(path, REPO))
            continue
        with open(path, encoding='utf-8') as handle:
            text = handle.read()
        for marker, what in markers:
            if marker not in text:
                problems.append('%s no longer %s' % (os.path.basename(path), what))
    for module in (REACTOR_PLUGIN, KOTLIN_PLUGIN):
        for root, _, files in os.walk(os.path.join(REPO, module, 'src', 'main', 'java')):
            for name in files:
                if not name.endswith('.java'):
                    continue
                path = os.path.join(root, name)
                with open(path, encoding='utf-8') as handle:
                    for line in handle:
                        stripped = line.strip()
                        if stripped.startswith(('import reactor.', 'import kotlin.',
                                                'import kotlinx.', 'import org.reactivestreams.')):
                            problems.append(
                                '%s imports the instrumented library (%s); the plugin jar must stay '
                                'dependency-free and resolve types by name'
                                % (os.path.relpath(path, REPO), stripped))


def finish(problems, total_started, fast):
    if problems:
        print('FAIL: reactive-context gate')
        for problem in problems:
            print('  - ' + problem)
        return 1
    total = time.time() - total_started
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1
    if fast:
        print('REACTIVE-CONTEXT GATE OK (fast): propagation tests and source scan, %.1fs' % total)
    else:
        print('REACTIVE-CONTEXT GATE OK: propagation tests, sabotaged contrast, source scan, %.1fs'
              % total)
        print('  a publishOn / coroutine dispatch delivers the value captured at subscribe time')
        print('  the worker thread keeps nothing afterwards and a disposed subscription leaks none')
        print('  with propagateContext=false the same assertions fail')
        print('  both plugins keep no compile dependency on the instrumented library')
    return 0


def main(fast):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    total_started = time.time()
    problems = []

    version = project_version()
    modules = [REACTOR_PLUGIN, KOTLIN_PLUGIN]
    stale = [module for module in modules if module_is_stale(module, version)]
    if stale:
        if not install_modules(modules, env):
            return 1
        print('  installed %s (sources newer than the installed jar)' % ','.join(stale))

    check_green_run(env, problems)
    if not fast:
        check_sabotage_run(env, problems)
    source_scan(problems)
    return finish(problems, total_started, fast)


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
