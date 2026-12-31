#!/usr/bin/env python3
"""Generate the plugin catalogue: `plugins-catalogue.json` and `docs/plugin-catalogue.md`.

The question this answers is the one a third party asks before adopting the agent: *is my
technology stack covered?* Before this script the answer lived in the source tree — 126 plugin
modules, target classes in `instrumentedLibrary()`, configuration keys in `init()`, and evidence
levels in `docs/compatibility-matrix.md` — none of it machine-readable. The catalogue turns all
four into one artifact generated from the things that actually ship:

  identity            `META-INF/weavergirl-capabilities` in the module (one plugin `name()` per
                      line), which is also what `PluginJarSelector` matches configuration against.
                      A module that carries no marker is refused here rather than guessed at from
                      its artifact name, because the two disagree for several plugins
                      (`exception` jar → `exception-monitor`).
  version             the root pom's `<version>`. The module metadata declares
                      `${project.version}`, which the resource filter resolves only inside the jar.
  instrumented        the literal the plugin's `instrumentedLibrary()` / `instrumentedLibraries()`
  libraries           returns, resolved through `static final String` constants of the same file.
                      A plugin that declares none (a JDK type, or a runtime capability that starts
                      a server) keeps an empty list: absence is information, not a gap.
  configuration       every `getConfig*("<key>")` the plugin's module reads, including the ones
  keys                a helper class in the same module reads on its behalf.
  evidence level      `docs/compatibility-matrix.md`, whose legend is the project's one claim about
                      how far each plugin is proven (CI-tested / Loaded in CI / Harness-tested /
                      Best-effort). Nothing replaces that judgement here: this script reads it.

The catalogue is also checked against the packaged jars when they exist: a jar whose
`plugin.name`, `plugin.version` or capability marker disagrees with the catalogue is a FAIL,
because the artefact people install would then not be the thing the catalogue describes. A jar
the catalogue lists but the package does not carry is a FAIL too.

Usage:
  scripts/gen-plugin-catalogue.py            # (re)write plugins-catalogue.json + docs/plugin-catalogue.md
  scripts/gen-plugin-catalogue.py --check    # exit 1 when either file is missing or would change

The inputs are sources and jars only — no Maven, no compilation — so the check runs in about a
second and is safe to use as a gate. When `weaver-girl-agent/target/plugins` has not been built the
jar cross-check is skipped, and the OK line says so instead of claiming jars agree.
"""
import glob
import json
import os
import re
import sys
import zipfile

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT_POM = os.path.join(REPO, 'pom.xml')
JSON_OUT = os.path.join(REPO, 'plugins-catalogue.json')
MD_OUT = os.path.join(REPO, 'docs', 'plugin-catalogue.md')
MATRIX = os.path.join(REPO, 'docs', 'compatibility-matrix.md')
PACKAGED_PLUGINS = os.path.join(REPO, 'weaver-girl-agent', 'target', 'plugins')
CAPABILITIES_PATH = 'src/main/resources/META-INF/weavergirl-capabilities'
METADATA_PATH = 'META-INF/weaver-girl-plugin.properties'

# The evidence levels, most to least proving. A plugin named in the matrix may appear in more than
# one table (a CI row and a harness row); the strongest claim is the one recorded.
LEVELS = ['CI-tested', 'Harness-tested', 'Loaded in CI', 'Best-effort']
# Not in the matrix legend: a module that even a matcher-level unit test does not exist for.
# There is no matrix row to read, so it is reported as what it is rather than as Best-effort.
UNTESTED = 'Untested'

LEGEND = {
    'CI-tested': 'A CI job boots the framework with the agent attached and asserts interception.',
    'Harness-tested': 'PluginTestHarness loads this plugin, weaves the real library, and asserts a '
                      'callback ran — an interception proof, run on every mvn test.',
    'Loaded in CI': 'The framework is on the classpath of a CI boot with the agent attached, but '
                    'no assertion is specific to this plugin.',
    'Best-effort': 'Unit tests assert the matcher only; no automation has booted the target '
                   'library under the agent.',
    'Untested': 'No unit test and no matrix row: the plugin exists and compiles, nothing more.',
}

