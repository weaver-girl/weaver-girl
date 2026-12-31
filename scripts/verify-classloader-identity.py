#!/usr/bin/env python3
"""Prove a class name plus its loader, not the name alone, identifies a woven class everywhere.

The engine used to key its woven-class record, its original-byte snapshots, the emitted-plan
fingerprints and the planner's plan cache by the internal name only. One agent hosting two
products whose isolated loaders each define the same class name (the child-first plugin loader
exists exactly so they can) then had one entry per name: the second weave replaced the first, and
every name-form hook — a constructor, a class initializer, a field accessor, an argument rewrite,
and {@code SelfWeaveHooks.loadClass}'s fallback — resolved whichever loader happened to be woven
last. A matcher could decide a pointcut against the wrong type, or a reflexive cast threw.

This gate refuses to pass unless three things are seen, each with its own evidence:

  1. the unit tests of the new key space ran (surefire reports read back class by class — a
     `-Dtest=` pattern that matches nothing still exits 0):
       - the engine's own record: two loaders, one name, two classes; a loader-aware lookup
         never crosses loaders; the name-only lookup keeps answering for a contract that only
         holds the name; the bootstrap loader is its own identity; a forgotten loader drops
         exactly its records;
       - the planner's cache: two loaders whose class files differ get their own plans, and the
         loaded path and the definition path share one key space;
       - the unload path: removing a plugin jar drops the plan fingerprint and the woven-class
         record of that loader (checked here with the fix switched off, see step 3);
       - end to end: two isolated loaders each defining the same class, a real weave through
         {@code WeaverTransformer}, and a real catch interceptor that must see each loader's own
         class.
  2. a source scan: every place the engine answers "the woven class for this name" today asks
     with a loader beside the name — no lookup that only knows the name may stand in for one that
     know its class. The two deliberate exceptions (the name-only compatibility entry point and
     its single-name index) are named, so a new name-only lookup cannot slip in unnoticed.
  3. the unload call is not a comment: the plugin loader's unload path must call the forget API.
     Step 1's unload test is run with that line disabled and must then FAIL — a test that passes
     either way would not be evidence that the unload does anything.

Usage:
  scripts/verify-classloader-identity.sh            # full gate
  scripts/verify-classloader-identity.sh --fast     # unit tests and source scan only
"""
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import glob

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WEAVE = 'weaver-girl-weave'
CORE = 'weaver-girl-core'
WEAVE_REPORTS = os.path.join(REPO, WEAVE, 'target', 'surefire-reports')
CORE_REPORTS = os.path.join(REPO, CORE, 'target', 'surefire-reports')

# Class -> (minimum case count, minimum distinct methods). See verify-hook-diagnostics.py for why
# both floors exist: a parameterized method can reach a case count alone, and a count alone cannot
# say the distinct behaviours the gate claims are covered each still have a test of their own.
EXPECTED = {
    WEAVE_REPORTS: {
        'SelfTransformerClassIdentityTest': (6, 6),
        'SelfTransformerPlanSignatureTest': (3, 3),
    },
    CORE_REPORTS: {
        'SelfWeavePlannerLoaderKeyTest': (2, 2),
        'CrossLoaderCatchDispatchTest': (2, 2),
        'PluginUnloadForgetsEngineStateTest': (1, 1),
    },
}

# The one call site that legitimately answers by name alone: the compatibility fallback a woven
# hook uses when its thread's loader does not hold the class. Every other lookup must carry a
# loader, and this one is named so a second name-only lookup cannot slip in unnoticed.
ALLOWED_NAME_ONLY = {
    ('weaver-girl-core/src/main/java/com/github/cc11001100/weavergirl/core/transformer/'
     'SelfWeaveHooks.java', 509),
}

# The gate is run by the Stop hook, so it times itself: four maven runs (two module test runs, the
# compile that precedes them, and the disabled-fix run plus its restore) fit under this.
BUDGET_SECS = 300

# The unload call the plugin loader must make, written as the gate needs to disable it.
UNLOAD_CALL = ('com.github.cc11001100.weavergirl.core.transformer.'
               'SelfWeavePlanner.forgetLoaderOf(loader);')

def run(command, env, cwd=REPO):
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
    # `-am` is not optional: a single-module reactor resolves weaver-girl-weave from the installed
    # jar in ~/.m2, so core would compile against whatever engine version was last installed there
    # instead of the one in this working tree.
    command = ['./mvnw', '-B', '-q', '-o', '-pl', module, '-am', 'test',
               '-Dtest=' + pattern, '-Dsurefire.failIfNoSpecifiedTests=false',
               '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip']
    return run(command, env)


def check_reports(directories, problems):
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


