#!/usr/bin/env python3
"""Prove the `alertRules` block of a weaver.yml is consumed — and that the tests notice when it is not.

Before T6 the YAML loader bound `alertRules` into WeaverConfig and nothing read the field: the
defect was invisible because a rule that is never registered also never fires, which looks exactly
like a quiet process. So this gate refuses to pass unless all of the following are seen:

  1. the wiring and evaluator tests produced surefire reports with the expected case counts and zero
     failures/errors/skips (read class by class: `-Dtest` with a no-match pattern exits 0);
  2. the same classes, run with `-Dweavergirl.alert.sabotage=true`, FAIL on the registration
     assertions. The sabotage switch makes AlertRuleRegistrar.register return an empty list, so the
     only difference is whether the rules reached the engine — proving the green run's rules came
     through the registrar and not from some other registration path;
  3. a source scan: bootstrap really calls the wiring, the registrar really publishes into the
     process-wide API AlertEngine (not a core instance copy), and the YAML reference documents
     both `alertRules` and the channel keys as consumed;
  4. the tests ran against THIS tree (the core module is compiled from its own sources for the run).

Usage:
  scripts/verify-alert-rules.sh           # full gate
  scripts/verify-alert-rules.sh --fast    # skip the sabotage run
"""
import glob
import os
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE_MODULE = 'weaver-girl-core'
REPORTS = os.path.join(REPO, CORE_MODULE, 'target', 'surefire-reports')

YAML_TEST = 'AlertYamlWiringTest'
EVALUATOR_TEST = 'AlertRuleEvaluatorTest'
WIRING_TEST = 'AlertWiringTest'
CONFIG_TEST = 'AlertConfigIntegrationTest'
API_TEST = 'AgentApiServerTest'

TEST_CLASSES = [YAML_TEST, EVALUATOR_TEST, WIRING_TEST, CONFIG_TEST, API_TEST]

# Case counts per class. A class absent from the reports means its tests did not run, not that they
# passed; a lower count means a case was deleted.
EXPECTED = {
    YAML_TEST: 10,
    EVALUATOR_TEST: 10,
    WIRING_TEST: 8,
    CONFIG_TEST: 5,
    API_TEST: 21,
}

# The sabotaged run must fail on these specific surfaces; any other failure ( a missing dependency,
# an environment problem) would not be the contrast this gate claims. The marker is the message of
# the assertion that fails first under sabotage: with registration returning nothing, the count
# assertions trip before those further down.
GREEN_MARKERS = {
    YAML_TEST: 'the disabled rule is skipped',
    WIRING_TEST: 'the YAML rule reached the process-wide engine',
}

BUDGET_SECS = 240

MVN_FLAGS = ['-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']


def run(command, env, cwd=REPO):
    started = time.time()
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.time() - started