PLUGIN_CLASS = re.compile(
    r'(?:public\s+)?(?:final\s+)?(?:abstract\s+)?class\s+(\w+)\s+'
    r'(?:extends\s+AbstractPlugin|implements\s+WeaverPlugin)')
STRING_CONST = re.compile(
    r'(?:static\s+final|final\s+static)\s+String\s+([A-Za-z_][\w]*)\s*=\s*"([^"]+)"')
ARRAY_CONST = re.compile(
    r'(?:static\s+final|final\s+static)\s+String\[\]\s+([A-Za-z_][\w]*)\s*=\s*\{([^}]*)\}')
LIBRARY_METHOD = re.compile(r'String(?:\[\])?\s+instrumentedLibrar(?:y|ies)\s*\(\s*\)\s*')
CONFIG_CALL = re.compile(
    r'getConfig(?:Boolean|Long|Int|Enum)?\s*\(\s*(?:"([^"]+)"|([A-Za-z_][\w]*))')
NAME_METHOD = re.compile(r'public\s+String\s+name\s*\(\s*\)\s*\{(.*?)\}', re.S)


def read(path):
    with open(path, encoding='utf-8') as handle:
        return handle.read()


def project_version():
    for line in read(ROOT_POM).splitlines():
        text = line.strip()
        if text.startswith('<version>') and text.endswith('</version>'):
            return text[len('<version>'):-len('</version>')]
    raise SystemExit('cannot read <version> from ' + ROOT_POM)


def java_sources(root):
    return sorted(p for p in glob.glob(os.path.join(root, 'src', 'main', 'java', '**', '*.java'),
                                       recursive=True) if '/target/' not in p)


def plugin_modules():
    """(module dir, artifact id, group) for every built-in capability and runtime module."""
    modules = []
    for pom in sorted(glob.glob(os.path.join(REPO, 'weaver-girl-plugins', '**',
                                             'weaver-girl-plugin-*', 'pom.xml'), recursive=True)):
        if '/target/' in pom:
            continue
        module = os.path.dirname(pom)
        group = os.path.basename(os.path.dirname(module))
        modules.append((module, os.path.basename(module), group, 'builtin'))
    for pom in sorted(glob.glob(os.path.join(REPO, 'weaver-girl-runtime-plugins', '*', 'pom.xml'))):
        module = os.path.dirname(pom)
        group = 'runtime'
        modules.append((module, os.path.basename(module), group, 'runtime'))
    return modules


def marker_names(module):
    path = os.path.join(module, CAPABILITIES_PATH)
    if not os.path.exists(path):
        return []
    return [line.strip() for line in read(path).splitlines()
            if line.strip() and not line.strip().startswith('#')]


def constants_of(text):
    """String constants of one source file, single-valued and array-valued."""
    constants = {}
    for name, value in STRING_CONST.findall(text):
        constants[name] = [value]
    for name, body in ARRAY_CONST.findall(text):
        constants[name] = re.findall(r'"([^"]+)"', body)
    return constants


def method_body(text, match):
    """The braces of the method whose signature ends at `match`, or '' when it has no body."""
    brace = text.find('{', match.end())
    if brace < 0:
        return ''
    depth = 0
    for index in range(brace, len(text)):
        char = text[index]
        if char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return text[brace + 1:index]
    return ''


def name_of(text):
    """The string literal the plugin's `name()` returns, or the constant it returns, or None."""
    match = NAME_METHOD.search(text)
    if not match:
        return None
    body = match.group(1)
    literal = re.search(r'return\s+"([^"]+)"', body)
    if literal:
        return literal.group(1)
    ident = re.search(r'return\s+([A-Za-z_][\w]*)\s*;', body)
    if ident:
        values = constants_of(text).get(ident.group(1))
        if values:
            return values[0]
    # A name built at runtime (the AI governance plugin takes its section name from its
    # constructor, defaulting to a constant). The marker file is authoritative in that case.
    return None