def source_scan(problems):
    """Every woven-class lookup whose caller could know the loader must pass one."""
    sites = []
    files = glob.glob(os.path.join(
        REPO, 'weaver-girl-weave/src/main/java/com/github/cc11001100/weavergirl/weave/*.java'))
    files += glob.glob(os.path.join(
        REPO, CORE, 'src/main/java/com/github/cc11001100/weavergirl/core/transformer/*.java'))
    for path in files:
        with open(path, encoding='utf-8') as handle:
            text = handle.read()
        relative = os.path.relpath(path, REPO)
        for match in re.finditer(r'\.wovenClass\(\s*([^)]*)\)', text):
            line = text.count('\n', 0, match.start()) + 1
            argument = match.group(1).strip()
            if ',' in argument:
                continue   # (loader, name): the identity form
            if (relative, line) in ALLOWED_NAME_ONLY:
                continue
            sites.append('%s:%d  .wovenClass(%s)' % (relative, line, argument))
    if sites:
        problems.append('a woven-class lookup by name alone: %s' % '; '.join(sites))

    # The record must be keyed by an identity, and the planner's cache too.
    engine = os.path.join(REPO, 'weaver-girl-weave/src/main/java/com/github/cc11001100/'
                                 'weavergirl/weave/SelfTransformer.java')
    with open(engine, encoding='utf-8') as handle:
        text = handle.read()
    if not re.search(r'ConcurrentHashMap<ClassIdentity,\s*Class<\?>>\s*\n?\s*WOVEN_CLASSES',
                     text):
        problems.append('WOVEN_CLASSES is not keyed by ClassIdentity (loader, name)')
    planner = os.path.join(REPO, CORE, 'src/main/java/com/github/cc11001100/weavergirl/core/'
                                      'transformer/SelfWeavePlanner.java')
    with open(planner, encoding='utf-8') as handle:
        text = handle.read()
    if not re.search(r'Map<ClassIdentity,\s*CachedPlans>\s*planCache', text):
        problems.append('the planner cache planCache is not keyed by ClassIdentity')


def main(fast):
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    total_started = time.time()
    problems = []

    for directory in (WEAVE_REPORTS, CORE_REPORTS):
        if os.path.isdir(directory):
            shutil.rmtree(directory)

    # `-pl core` alone compiles against whatever weaver-girl-weave left in target/classes, so a
    # stale engine is the usual way a core test passes against code nobody is looking at. Build
    # both modules (with their reactor dependencies) before either is tested.
    code, output, elapsed = run(
        ['./mvnw', '-B', '-q', '-o', '-pl', WEAVE + ',' + CORE, '-am', 'compile',
         '-DskipTests', '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip', '-Djapicmp.skip'],
        env)
    if code != 0:
        print('FAIL: compiling both modules exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return 1

    code, output, elapsed = maven_test(
        WEAVE, 'SelfTransformerClassIdentityTest,SelfTransformerPlanSignatureTest', env)
    if code != 0:
        print('FAIL: weaver-girl-weave tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return 1

    code, output, elapsed = maven_test(
        CORE,
        'SelfWeavePlannerLoaderKeyTest,CrossLoaderCatchDispatchTest,'
        'PluginUnloadForgetsEngineStateTest', env)
    if code != 0:
        print('FAIL: weaver-girl-core tests exited %d after %.1fs' % (code, elapsed))
        print('\n'.join(output.strip().splitlines()[-30:]))
        return 1

    check_reports((WEAVE_REPORTS, CORE_REPORTS), problems)
    source_scan(problems)

    if fast:
        if problems:
            print('FAIL: classloader identity gate')
            for problem in problems:
                print('  - ' + problem)
            return 1
        print('CLASSLOADER IDENTITY GATE OK (fast): unit tests and source scan, %.1fs'
              % (time.time() - total_started))
        return 0

    # ---- 3. the fix is load-bearing: with the unload call disabled the unload test must fail ----
    loader_path = os.path.join(
        REPO, CORE,
        'src/main/java/com/github/cc11001100/weavergirl/core/plugin/PluginLoader.java')
    with open(loader_path, encoding='utf-8') as handle:
        original = handle.read()
    if UNLOAD_CALL not in original:
        problems.append('PluginLoader.unloadJar no longer calls %s; an unloaded jar would keep '
                        'its engine records' % UNLOAD_CALL)
    else:
        disabled = original.replace(UNLOAD_CALL, '// gate-check: unload call disabled')
        with open(loader_path, 'w', encoding='utf-8') as handle:
            handle.write(disabled)
        try:
            code, output, elapsed = maven_test(CORE, 'PluginUnloadForgetsEngineStateTest', env)
            if code == 0:
                problems.append('the unload test passed with the unload call disabled, so it does '
                                'not prove the unload forgets anything')
            else:
                print('  unload test failed as expected with the call disabled (%.1fs)'
                      % elapsed)
        finally:
            with open(loader_path, 'w', encoding='utf-8') as handle:
                handle.write(original)

    # The final state is the real (fixed) one: the same test must pass with the call in place.
    code, output, elapsed = maven_test(CORE, 'PluginUnloadForgetsEngineStateTest', env)
    if code != 0:
        problems.append('the unload test does not pass with the fix restored:\n%s'
                        % '\n'.join(output.strip().splitlines()[-20:]))

    total = time.time() - total_started
    if problems:
        print('FAIL: classloader identity gate')
        for problem in problems:
            print('  - ' + problem)
        return 1
    if total > BUDGET_SECS:
        print('FAIL: took %.1fs, over the %ds budget (the Stop hook times this command)'
              % (total, BUDGET_SECS))
        return 1

    print('CLASSLOADER IDENTITY GATE OK: unit tests, source scan and a disabled-fix run, %.1fs'
          % total)
    print('  two loaders, one name: each gets its own plan, its own woven record, its own dispatch')
    print('  a loader-aware lookup never crosses loaders; the name-only entry point is the one '
          'by name')
    print('  an unload drops that loader\'s plans and records — proven by the fix being '
          'load-bearing')
    return 0


if __name__ == '__main__':
    sys.exit(main('--fast' in sys.argv[1:]))
