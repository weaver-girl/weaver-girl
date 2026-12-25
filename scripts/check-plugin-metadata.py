#!/usr/bin/env python3
"""Check that every shipped capability jar carries its plugin metadata, and that it agrees with
the plugin it describes.

The loader reads META-INF/weaver-girl-plugin.properties to know the contract a jar was built
against (plugin.apiVersion), the agent release it needs (plugin.minimumAgentVersion), what it
requires and what it exports. A built-in jar without the file loads unchecked, so the checks that
refuse an incompatible third-party jar never run on the jars the project itself ships — which is
what happened for all 126 instrumentation jars and the 16 runtime jars before this check existed.

Both layers are checked, because either one can rot on its own:

  source  every plugin module carries the file, and scripts/gen-plugin-metadata.py --check
          reports it up to date with the module's source (name(), pom description, API version);
  jar     every jar in the packaged plugins directory carries the file, states
          plugin.apiVersion = WeaverPlugin.API_VERSION, a plugin.name that matches the plugin
          META-INF/weavergirl-capabilities lists, and a plugin.version with no unresolved
          ${...} token (an unresolved token means the jar never went through resource filtering).

Usage:
  scripts/check-plugin-metadata.py [plugins-dir]
      (default: weaver-girl-agent/target/plugins; the source check always runs)
  scripts/check-plugin-metadata.py            -> SKIPs the jar layer when nothing is packaged yet
"""
import glob
import os
import re
import subprocess
import sys
import zipfile

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
API_SOURCE = os.path.join(
    REPO, 'weaver-girl-api/src/main/java/com/github/cc11001100/weavergirl/api/plugin/WeaverPlugin.java')
METADATA_PATH = 'META-INF/weaver-girl-plugin.properties'
CAPABILITIES_PATH = 'META-INF/weavergirl-capabilities'


def api_version():
    src = open(API_SOURCE, encoding='utf-8').read()
    m = re.search(r'String\s+API_VERSION\s*=\s*"([^"]+)"', src)
    if not m:
        raise SystemExit('cannot read WeaverPlugin.API_VERSION from ' + API_SOURCE)
    return m.group(1)


def read_entry(jar, name):
    try:
        return jar.read(name).decode('utf-8')
    except KeyError:
        return None


def properties(text):
    props = {}
    for line in (text or '').splitlines():
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line:
            continue
        key, value = line.split('=', 1)
        props[key.strip()] = value.strip()
    return props


def entries(text):
    return [line.strip() for line in (text or '').splitlines()
            if line.strip() and not line.strip().startswith('#')]


def check_source():
    result = subprocess.run(
        [sys.executable, os.path.join(REPO, 'scripts/gen-plugin-metadata.py'), '--check'],
        cwd=REPO)
    return result.returncode == 0


def check_jars(plugin_dir, expected_api_version):
    # -sources and -javadoc are publication companions, not capability jars: they are never put
    # on the plugin path, and their resources are copied unfiltered.
    jars = [p for p in sorted(glob.glob(os.path.join(plugin_dir, '*.jar')))
            if not re.search(r'-(sources|javadoc)\.jar$', p)]
    failures = []
    for jar_path in jars:
        name = os.path.basename(jar_path)
        with zipfile.ZipFile(jar_path) as jar:
            raw = read_entry(jar, METADATA_PATH)
            if raw is None:
                failures.append('%s carries no %s' % (name, METADATA_PATH))
                continue
            props = properties(raw)
            capsules = entries(read_entry(jar, CAPABILITIES_PATH))

            unresolved = [line for line in raw.splitlines() if '${' in line]
            if unresolved:
                failures.append('%s has unresolved tokens in its metadata: %s'
                                % (name, '; '.join(unresolved)))

            if props.get('plugin.apiVersion') != expected_api_version:
                failures.append('%s declares plugin.apiVersion=%s, the API provides %s'
                                % (name, props.get('plugin.apiVersion', '<none>'), expected_api_version))

            for required in ('plugin.name', 'plugin.version', 'plugin.minimumAgentVersion'):
                if not props.get(required):
                    failures.append('%s declares no %s' % (name, required))

            if not capsules:
                failures.append('%s carries no %s' % (name, CAPABILITIES_PATH))
                continue
            declared = props.get('plugin.name', '')
            if len(capsules) == 1:
                # One plugin in the jar: the metadata name is that plugin's name().
                if declared != capsules[0]:
                    failures.append("%s metadata name '%s' is not the plugin name '%s'"
                                    % (name, declared, capsules[0]))
            else:
                # Several plugins in one jar: the metadata names the jar, never one of its plugins
                # (that would tell the loader one plugin's contract covers all of them).
                if declared in capsules:
                    failures.append('%s holds %d plugins but its metadata name is one of them (%s)'
                                    % (name, len(capsules), declared))
            if declared and props.get('plugin.version'):
                filtered_version = props['plugin.version']
                # The jar's own version is on its file name; the metadata version is the
                # unresolved-after-filtering project version and must match it.
                m = re.search(r'-(\d[\w.]*)(?:-sources|-javadoc)?\.jar$', name)
                if m and filtered_version != m.group(1):
                    failures.append('%s declares plugin.version=%s but the artifact is %s'
                                    % (name, filtered_version, m.group(1)))
    return len(jars), failures


def main():
    plugins_dir = sys.argv[1] if len(sys.argv) > 1 else os.path.join(REPO, 'weaver-girl-agent/target/plugins')

    if not check_source():
        print('FAIL: source metadata is missing or stale (run scripts/gen-plugin-metadata.py)',
              file=sys.stderr)
        return 1

    if not os.path.isdir(plugins_dir):
        print('SKIP: no plugin dir at %s (build the agent first: ./mvnw package -DskipTests)'
              % plugins_dir, file=sys.stderr)
        return 0

    count, failures = check_jars(plugins_dir, api_version())
    for failure in failures:
        print('FAIL: ' + failure, file=sys.stderr)
    print()
    if failures:
        print('PLUGIN METADATA CHECK FAILED (%d of %d jar(s))' % (len(failures), count), file=sys.stderr)
        return 1
    print('PLUGIN METADATA OK on %d jar(s)' % count)
    return 0


if __name__ == '__main__':
    sys.exit(main())