def libraries_of(text):
    """Every fully-qualified class name the plugin declares as the library it instruments."""
    constants = constants_of(text)
    libraries = []
    for match in LIBRARY_METHOD.finditer(text):
        body = method_body(text, match)
        for statement in re.findall(r'return\s+(.*?)\s*;', body, re.S):
            for literal in re.findall(r'"([^"]+)"', statement):
                libraries.append(literal)
            for ident in re.findall(r'[A-Za-z_][\w]*', statement):
                for value in constants.get(ident, []):
                    libraries.append(value)
    return libraries


def config_keys_of(module, plugin_files):
    """Every configuration key the plugin's module reads.

    Read across the whole module, not just the plugin class: a module may keep its keys in one
    helper (`AiCapabilityConfig`) and read them on the plugin's behalf. Keys a helper is handed by
    its caller are included that way, so the catalogue names what a deployment can actually set.
    """
    keys = set()
    for path in java_sources(module):
        text = read(path)
        constants = constants_of(text)
        for literal, ident in CONFIG_CALL.findall(text):
            if literal:
                keys.add(literal)
            elif ident in constants:
                keys.update(constants[ident])
    return keys


def plugin_classes(module, artifact, names):
    """The plugin source files of a module, with the name each declares.

    One module may hold two plugins (`weaver-girl-plugin-async` does). The marker says how many
    there are and what the loader will call them; the source says what `name()` returns. The two
    must agree, because `name()` is what events, metrics and configuration sections carry while the
    marker is what `PluginJarSelector` matches against — a jar where they differ is a plugin whose
    configuration keys land under one name and whose events land under another.

    The one exception is a `name()` built at runtime from a constructor argument (the AI
    governance plugin, whose default lives in a constant the return statement never names): the
    marker supplies the name, and the entry records that it came from the marker.
    """
    found = []
    for path in java_sources(module):
        text = read(path)
        match = PLUGIN_CLASS.search(text)
        if not match:
            continue
        found.append({'file': path, 'class': match.group(1), 'name': name_of(text), 'text': text})
    problems = []
    if not found:
        return [], ['%s lists %s but no source declares a plugin class'
                    % (artifact, sorted(names))]
    # A plugin whose name lives in a field it was constructed with leaves `name_of()` None; all
    # the others come in with the name they return. Pair resolved ones with the marker first, so
    # an unresolved source takes the name the others did not claim.
    unresolved = [entry for entry in found if not entry['name']]
    resolved = sorted((entry for entry in found if entry['name']), key=lambda e: e['name'])
    unclaimed = sorted(names)
    for entry in resolved:
        if entry['name'] in unclaimed:
            entry['nameSource'] = 'source'
            unclaimed.remove(entry['name'])
        else:
            problems.append("%s: %s returns the name '%s', which its marker %s does not list"
                            % (artifact, entry['class'], entry['name'], sorted(names)))
    for entry in unresolved:
        if unclaimed:
            entry['name'] = unclaimed.pop(0)
            entry['nameSource'] = 'marker'
        else:
            problems.append('%s: %s builds its name at runtime and no unclaimed marker entry '
                            'remains in %s' % (artifact, entry['class'], sorted(names)))
    for name in unclaimed:
        problems.append('%s: no source declares the marker entry %s' % (artifact, name))
    return found, problems


def has_unit_test(module):
    return os.path.isdir(os.path.join(module, 'src', 'test', 'java'))


def matrix_levels():
    """Plugin name → strongest evidence level the compatibility matrix claims for it."""
    text = read(MATRIX)
    levels = {}

    def record(name, level):
        current = levels.get(name)
        if level == UNTESTED:
            return
        if current is None or LEVELS.index(level) < LEVELS.index(current):
            levels[name] = level

    for line in text.splitlines():
        if not line.startswith('|'):
            continue
        cells = [cell.strip() for cell in line.strip().strip('|').split('|')]
        if len(cells) < 2:
            continue
        names = re.findall(r'`([^`]+)`', cells[0])
        # Only the plugin-name column lists plugin names; the later tables carry one per row too.
        names = [name for name in names if '.' not in name and '/' not in name and ' ' not in name]
        if not names:
            continue
        level = None
        for cell in cells[1:]:
            for candidate in LEVELS:
                if cell == candidate or cell.strip('*') == candidate:
                    level = candidate
        if level:
            for name in names:
                record(name, level)
        else:
            # A row without a level column is a target-class or harness row: harness rows prove
            # interception for the named plugin, target rows prove nothing beyond the matcher.
            harness = any('PluginTestHarness' in cell or 'EndToEndTest' in cell for cell in cells[1:])
            for name in names:
                record(name, 'Harness-tested' if harness else 'Best-effort')
    return levels


