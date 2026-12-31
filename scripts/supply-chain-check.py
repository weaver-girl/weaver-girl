#!/usr/bin/env python3
"""Supply-chain gate: the build must be reproducible, declare its components, and pin its tools.

Four things are checked, each because a release that skips them cannot be audited:

  SBOM        the reactor writes a CycloneDX inventory (target/bom.json) that lists third-party
              components. A BOM with zero components is refused: the contract modules declare their
              dependencies `provided`, so a per-module BOM of them lists nothing at all, which is
              why the reactor-wide aggregate is the one that counts.

  reproducible two `clean package` runs of the same module must produce a byte-identical jar, and
              its entries must carry the `project.build.outputTimestamp` the root pom pins. The
              hash alone is not enough: maven-jar-plugin normalises entries to 1980 by itself, so
              a reproducible jar proves nothing about the property; the property alone is not
              enough either, because it could be edited away unnoticed. It is checked on an
              ordinary contract module (small, fast) and on a shaded plugin jar (the shade step
              rewrites a whole dependency tree, so it is the harder case).

  wrapper     the maven wrapper must pin the distribution with `distributionSha256Sum`, and the
              pin must belong to the archive its `distributionUrl` names. A wrapper that downloads
              and runs a Maven distribution without checking it is a remote-code path in every
              build that uses it, and a pin is only evaluated on a cache miss, so a wrong hash can
              sit unnoticed on any machine with a warm ~/.m2/wrapper.

  NOTICE      the repository must carry a NOTICE file naming third-party components and their
              licences, and every component the SBOM lists must be represented in it (by artifact
              name). A NOTICE that goes stale as dependencies are added is the usual failure, so the
              two are cross-checked rather than each merely existing.

The BOM is always regenerated before it is read: the plugin is bound to the reactor root's
`validate` phase, so this costs a few seconds and compiles nothing, while a BOM left over from an
older pom would let every component check pass against a dependency set the repository no longer
has.

Usage:
  scripts/supply-chain-check.py               # regenerate the BOM, then run all four checks
  scripts/supply-chain-check.py --build       # additionally package the whole reactor first
"""
import json
import os
import re
import subprocess
import sys

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BOM = os.path.join(REPO, 'target', 'bom.json')
CONTRACT_MODULE = 'weaver-girl-api'
SHADED_MODULE = 'weaver-girl-plugins/weaver-girl-plugins-jdbc/weaver-girl-plugin-hikari'
WRAPPER_PROPS = os.path.join(REPO, '.mvn', 'wrapper', 'maven-wrapper.properties')
NOTICE = os.path.join(REPO, 'NOTICE')


def read(path, what):
    try:
        return open(path, encoding='utf-8', errors='replace').read()
    except FileNotFoundError:
        raise SystemExit('FAIL: %s missing (%s)' % (what, os.path.relpath(path, REPO)))


def project_version():
    text = read(os.path.join(REPO, 'pom.xml'), 'the root pom')
    match = re.search(r'<version>([^<]+)</version>', text)
    if not match:
        raise SystemExit('FAIL: cannot read the project version')
    return match.group(1)


def module_jar(module_dir, version):
    name = os.path.basename(module_dir)
    return os.path.join(REPO, module_dir, 'target', '%s-%s.jar' % (name, version))


def maven(module_dir, phase):
    """Run `<phase>` on one module; returns the jar path it produced."""
    version = project_version()
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    base = ['./mvnw', '-B', '-q', '-o', '-pl', module_dir]
    tail = ['clean', phase, '-DskipTests', '-Djacoco.skip', '-Dcheckstyle.skip', '-Dspotbugs.skip']
    # Build the module alone: with `-am` the reactor rebuilds every parent on each run too, which
    # turns a two-build hash comparison into a two-minute one (the gate has a 120 s budget). The
    # `-am` fallback keeps a cold checkout working (parents not in ~/.m2 yet); the jar is
    # byte-identical either way, which is exactly what `project.build.outputTimestamp` buys.
    failure = None
    for reactor in ([], ['-am']):
        result = subprocess.run(base + reactor + tail, cwd=REPO, env=env,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if result.returncode == 0:
            failure = None
            break
        failure = result
    if failure is not None:
        raise SystemExit('FAIL: %s clean %s exited %d\n%s'
                         % (module_dir, phase,
                            failure.returncode,
                            failure.stdout.decode('utf-8', 'replace')[-1500:]))
    jar = module_jar(module_dir, version)
    if not os.path.isfile(jar):
        raise SystemExit('FAIL: %s produced no jar at %s' % (module_dir, jar))
    return jar


def digest(path):
    import hashlib
    sha = hashlib.sha256()
    with open(path, 'rb') as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b''):
            sha.update(chunk)
    return sha.hexdigest()


def check_sbom():
    problems = []
    if not os.path.isfile(BOM):
        problems.append('no aggregate SBOM at %s (run a reactor `package`)'
                        % os.path.relpath(BOM, REPO))
        return problems, 0
    data = json.load(open(BOM, encoding='utf-8'))
    if data.get('bomFormat') != 'CycloneDX':
        problems.append('bom.json is not CycloneDX (%r)' % data.get('bomFormat'))
    components = data.get('components') or []
    third_party = [c for c in components
                   if not c.get('group', '').startswith('io.github.cc11001100')
                   and not c.get('name', '').startswith('weaver-girl')]
    if not third_party:
        problems.append('the SBOM lists no third-party component, so it proves nothing')
    return problems, len(components)


