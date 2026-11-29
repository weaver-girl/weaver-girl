# Repository Layout Decision

Status: accepted and implemented, 2026-11-12.

## Context

The project is maintained under the `weaver-girl` GitHub organization. At the time of
this decision the site, the agent, the public API and all 126 built-in plugins shared
one repository. The site was live at `https://weaver-girl.github.io/weaver-girl/`, built
from `website/frontend` by `.github/workflows/pages.yml`. Two private repositories
created in September (`weaver-girl-website-frontend`, `weaver-girl-website-backend`)
were empty placeholders and were not part of any build.

## Decisions

### 1. The website is its own repository

The site is a static React + Vite application. It shares no sources, no build tooling and no release
cadence with the Java reactor. Keeping it in the reactor means every site change checks out and
builds next to a 126-module Maven project, and every contributor to the agent carries the site's
dependency tree.

New repository: `weaver-girl/weaver-girl.github.io` (public — GitHub Pages for an organization on
the free plan requires a public repository). Naming it `<org>.github.io` publishes it at the domain
root, `https://weaver-girl.github.io/`, instead of a `/<repo>/` subpath. The Pages workflow derives
`BASE_PATH` from the repository name, so either layout builds correctly.

The authoritative engineering documentation stays in this repository under `docs/`. The site's
`src/data/content.ts` is curated copy, not a second source of truth; anything it quotes must come
from `docs/`.

### 2. Built-in plugins stay in this repository

The runtime is already modular: each plugin is a separate jar discovered through `ServiceLoader` and
loaded from the agent's `plugins/` directory. Splitting the build as well would buy nothing and cost
a lot — 126 repositories, 126 CI pipelines, and a version skew problem across artifacts that are
released together and tested together by `weaver-girl-plugins-tests`. Elastic APM and
OpenTelemetry Java Agent, the closest projects, keep their built-in plugins in-tree for the same
reason.

### 3. Third-party plugins get a template repository

The plugin developer guide describes the required files but there is no starting point to copy.
`weaver-girl/weaver-girl-plugin-template` is a standalone Maven project (not a reactor module) that
compiles against `weaver-girl-api` as `provided`, registers through `META-INF/services`, carries the
`weaver-girl-plugin.properties` contract metadata, and includes a `weaver-girl-testkit` test plus a
runnable target for an agent attach. It is marked as a GitHub template repository.

### 4. User-facing examples wait for the first release

`weaver-girl-sample` stays in-tree: it is an integration test of the current reactor and must track
unreleased code. A separate `weaver-girl-examples` repository should only appear after `1.0.0` is on
Maven Central, because its value is that it depends on *released* artifacts and proves the user
experience rather than the build. One repository with one folder per scenario (servlet + JDBC,
Dubbo, Spring Boot, Kafka) is preferable to a repository per plugin.

### 5. Compatibility testing stays in this repository (2026-11-29)

A multi-vendor / multi-version compatibility run needs three things: the **agent jar**, the
**sample app**, and the **exact tree** that produced both. All three live here. A separate
`weaver-girl-compatibility` repository would have to check out and build this repository on every
run — a submodule or a pinned SHA — to test the artifact a given commit produces. That adds a
version-pinning layer and a second place to keep the JDK matrix in sync, for **no isolation
benefit**: the jobs are already isolated by workflow, and GitHub Actions does not run them
together unless a job `needs` another.

What is actually worth separating is **cadence**, not **location**, and that is a workflow
property (`on: schedule`), not a repository one. So:

- `scripts/vendor-matrix.sh` + `scripts/cross-jdk-smoke.sh` discover and run every JDK on a machine.
- `agent-smoke.yml` runs a fast Temurin matrix on every push/PR (Zulu 8, Corretto 17/21 rows added).
- `vendor-matrix.yml` runs the wide matrix (Zulu 8, Corretto 11/17/21) **daily and on demand**, not
  as a merge gate, so a vendor regression is visible within a day without slowing every PR.

The one condition that would flip this: if compatibility testing ever needed to run against
**released** artifacts (consumer-side verification, like the examples repository in decision 4),
that belongs in a repository whose value is proving the published jar — the same reason a separate
`weaver-girl-examples` is deferred until `1.0.0` is on Central. Until then, in-tree.

## Migration (done 2026-11-12)

1. Created `weaver-girl/weaver-girl.github.io` (public) and pushed the extracted history, all 13
   website commits preserved. Pages builds with GitHub Actions and serves the domain root.
2. Verified the root URL and every route (`/quick-start`, `/cases`, `/plugins`, `/architecture`,
   `/docs`), including the hashed JS asset.
3. Removed `website/` from this repository. `.github/workflows/pages.yml` now only publishes a
   redirect from the old `/weaver-girl/` project-site path to `https://weaver-girl.github.io/`,
   preserving the route; `site-redirect/index.html` is the redirect page. Remove both after one
   release.
4. Created `weaver-girl/weaver-girl-plugin-template` (public) and marked it as a GitHub template
   repository.
5. The two September placeholders (`weaver-girl-website-frontend`, `weaver-girl-website-backend`)
   were archived. Deleting them needs the `delete_repo` token scope:
   `gh auth refresh -h github.com -s delete_repo`, then `gh repo delete <name> --yes`.

## Consequences

- Site changes no longer trigger the Java CI, and Java changes no longer trigger a site deploy.
- The site and the docs can drift; the decision above makes `docs/` authoritative and the site
  curated.
- Third-party plugins start from a working build instead of a prose checklist.
- Built-in plugins keep one version and one test matrix.