def catalogue():
    version = project_version()
    levels = matrix_levels()
    problems = []
    plugins = []
    for module, artifact, group, kind in plugin_modules():
        names = marker_names(module)
        if not names:
            problems.append('%s carries no %s' % (artifact, CAPABILITIES_PATH))
            continue
        entries, name_problems = plugin_classes(module, artifact, names)
        problems.extend(name_problems)
        if not entries:
            problems.append('%s declares %s but no plugin class' % (artifact, ', '.join(names)))
            continue
        keys = sorted(config_keys_of(module, entries))
        for entry in entries:
            libraries = sorted(set(libraries_of(entry['text'])))
            name = entry['name']
            level = levels.get(name) or (UNTESTED if not has_unit_test(module) else 'Best-effort')
            plugins.append({
                'name': name,
                'module': artifact,
                'groupId': group,
                'kind': 'runtime' if kind == 'runtime' else 'instrumentation',
                'version': version,
                'description': description_of(module),
                'pluginClass': entry['class'],
                'instrumentedLibraries': libraries,
                'configKeys': keys,
                'evidence': level,
                'unitTest': has_unit_test(module),
            })
    plugins.sort(key=lambda plugin: plugin['name'])
    duplicates = sorted({plugin['name'] for plugin in plugins
                         if plugins.count(plugin['name']) > 1})
    if duplicates:
        problems.append('duplicate plugin names: ' + ', '.join(duplicates))
    document = {
        'schemaVersion': 1,
        'agentVersion': version,
        'pluginApiVersion': api_version(),
        'generated': 'scripts/gen-plugin-catalogue.py — edit the plugin source, not this file',
        'evidenceLegend': LEGEND,
        'counts': {
            'plugins': len(plugins),
            'modules': len({plugin['module'] for plugin in plugins}),
            'instrumentation': sum(1 for p in plugins if p['kind'] == 'instrumentation'),
            'runtime': sum(1 for p in plugins if p['kind'] == 'runtime'),
            'withInstrumentedLibrary': sum(1 for p in plugins if p['instrumentedLibraries']),
            'withConfigKeys': sum(1 for p in plugins if p['configKeys']),
            'byEvidence': {level: sum(1 for p in plugins if p['evidence'] == level)
                           for level in LEVELS + [UNTESTED]},
            'byGroup': {group: sum(1 for p in plugins if p['groupId'] == group)
                        for group in sorted({p['groupId'] for p in plugins})},
        },
        'plugins': plugins,
    }
    return document, problems


def api_version():
    source = os.path.join(REPO, 'weaver-girl-api', 'src', 'main', 'java', 'com', 'github',
                          'cc11001100', 'weavergirl', 'api', 'plugin', 'WeaverPlugin.java')
    match = re.search(r'String\s+API_VERSION\s*=\s*"([^"]+)"', read(source))
    if not match:
        raise SystemExit('cannot read WeaverPlugin.API_VERSION from ' + source)
    return match.group(1)


def description_of(module):
    match = re.search(r'<description>(.*?)</description>', read(os.path.join(module, 'pom.xml')), re.S)
    return ' '.join(match.group(1).split()) if match else ''


def json_text(document):
    return json.dumps(document, indent=2, ensure_ascii=False) + '\n'


def markdown_libraries(plugin):
    return '<br>'.join('`%s`' % library for library in plugin['instrumentedLibraries']) or '—'


def markdown_keys(plugin):
    keys = plugin['configKeys']
    if not keys:
        return '—'
    return ', '.join('`%s`' % key for key in keys)


