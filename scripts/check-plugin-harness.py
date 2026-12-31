#!/usr/bin/env python3
"""Run the PluginTestHarness end-to-end suite against the *packaged* plugin jars, and refuse to
pass unless it really ran.

Why this is a script and not a one-line maven call:

  * The suite must run against the shaded jar. A plugin jar go
    through maven-shade-plugin (org.slf4j relocated), and that rewrite is invisible when the
    reactor resolves the plugin as target/classes — which is what `-pl <tests> -am` does. The
    shaded-MDC defect these tests were written to catch only reproduces from the packaged jar,
    so this gate runs the test module alone (no -am) and lets Maven resolve the plugins from their
    installed artifacts. Before running, it installs only the modules whose sources are newer than
    their installed jar, so a stale jar can never make a green test meaningless.

  * A green maven exit is not proof the tests ran. `-Dtest=<pattern>` combined with
    `failIfNoSpecifiedTests=false` skips every module where the pattern matches nothing and still
    exits 0. The surefire XML reports are read back and checked class by class instead.

  * The run has a wall-clock budget. vibe-anchor executes this command from the Stop hook with a
    120 s internal timeout (130 s for the hook), so a gate that needs longer can never record a
    pass and the task becomes unreachable however green the tests are. An earlier command
    (`-am test` over the whole plugin tree) measured 173-306 s here; this one measures ~32 s
    steady-state and ~65 s right after a plugin change.

The whole tree still gets built by CI (`mvn -Pquality-gate verify`) and by `mvn -o test` when a
change touches plugin main code broadly; this gate is the fast per-turn one.

Usage:
  scripts/check-plugin-harness.py            # harness end-to-end suite, packaged jars
  scripts/check-plugin-harness.py --full     # also the test module's non-harness tests
  scripts/check-plugin-harness.py --install  # force a reinstall of the plugin modules first
"""
import glob
import os
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TESTS_MODULE = 'weaver-girl-plugins/weaver-girl-plugins-tests'
REPORTS = os.path.join(REPO, TESTS_MODULE, 'target', 'surefire-reports')
BUDGET_SECS = 110

# Every harness test class this gate must see, with the number of cases each provides. A class
# missing from the reports means its tests did not run (not that they passed).
EXPECTED = {
    'CaffeinePluginEndToEndTest': 3,
    'DruidPluginEndToEndTest': 2,
    'ExceptionMonitorPluginEndToEndTest': 2,
    'HikariPluginEndToEndTest': 2,
    'HttpClientPluginEndToEndTest': 2,
    'JdbcPluginEndToEndTest': 2,
    'MethodTimingPluginEndToEndTest': 2,
    'ServletPluginEndToEndTest': 2,
    'SpringMvcPluginEndToEndTest': 2,
    'TraceCorrelationPluginEndToEndTest': 1,
    'ReactorPluginEndToEndTest': 2,
    'RxJavaPluginEndToEndTest': 2,
    'OkHttpPluginEndToEndTest': 2,
    'LettucePluginEndToEndTest': 2,
    'JedisPluginEndToEndTest': 3,
    'VertxPluginEndToEndTest': 2,
    'GrpcPluginEndToEndTest': 3,
    'KafkaPluginEndToEndTest': 3,
}

# The modules whose packaged jar the harness assertions actually depend on. A source edit here
# makes the installed jar stale, and a stale jar would make a green run meaningless.
WATCHED_MODULES = {
    'weaver-girl-api': 'weaver-girl-api',
    'hikari': 'weaver-girl-plugins/weaver-girl-plugins-jdbc/weaver-girl-plugin-hikari',
    'jdbc': 'weaver-girl-plugins/weaver-girl-plugins-jdbc/weaver-girl-plugin-jdbc',
    'druid': 'weaver-girl-plugins/weaver-girl-plugins-jdbc/weaver-girl-plugin-druid',
    'servlet': 'weaver-girl-plugins/weaver-girl-plugins-web/weaver-girl-plugin-servlet',
    'springmvc': 'weaver-girl-plugins/weaver-girl-plugins-spring/weaver-girl-plugin-springmvc',
    'httpclient': 'weaver-girl-plugins/weaver-girl-plugins-http/weaver-girl-plugin-httpclient',
    'caffeine': 'weaver-girl-plugins/weaver-girl-plugins-scheduling/weaver-girl-plugin-caffeine',
    'timing': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-timing',
    'trace': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-trace',
    'exception': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-exception',
    'reactor': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-reactor',
    'rxjava': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-rxjava',
    'vertx': 'weaver-girl-plugins/weaver-girl-plugins-observability/weaver-girl-plugin-vertx',
    'grpc': 'weaver-girl-plugins/weaver-girl-plugins-messaging/weaver-girl-plugin-grpc',
    'kafka': 'weaver-girl-plugins/weaver-girl-plugins-messaging/weaver-girl-plugin-kafka',
    'lettuce': 'weaver-girl-plugins/weaver-girl-plugins-redis/weaver-girl-plugin-lettuce',
    'jedis': 'weaver-girl-plugins/weaver-girl-plugins-redis/weaver-girl-plugin-jedis',
    'okhttp': 'weaver-girl-plugins/weaver-girl-plugins-http/weaver-girl-plugin-okhttp',
}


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