def check_reproducible(module_dir):
    # Two builds of the same tree must agree byte for byte, and the entries must carry the pinned
    # release date. Either half alone is vacuous: maven-jar-plugin normalises entries to 1980 on
    # its own, so a reproducible jar proves nothing about the property, while the property without
    # a hash comparison could be edited away and unnoticed.
    pin = re.search(r'<project.build.outputTimestamp>(\d{4}-\d{2}-\d{2})',
                    read(os.path.join(REPO, 'pom.xml'), 'the root pom'))
    if not pin:
        return ['the root pom sets no project.build.outputTimestamp, so releases carry build times']
    jar = maven(module_dir, 'package')
    first = digest(jar)
    problems = []
    stamp = jar_entry_stamp(jar)
    if stamp is None or not stamp.startswith(pin.group(1)):
        problems.append('%s entries are stamped %s, not the pinned %s'
                        % (os.path.basename(jar), stamp, pin.group(1)))
    second = digest(maven(module_dir, 'package'))
    if first != second:
        problems.append('%s is not reproducible: %s then %s' % (os.path.basename(module_dir),
                                                               first[:16], second[:16]))
    return problems


def jar_entry_stamp(jar):
    """First entry's timestamp as `YYYY-MM-DD HH:MM`; None if the jar is unreadable."""
    import zipfile
    try:
        with zipfile.ZipFile(jar) as archive:
            info = archive.infolist()[0]
    except (OSError, zipfile.BadZipFile):
        return None
    return '%04d-%02d-%02d %02d:%02d' % info.date_time[:5]


def check_wrapper():
    text = read(WRAPPER_PROPS, 'the maven wrapper properties')
    problems = []
    match = re.search(r'distributionSha256Sum=([0-9a-f]{64})', text)
    if not match:
        problems.append('maven-wrapper.properties has no distributionSha256Sum')
    url = re.search(r'distributionUrl=(.+)', text)
    if not url:
        problems.append('maven-wrapper.properties has no distributionUrl')
    elif match:
        # The checksum must belong to the file the URL names, not to some other Maven build: a
        # mismatched pin fails the wrapper's own validation, but only on a cache miss, so the
        # mistake can sit unnoticed for months on a machine with a warm ~/.m2/wrapper.
        filename = url.group(1).strip().rsplit('/', 1)[-1]
        pinned = json.load(open(os.path.join(REPO, '.mvn', 'wrapper', 'checksums.json'),
                                encoding='utf-8'))
        if pinned.get(filename) != match.group(1):
            problems.append('distributionSha256Sum does not match checksums.json for %s'
                            % filename)
    return problems


def check_notice():
    text = read(NOTICE, 'the NOTICE file')
    problems = []
    if not os.path.isfile(BOM):
        return problems
    data = json.load(open(BOM, encoding='utf-8'))
    missing = []
    for component in data.get('components') or []:
        name = component.get('name', '')
        if not name or name.startswith('weaver-girl'):
            continue
        # Match on the artifact name: a NOTICE that names the component's licence without the
        # artifact is the wrong direction; the artifact name is what an operator greps for.
        if not re.search(r'\b%s\b' % re.escape(name), text):
            missing.append('%s:%s' % (component.get('group', ''), name))
    if missing:
        problems.append('NOTICE does not name %d SBOM component(s): %s'
                        % (len(missing), ', '.join(sorted(missing)[:8])))
    return problems


def maven_reactor(phase):
    """Run `<phase>` over the whole reactor; the aggregate BOM goal is bound to `validate`."""
    env = dict(os.environ)
    env.setdefault('JAVA_TOOL_OPTIONS', '-XX:MaxRAMPercentage=25')
    result = subprocess.run(
        ['./mvnw', '-B', '-q', phase, '-DskipTests', '-Djacoco.skip',
         '-Dcheckstyle.skip', '-Dspotbugs.skip'],
        cwd=REPO, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode != 0:
        raise SystemExit('FAIL: the reactor %s exited %d\n%s'
                         % (phase, result.returncode,
                            result.stdout.decode('utf-8', 'replace')[-1500:]))


def main(build):
    # Always regenerate: a BOM left over from an older pom is worse than none, because the
    # component checks below would pass against a dependency set the repository no longer has.
    # The goal is bound to `validate`, so regenerating compiles nothing (about 5 s over 168
    # modules). `--build` runs the whole reactor's `package` instead, which also proves every
    # module builds — the reproducible-jar test only covers two of them.
    if os.path.exists(BOM):
        os.remove(BOM)
    maven_reactor('package' if build else 'validate')

    problems = []
    sbom_problems, components = check_sbom()
    problems += sbom_problems
    problems += check_reproducible(CONTRACT_MODULE)
    problems += check_reproducible(SHADED_MODULE)
    problems += check_wrapper()
    problems += check_notice()

    if problems:
        print('FAIL: supply chain')
        for problem in problems:
            print('  - ' + problem)
        return 1
    print('SUPPLY CHAIN OK: SBOM %d components; %s and %s reproducible; wrapper pinned; NOTICE '
          'covers every component' % (components, CONTRACT_MODULE, os.path.basename(SHADED_MODULE)))
    return 0


if __name__ == '__main__':
    sys.exit(main('--build' in sys.argv[1:]))