def markdown_text(document):
    plugins = document['plugins']
    counts = document['counts']
    lines = [
        '# Plugin catalogue',
        '',
        '<!-- Generated by scripts/gen-plugin-catalogue.py — edit the plugin source, not this file. -->',
        '',
        'Machine-readable copy: [`plugins-catalogue.json`](../plugins-catalogue.json) (same data, for',
        'tooling: filter by `instrumentedLibraries` to answer "is my stack covered?", read `configKeys`',
        'to see what a plugin can be configured with).',
        '',
        'Agent **%s**, plugin API **%s**. **%d plugins in %d modules** (%d instrumentation, %d runtime); '
        '%d declare the library they instrument, %d read at least one configuration key.'
        % (document['agentVersion'], document['pluginApiVersion'], counts['plugins'],
           counts['modules'], counts['instrumentation'], counts['runtime'],
           counts['withInstrumentedLibrary'], counts['withConfigKeys']),
        '',
        'A plugin with no instrumented library targets a JDK type or is a runtime capability (it',
        'starts a server, watches a file, exports spans) — it does not need the library to be present.',
        'Configuration keys are read through `PluginContext`, so each also works as a plugin-scoped',
        'YAML entry (`plugins.<name>.<key>`), as `-Dweavergirl.plugin.<name>.<key>`, and as a plain',
        '`-D<key>` setting.',
        '',
        '## Evidence levels',
        '',
        '| Level | What it means |',
        '|---|---|',
    ]
    for level in LEVELS + [UNTESTED]:
        lines.append('| **%s** | %s |' % (level, LEGEND[level]))
    lines.append('')
    lines.append('Levels are read from [`compatibility-matrix.md`](compatibility-matrix.md), not '
                 're-judged here.')
    lines.append('')
    lines.append('| Level | Plugins |')
    lines.append('|---|---|')
    for level in LEVELS + [UNTESTED]:
        lines.append('| %s | %d |' % (level, counts['byEvidence'][level]))
    lines.append('')
    # Instrumentation groups first (the ones a deployment meets most), the agent's own runtime
    # capabilities last: they are infrastructure, not a library that has to be present.
    groups = sorted((group for group in counts['byGroup'] if group != 'runtime'))
    if 'runtime' in counts['byGroup']:
        groups.append('runtime')
    for group in groups:
        title = group[len('weaver-girl-plugins-'):] if group.startswith('weaver-girl-plugins-') else group
        lines.append('## %s (%d)' % (title, counts['byGroup'][group]))
        lines.append('')
        if group == 'runtime':
            lines.append('The agent\'s own optional capabilities. Each is off until its configuration '
                         'key turns it on.')
            lines.append('')
        lines.append('| Plugin | Version | Module | Instrumented libraries | Configuration keys | Evidence |')
        lines.append('|---|---|---|---|---|---|')
        for plugin in plugins:
            if plugin['groupId'] != group:
                continue
            lines.append('| `%s` | %s | `%s` | %s | %s | %s |'
                         % (plugin['name'], plugin['version'], plugin['module'],
                            markdown_libraries(plugin), markdown_keys(plugin), plugin['evidence']))
        lines.append('')
    lines.append('## Adding a plugin')
    lines.append('')
    lines.append('A third-party plugin is one jar in the agent\'s `plugins/` directory. See '
                 '[`plugin-developer-guide.md`](plugin-developer-guide.md) and the runnable')
    lines.append('[`examples/third-party-plugin`](../examples/third-party-plugin/) that this '
                 'repository builds and tests from scratch.')
    lines.append('')
    return '\n'.join(lines)