def newest_source_secs(module_dir):
    """The newest mtime under src/main plus the module pom, i.e. when the jar would go stale."""
    newest = os.path.getmtime(os.path.join(REPO, module_dir, 'pom.xml'))
    for root, dirs, files in os.walk(os.path.join(REPO, module_dir, 'src', 'main')):
        for name in files:
            newest = max(newest, os.path.getmtime(os.path.join(root, name)))
    return newest


def stale_modules(version):
    stale = []
    for label, module_dir in sorted(WATCHED_MODULES.items()):
        if not os.path.isdir(os.path.join(REPO, module_dir)):
            raise SystemExit('FAIL: watched module %r not found at %s' % (label, module_dir))
        jar = installed_jar(module_dir, version)
        if not os.path.isfile(jar) or os.path.getmtime(jar) < newest_source_secs(module_dir):
            stale.append((label, module_dir))
    return stale


def run(command, env):
    started = time.time()
    result = subprocess.run(command, cwd=REPO, env=env,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.time() - started


def test_command(full):
    command = ['./mvnw', '-B', '-q', '-o', '-pl', TESTS_MODULE, 'test']
    if not full:
        command += ['-Dtest=*EndToEndTest', '-Dsurefire.failIfNoSpecifiedTests=false']
    return command + ['-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip']


def read_reports():
    """Class simple name -> (tests, failures, errors, skipped), from the surefire XML reports."""
    seen = {}
    for path in glob.glob(os.path.join(REPORTS, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        name = root.get('name', '').rsplit('.', 1)[-1]
        seen[name] = (
            int(root.get('tests', 0)), int(root.get('failures', 0)),
            int(root.get('errors', 0)), int(root.get('skipped', 0)),
        )
    return seen


def snapshot_plugin_jar(version):
    """Where the plugin class actually came from, so the log can prove it was the packaged jar."""
    probe = installed_jar(WATCHED_MODULES['trace'], version)
    return probe if os.path.isfile(probe) else None


def main(full, force_install):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    version = project_version()
    # The Stop hook times the whole command, not just the test phase, so the budget is measured
    # from the first maven invocation.
    total_started = time.time()

    stale = stale_modules(version)
    forced = force_install or stale
    if forced:
        modules = [module_dir for _, module_dir in forced] if not force_install else \
            sorted(WATCHED_MODULES.values())
        labels = [label for label, _ in forced] if not force_install else sorted(WATCHED_MODULES)
        print('installing stale plugin modules: %s' % ', '.join(labels))
        code, output, elapsed = run(
            ['./mvnw', '-B', '-q', '-o', '-pl', ','.join(modules), 'install', '-DskipTests',
             '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip'], env)
        if code != 0:
            print('FAIL: installing the stale modules exited %d after %.1fs' % (code, elapsed))
            print('\n'.join(output.strip().splitlines()[-25:]))
            return 1

    # Surefire never removes a report it did not write on a later run, so an earlier wider run
    # could satisfy the class list below. Clear it and judge only what this run wrote.
    if os.path.isdir(REPORTS):
        import shutil
        shutil.rmtree(REPORTS)

    code, output, elapsed = run(test_command(full), env)
    if code != 0:
        print('FAIL: maven exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-25:]))
        return 1

    jar = snapshot_plugin_jar(version)
    reports = read_reports()
    problems = []
    if not full:
        for name, cases in sorted(EXPECTED.items()):
            if name not in reports:
                problems.append('missing report for %s (its tests did not run)' % name)
                continue
            tests, failures, errors, skipped = reports[name]
            if tests < cases:
                problems.append('%s ran %d of %d cases' % (name, tests, cases))
    total = sum(t for t, _, _, _ in reports.values())
    failures = sum(f for _, f, _, _ in reports.values())
    errors = sum(e for _, _, e, _ in reports.values())
    skipped = sum(s for _, _, _, s in reports.values())
    if failures or errors:
        problems.append('%d failures, %d errors' % (failures, errors))
    if skipped and not full:
        problems.append('%d harness cases were skipped' % skipped)
    if elapsed > BUDGET_SECS:
        problems.append('took %.1fs, over the %ds budget: the Stop hook gives this command 120s, '
                        'so a run this long can never record a pass'
                        % (time.time() - total_started, BUDGET_SECS))

    if problems:
        print('FAIL: harness gate')
        for problem in problems:
            print('  - ' + problem)
        print('\n'.join(output.strip().splitlines()[-20:]))
        return 1

    print('HARNESS GATE OK: %d cases in %d classes, 0 failures, %.1fs total, plugin jar %s'
          % (total, len(reports), time.time() - total_started,
             os.path.basename(jar) if jar else 'unresolved'))
    return 0


if __name__ == '__main__':
    args = sys.argv[1:]
    sys.exit(main('--full' in args, '--install' in args))