def read_reports():
    seen = {}
    for path in glob.glob(os.path.join(REPORTS, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        name = root.get('name', '').rsplit('.', 1)[-1]
        seen[name] = (int(root.get('tests', 0)), int(root.get('failures', 0)),
                      int(root.get('errors', 0)), int(root.get('skipped', 0)))
    return seen


def maven_tests(env, sabotage):
    command = ['./mvnw', '-B', '-q', '-o', '-pl', CORE_MODULE,
               '-Dtest=%s' % ','.join(TEST_CLASSES),
               '-Dsurefire.failIfNoSpecifiedTests=false']
    if sabotage:
        command.append('-Dweavergirl.alert.sabotage=true')
    command += ['test'] + MVN_FLAGS
    return run(command, env)


def check_green_run(env, problems):
    if os.path.isdir(REPORTS):
        shutil.rmtree(REPORTS)
    code, output, elapsed = maven_tests(env, sabotage=False)
    if code != 0:
        problems.append('the alert tests failed in the normal run after %.1fs:\n%s'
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
            problems.append('%s skipped %d case(s); a skipped alert test proves nothing'
                            % (name, row[3]))
        print('  %s: %s' % (name, row))


def report_text(simple_name):
    """The raw XML of this class's surefire report, or None when no report matched."""
    for path in glob.glob(os.path.join(REPORTS, 'TEST-*.xml')):
        root = ET.parse(path).getroot()
        if root.get('name', '').rsplit('.', 1)[-1] == simple_name:
            with open(path, encoding='utf-8') as handle:
                return handle.read()
    return None


def check_sabotage_run(env, problems):
    """The contrast: the same tests, registration sabotaged, must fail on the registration."""
    if os.path.isdir(REPORTS):
        shutil.rmtree(REPORTS)
    code, output, elapsed = maven_tests(env, sabotage=True)
    if code == 0:
        problems.append('the sabotaged run (no rule registered) passed, so the registration '
                        'assertions prove nothing')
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
                            'registration assertion' % name)
    print('  sabotaged run failed as expected (%.1fs)' % elapsed)


def source_scan(problems):
    weaver_girl = os.path.join(REPO, CORE_MODULE, 'src', 'main', 'java', 'com', 'github',
                               'cc11001100', 'weavergirl', 'core', 'WeaverGirl.java')
    registrar = os.path.join(REPO, CORE_MODULE, 'src', 'main', 'java', 'com', 'github',
                             'cc11001100', 'weavergirl', 'core', 'alert', 'AlertRuleRegistrar.java')
    evaluator = os.path.join(REPO, CORE_MODULE, 'src', 'main', 'java', 'com', 'github',
                             'cc11001100', 'weavergirl', 'core', 'alert',
                             'AlertRuleEvaluator.java')
    docs = os.path.join(REPO, 'docs', 'yaml-config-reference.md')

    for path, markers in (
        (weaver_girl, [('wireAlerts(', 'wires the alert rules at bootstrap'),
                       ('AlertRuleEvaluator', 'starts the evaluator'),
                       ('AlertRuleRegistrar', 'withdraws the configured rules at shutdown'),
                       ('AlertChannelRegistrar', 'withdraws the configured channels at shutdown')]),
        (registrar, [('AlertEngine.addRule(', 'publishes rules into the process-wide alert engine'),
                     ('AlertEngine.removeRule(', 'removes rules by instance')]),
        (evaluator, [('AlertEngine.evaluate(', 'evaluates a measured metric'),
                     ('stopAllForTest()', 'can be stopped wholesale by a test'),
                     ('scheduleAtFixedRate(', 'runs on a timer')]),
        (docs, [('alertRules:', 'documents the alertRules block'),
                ('alertWebhook:', 'documents the webhook channel key'),
                ('alertLog:', 'documents the logging channel key'),
                ('error_rate', 'documents the error_rate metric'),
                ('circuit_state', 'documents the circuit_state metric')])):
        if not os.path.isfile(path):
            problems.append('%s is missing' % os.path.relpath(path, REPO))
            continue
        with open(path, encoding='utf-8') as handle:
            text = handle.read()
        for marker, what in markers:
            if marker not in text:
                problems.append('%s no longer %s' % (os.path.basename(path), what))

    # The registrar must publish into the API engine, never instantiate the core copy: a rule on a
    # DefaultAlertEngine instance is a second copy /alerts never reads (AgentApiServer is
    # parent-first and documents exactly this).
    with open(registrar, encoding='utf-8') as handle:
        registrar_text = handle.read()
    if 'new DefaultAlertEngine' in registrar_text:
        problems.append('AlertRuleRegistrar instantiates DefaultAlertEngine; /alerts reads the '
                        'API-level AlertEngine, so the rule would never reach the endpoint')


def finish(problems, total_started, fast):
    if problems:
        print('FAIL: alert-rules gate')
        for problem in problems:
            print('  - ' + problem)
        return 1
    total = time.time() - total_started
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1
    if fast:
        print('ALERT-RULES GATE OK (fast): wiring tests and source scan, %.1fs' % total)
    else:
        print('ALERT-RULES GATE OK: wiring tests, sabotaged contrast, source scan, %.1fs' % total)
        print('  YAML alertRules reach the process-wide engine that /alerts renders')
        print('  the evaluator fires error_rate / duration_ms / circuit_state into a channel')
        print('  a launch without alertRules starts no thread and opens no channel')
        print('  with registration sabotaged the same assertions fail')
    return 0


def main(fast):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    total_started = time.time()
    problems = []

    check_green_run(env, problems)
    if not fast:
        check_sabotage_run(env, problems)
    source_scan(problems)
    return finish(problems, total_started, fast)


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