def jar_layer(document, problems):
    """Cross-check the catalogue against the packaged jars, when they have been built."""
    if not os.path.isdir(PACKAGED_PLUGINS):
        return 0
    jars = sorted(glob.glob(os.path.join(PACKAGED_PLUGINS, '*.jar')))
    jars = [jar for jar in jars if not re.search(r'-(sources|javadoc)\.jar$', jar)]
    expected = {plugin['module'] for plugin in document['plugins']}
    by_module = {}
    for plugin in document['plugins']:
        by_module.setdefault(plugin['module'], []).append(plugin)
    checked = 0
    for jar_path in jars:
        name = os.path.basename(jar_path)
        match = re.match(r'(weaver-girl-(?:plugin|runtime)-[\w-]+)-(\d[\w.]*)\.jar$', name)
        if not match:
            continue
        artifact, version = match.group(1), match.group(2)
        checked += 1
        if artifact not in expected:
            problems.append('%s is packaged but is not in the catalogue' % name)
            continue
        declared = by_module[artifact][0]
        if version != declared['version']:
            problems.append('%s is packaged at version %s, the catalogue says %s'
                            % (name, version, declared['version']))
        with zipfile.ZipFile(jar_path) as jar:
            try:
                props = jar.read(METADATA_PATH).decode('utf-8')
            except KeyError:
                problems.append('%s carries no %s' % (name, METADATA_PATH))
                continue
            if CAPABILITIES_PATH[CAPABILITIES_PATH.index('META-INF'):] not in jar.namelist():
                problems.append('%s carries no META-INF/weavergirl-capabilities' % name)
                continue
            marker = jar.read(CAPABILITIES_PATH[CAPABILITIES_PATH.index('META-INF'):]).decode('utf-8')
        declared_names = sorted(value.strip() for value in re.findall(r'plugin\.name=([^\n]+)', props))
        jar_names = sorted(line.strip() for line in marker.splitlines() if line.strip())
        catalogue_names = sorted(plugin['name'] for plugin in by_module[artifact])
        if not declared_names:
            problems.append('%s declares no plugin.name in %s' % (name, METADATA_PATH))
        for each in declared_names:
            # `plugin.name` is the artifact's short name, which for a jar holding two plugins
            # (`weaver-girl-plugin-async`) is a prefix of theirs, not a name of its own.
            if not any(each == plugin_name or plugin_name.startswith(each + '-')
                       for plugin_name in catalogue_names):
                problems.append('%s declares plugin.name=%s, the catalogue names %s'
                                % (name, each, catalogue_names))
        if jar_names != catalogue_names:
            problems.append('%s lists capabilities %s, the catalogue names %s'
                            % (name, jar_names, catalogue_names))
    missing = sorted(module for module in expected
                     if not any(os.path.basename(jar).startswith(module + '-') for jar in jars))
    for module in missing:
        problems.append('%s is in the catalogue but no jar is packaged for it in %s'
                        % (module, PACKAGED_PLUGINS))
    return checked


def main():
    check = '--check' in sys.argv[1:]
    document, problems = catalogue()
    text = json_text(document)
    markdown = markdown_text(document)
    if problems:
        for problem in problems:
            print('FAIL: ' + problem, file=sys.stderr)
        print('\nPLUGIN CATALOGUE FAILED: %d problem(s)' % len(problems), file=sys.stderr)
        return 1

    checked = jar_layer(document, problems)
    if problems:
        for problem in problems:
            print('FAIL: ' + problem, file=sys.stderr)
        print('\nPLUGIN CATALOGUE FAILED: %d problem(s) against the packaged jars' % len(problems),
              file=sys.stderr)
        return 1

    if check:
        missing, stale = [], []
        for path, wanted in ((JSON_OUT, text), (MD_OUT, markdown)):
            existing = read(path) if os.path.exists(path) else None
            if existing is None:
                missing.append(path)
            elif existing != wanted:
                stale.append(path)
        for path in missing:
            print('MISSING: ' + os.path.relpath(path, REPO))
        for path in stale:
            print('STALE:   ' + os.path.relpath(path, REPO))
        if missing or stale:
            print('run scripts/gen-plugin-catalogue.py to regenerate', file=sys.stderr)
            return 1
        print('PLUGIN CATALOGUE OK: %d plugins in %d modules%s'
              % (len(document['plugins']), document['counts']['modules'],
                 ', %d packaged jars agree' % checked if checked else ''))
        return 0

    for path, content in ((JSON_OUT, text), (MD_OUT, markdown)):
        with open(path, 'w', encoding='utf-8') as out:
            out.write(content)
    print('plugin catalogue: %d plugins in %d modules → %s, %s'
          % (len(document['plugins']), document['counts']['modules'],
             os.path.relpath(JSON_OUT, REPO), os.path.relpath(MD_OUT, REPO)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
