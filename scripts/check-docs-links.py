#!/usr/bin/env python3
"""Documentation gate: every document is reachable from the index, and every link resolves.

A `docs/` tree this size drifts in two directions, and both are invisible without a check:

  coverage   a new document is written and never added to the index, so nobody finds it. The index
             is required to link *every* `.md` under `docs/`; a document that is not linked fails
             the gate, which is what keeps the index honest as the tree grows. Archived and
             process documents count too: they are listed, in their own section, rather than
             quietly dropped from the index and left to rot in an unreachable corner.

  resolution a link points at a path that was renamed, moved, or never existed. Every relative
             link in `docs/` and in `README.md` is resolved against the file that contains it,
             so `docs/index.md` linking `benchmarks/baseline-v1.md` and `README.md` linking
             `docs/ARCHITECTURE.md` are both checked for real.

The tree under check is exactly what a release ships: only git-tracked files. A local working
draft (`.gitignore`d, e.g. the `docs/superpowers/` planning archive) is checked out beside the
real docs on a developer machine but absent from the tag CI builds, so a gate that walked the
working tree passed locally and failed in release. Indexing a file the clone never receives is
also not "keeping the index honest" — it is a map to a hole. So coverage and resolution both
follow `git ls-files`, and a link to an ignored working-tree file counts as missing, because
that is how CI will see it.

The README must also carry an entry point to the index, otherwise a reader who lands on the
repository root has a 29,000-line tree and no map.

Only relative links are resolved: an `https://` link leaves the repository and is not this gate's
business (a link rot checker for external URLs would need the network and would flake in CI).

Runs in about a second; it reads files and never builds anything, so it is safe to call from a
pre-commit hook, CI, or the release gate.

Usage:
  scripts/check-docs-links.py
"""
import os
import re
import subprocess
import sys

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DOCS = os.path.join(REPO, 'docs')
INDEX = os.path.join(DOCS, 'index.md')
README = os.path.join(REPO, 'README.md')

# [text](target) — the target may carry a title ("path.md \"Title\"") and may be wrapped in <>.
LINK = re.compile(r'\[[^\]]*\]\(([^)]*)\)')
FENCE = re.compile(r'^\s*(`{3,}|~{3,})')


def rel(path):
    return os.path.relpath(path, REPO)


def tracked(pathspecs):
    """Git-tracked paths for the given pathspecs, repository-relative; None when git is unusable.

    The release builds what a clone receives, so the check must see the same set of files: a
    document that exists only in a developer's ignored working tree ships nowhere.
    """
    try:
        out = subprocess.run(
            ['git', 'ls-files', '-z', '--'] + pathspecs,
            cwd=REPO, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
    except (OSError, subprocess.CalledProcessError):
        return None
    return [p for p in out.stdout.decode('utf-8', 'replace').split('\0') if p]


TRACKED = tracked([])                    # every tracked path, or None outside a git checkout
TRACKED_SET = set(TRACKED or [])


def tracked_dirs():
    """Every directory that contains a tracked file (so a link to a directory resolves)."""
    dirs = set()
    for path in TRACKED or []:
        parts = path.split('/')
        for i in range(1, len(parts)):
            dirs.add('/'.join(parts[:i]))
    return dirs


TRACKED_DIRS = tracked_dirs()


def exists(path):
    """Whether a resolved link target is part of the published tree (or present, outside git)."""
    if TRACKED is None:
        return os.path.exists(path)
    p = rel(path).replace(os.sep, '/')
    return p in TRACKED_SET or p in TRACKED_DIRS


def documents():
    """All git-tracked markdown files under docs/, index excluded, as repository-relative paths."""
    paths = TRACKED
    if paths is None:                    # not a checkout: fall back to the working tree
        paths = [rel(os.path.join(root, name))
                 for root, dirs, files in os.walk(DOCS) for name in files]
    return sorted(p.replace(os.sep, '/') for p in paths
                  if p.startswith('docs/') and p.endswith('.md')
                  and p.replace(os.sep, '/') != 'docs/index.md')


def links_in(path):
    """Yields (line_number, target) for the markdown links outside fenced code blocks."""
    try:
        lines = open(path, encoding='utf-8', errors='replace').read().splitlines()
    except FileNotFoundError:
        raise SystemExit('FAIL: %s is missing' % rel(path))
    fence = None
    for number, line in enumerate(lines, 1):
        match = FENCE.match(line)
        if match:
            marker = match.group(1)[0]
            if fence is None:
                fence = marker
                continue
            if marker == fence:
                fence = None
                continue
        if fence is not None:
            continue
        for target in LINK.findall(line):
            yield number, target.strip()


def target_path(source, target):
    """Resolves a markdown link target to a filesystem path, or None when it is not a local link."""
    if not target or target.startswith(('#', 'http://', 'https://', 'mailto:', 'ftp://')):
        return None
    target = target.split(' ')[0].strip('<>')            # drop a "Title" suffix
    target = target.split('#')[0]                        # drop a fragment
    if not target:
        return None
    return os.path.normpath(os.path.join(os.path.dirname(source), target))


def check_index():
    problems = []
    if not os.path.isfile(INDEX):
        return ['no docs/index.md, so the documentation tree has no entry point'], 0
    text = open(INDEX, encoding='utf-8', errors='replace').read()
    linked = set()
    for _, target in links_in(INDEX):
        path = target_path(INDEX, target)
        if path:
            linked.add(os.path.relpath(path, REPO).replace(os.sep, '/'))
    missing = [doc for doc in documents() if doc not in linked]
    for doc in missing:
        problems.append('%s is not linked from docs/index.md' % doc)
    return problems, len(documents()) - len(missing)


def check_links():
    problems = []
    checked = 0
    sources = [README, INDEX] + [os.path.join(REPO, doc) for doc in documents()]
    for source in sources:
        if not os.path.isfile(source):
            problems.append('%s is missing' % rel(source))
            continue
        for number, target in links_in(source):
            path = target_path(source, target)
            if path is None:
                continue
            checked += 1
            if not exists(path):
                problems.append('%s:%d links to a missing path: %s'
                                % (rel(source), number, target))
    return problems, checked


def check_readme():
    problems = []
    if not os.path.isfile(README):
        return ['no README.md at the repository root']
    readme_link = [t for _, t in links_in(README)
                   if (target_path(README, t) or '').endswith(os.path.join('docs', 'index.md'))]
    if not readme_link:
        problems.append('README.md carries no link to docs/index.md')
    return problems, len(readme_link)


def main():
    coverage, linked = check_index()
    resolution, checked = check_links()
    entry, entries = check_readme()
    problems = coverage + resolution + entry
    docs = len(documents())
    if problems:
        for problem in problems:
            print('FAIL: %s' % problem)
        print('DOCS FAILED: %d problem(s) across %d document(s)' % (len(problems), docs))
        return 1
    print('DOCS OK: index links %d/%d documents; %d relative links resolve; README entry present'
          % (linked, docs, checked))
    return 0


if __name__ == '__main__':
    sys.exit(main())
