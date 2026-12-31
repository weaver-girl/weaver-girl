#!/usr/bin/env python3
"""Prove the pointcut preview answers "which classes would this expression weave?" without loading them.

A plugin author (or the operations endpoint, or an assistant) needs to know what an expression
selects before it is registered. The only honest way to answer that is to run the same decision
code the transform path runs — over the class file, not over a loaded class. This gate refuses to
pass unless each of the following is seen with its own evidence:

  1. the preview unit tests ran and cover at least six pointcut shapes plus the endpoint:
       - execution / within / subclassOf / implementing / args / @annotation / and / @within,
       - a syntax error and an unknown if() condition are an error, not an empty match,
       - a type the agent never rewrites is reported EXCLUDED, a class file that cannot be read is
         UNREADABLE, an unselected class is a named NO_MATCH,
       - the preview never defines the class it reads (initializing a class whose static initializer
         throws must still throw when the class is finally loaded),
       - a competing live definition is named in a note rather than silently folded into the answer,
       - a candidate list over the cap is rejected, and an empty list is an error,
       - the HTTP endpoint agrees with the service, for GET and for both POST body forms.
  2. a source scan: no Class.forName / reflection on the previewed class inside the preview path,
     the endpoint is registered, and the API contract carries the method as a default.
  3. the definition-path expansion is load-bearing: with
     -Dweavergirl.weave.definitionPathClassWide=false the definition-path test must FAIL (that
     switch turns the new expansion off), and with it back on the same test must pass. Without that
     run the test could be green for a reason other than the fix.

Usage:
  scripts/verify-pointcut-preview.sh            # full gate
  scripts/verify-pointcut-preview.sh --fast     # unit tests and source scan only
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
CORE = 'weaver-girl-core'
CORE_REPORTS = os.path.join(REPO, CORE, 'target', 'surefire-reports')
API = 'weaver-girl-api'

# Class -> (minimum case count, minimum distinct test methods). The two floors say different
# things: a count alone can be reached by one parameterized method, and distinct methods alone by
# dozens of assertions crammed into one.
EXPECTED = {
    'PointcutPreviewServiceTest': (17, 17),
    'PointcutPreviewEndpointTest': (7, 7),
    'DefinitionPathWildcardTest': (3, 3),
}

# Surefire's -Dtest matches a simple class name exactly (no substring, no implicit "Test" suffix):
# 'PointcutPreviewService' selects nothing, and with failIfNoSpecifiedTests=false the run would
# then report success while the service's cases never ran. The report floor in check_reports is
# what catches that; the names here must be the full simple names.
PANEL = 'PointcutPreviewServiceTest,PointcutPreviewEndpointTest,DefinitionPathWildcardTest'

BUDGET_SECS = 420

CORE_MAIN = os.path.join(REPO, CORE, 'src/main/java/com/github/cc11001100/weavergirl/core')


def run(command, env, cwd=REPO):
    started = time.time()
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT)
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


def maven_test(pattern, env, extra_properties=(), module=CORE):
    # `-am` is not optional: without it a single-module reactor compiles against the jars in
    # ~/.m2, so another session's last install would be tested instead of this working tree.
    command = ['./mvnw', '-B', '-q', '-o', '-pl', module, '-am', 'test',
               '-Dtest=' + pattern, '-Dsurefire.failIfNoSpecifiedTests=false',
               '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']
    command += list(extra_properties)
    return run(command, env)


def check_reports(problems):
    reports = read_reports(CORE_REPORTS)
    for name, (cases, methods_floor) in sorted(EXPECTED.items()):
        if name not in reports:
            problems.append('missing report for %s' % name)
            continue
        tests, failures, errors, skipped, methods = reports[name]
        if failures or errors:
            problems.append('%s: %d failures, %d errors' % (name, failures, errors))
        if tests < cases:
            problems.append('%s ran %d of at least %d cases' % (name, tests, cases))
        if methods < methods_floor:
            problems.append('%s has %d distinct test methods of at least %d'
                            % (name, methods, methods_floor))


def source_scan(problems):
    """The preview must decide from bytes, never from a loaded class."""
    service = os.path.join(CORE_MAIN, 'management/PointcutPreviewService.java')
    planner = os.path.join(CORE_MAIN, 'transformer/SelfWeavePlanner.java')
    context = os.path.join(CORE_MAIN, 'plugin/DefaultPluginContext.java')
    server = os.path.join(CORE_MAIN, 'management/AgentApiServer.java')
    api_context = os.path.join(REPO, API, 'src/main/java/com/github/cc11001100/weavergirl/api/'
                                         'plugin/PluginContext.java')

    with open(service, encoding='utf-8') as handle:
        text = handle.read()
    # Comments and the javadoc name these on purpose ("the preview never calls Class.forName"), so
    # only code lines are scanned: a forbidden call in a comment is documentation, in a statement it
    # is the defect this gate exists for.
    code = '\n'.join(line for line in text.splitlines()
                     if not line.strip().startswith(('*', '//', '/*')))
    for forbidden in ('Class.forName', 'loadClass(', '.getDeclaredMethods', '.newInstance'):
        if forbidden in code:
            problems.append('PointcutPreviewService loads the previewed class (%s)' % forbidden)
    if 'SelfWeavePlanner.preview' not in text:
        problems.append('PointcutPreviewService no longer asks the planner, so its answer is a '
                        'second, drifting matcher')

    with open(planner, encoding='utf-8') as handle:
        text = handle.read()
    if 'definitionPathClassWideEnabled' not in text:
        problems.append('SelfWeavePlanner has no class-wide definition-path expansion')
    if 'ClassFileMetadata.methodsOf(classfileBuffer)' not in text:
        problems.append('the plan emission never reads the method table from the transform '
                        'bytes, so a class with no class-path resource has no plans')

    with open(context, encoding='utf-8') as handle:
        text = handle.read()
    if 'previewPointcut' not in text or 'PointcutPreviewService.preview' not in text:
        problems.append('DefaultPluginContext does not delegate previewPointcut to the service')

    with open(api_context, encoding='utf-8') as handle:
        text = handle.read()
    if 'PointcutPreviewResult previewPointcut(' not in text:
        problems.append('PluginContext has no previewPointcut default method')

    with open(server, encoding='utf-8') as handle:
        text = handle.read()
    if '"/pointcuts/preview"' not in text:
        problems.append('AgentApiServer does not register /pointcuts/preview')
    for field in ('matchedClasses', 'matchedMethods', 'wouldWeave'):
        if field not in text:
            problems.append('the endpoint JSON no longer carries %s' % field)


def main(fast):
    env = dict(os.environ)
    # A test JVM that can attach a Byte Buddy agent: DefinitionPathWildcardTest skips itself
    # otherwise, and a skipped test would make this gate vacuous.
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25 -Djdk.attach.allowAttachSelf=true')
    total_started = time.time()
    problems = []

    if os.path.isdir(CORE_REPORTS):
        shutil.rmtree(CORE_REPORTS)

    code, output, elapsed = run(
        ['./mvnw', '-B', '-q', '-o', '-pl', API + ',' + CORE, '-am', 'compile', '-DskipTests',
         '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip'], env)
    if code != 0:
        print('FAIL: compiling api and core exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return 1

    code, output, elapsed = maven_test(PANEL, env)
    if code != 0:
        print('FAIL: the preview tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-40:]))
        return 1

    check_reports(problems)
    source_scan(problems)

    if fast:
        if problems:
            print('FAIL: pointcut preview gate')
            for problem in problems:
                print('  - ' + problem)
            return 1
        print('POINTCUT PREVIEW GATE OK (fast): tests and source scan, %.1fs'
              % (time.time() - total_started))
        return 0

    # ---- 3. the definition-path expansion is load-bearing --------------------------------
    code, output, elapsed = maven_test(
        'DefinitionPathWildcardTest', env,
        extra_properties=('-Dweavergirl.weave.definitionPathClassWide=false',))
    if code == 0:
        problems.append('DefinitionPathWildcardTest passed with the expansion switched off, so it '
                        'does not prove the expansion is what reaches a class defined after '
                        'install')
    else:
        print('  definition-path test failed as expected with the expansion off (%.1fs)' % elapsed)

    code, output, elapsed = maven_test('DefinitionPathWildcardTest,PointcutPreviewServiceTest', env)
    if code != 0:
        problems.append('the tests do not pass with the expansion restored:\n%s'
                        % '\n'.join(output.strip().splitlines()[-20:]))

    total = time.time() - total_started
    if problems:
        print('FAIL: pointcut preview gate')
        for problem in problems:
            print('  - ' + problem)
        return 1
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1

    print('POINTCUT PREVIEW GATE OK: tests, source scan, and a disabled-expansion run, %.1fs' % total)
    print('  the preview answers from the class file: no Class.forName, no initialisation')
    print('  a syntax error is an error, not an empty match; unreadable and excluded are named')
    print('  the definition-path expansion is what makes a class-wide pointcut reach a late class')
    return 0


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
