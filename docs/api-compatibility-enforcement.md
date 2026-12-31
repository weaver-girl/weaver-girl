# API compatibility enforcement

The compatibility promise in [`versioning-and-compatibility.md`](versioning-and-compatibility.md)
used to be words only. This document records the mechanism that now makes it executable, what it
covers, how to do a deliberate MAJOR bump, and what it still does not catch.

## What runs

`japicmp-maven-plugin:0.28.0` compares each **contract module** against the last published release
and fails the build (`verify` phase) on any **binary-incompatible** or **source-incompatible**
change. It is declared once in the root pom (so every module shares the flags) with
`skip=true`, and re-enabled in exactly these modules:

| Module | Why it is a contract |
| --- | --- |
| `weaver-girl-api` | the plugin SDK — everything a third-party plugin compiles against |
| `weaver-girl-annotation` | the `@WeaveClass` annotation surface |
| `weaver-girl-annotation-runtime` | the annotation-driven interception surface |

Every other module (engine, bridges, 126 plugins, runtime capabilities, agent, sample) is
`skip=true`: the versioning policy explicitly makes `weaver-girl-core` internals non-contract, so a
refactor there must stay free. A new plugin module therefore never inherits the check.

`weaver-girl-annotation-runtime` additionally **restricts the diff to its exported annotation
packages** (`com.github.cc11001100.weavergirl.annotation` and `.annotation.runtime`). In `v1.0.0` the
loader and scanner classes lived under `core.plugin` / `core.scanner`; commit `a86fb1dd` moved them
to `annotation.runtime.*` to remove a JPMS split package. `core.*` is non-contract, so that move is
not a public break, and the include filter stops japicmp from reporting the old `core.*` classes as
removed. Without it the gate flags a legitimate internal refactor.

The check runs in these jobs, all of which reach `verify`:

- `ci.yml` → **Quality Gate** (`./mvnw -B -Pquality-gate verify`)
- `release-gate.yml` → `scripts/release-check.sh` (runs the same quality-gated build)
- `release.yml` → the `github-release` job's `-Prelease clean verify` (japicmp is not in its skip
  list, so a breaking change blocks a release even though tests are skipped there)

`mvn test` does **not** run it (the goal is bound to `verify`), so the inner loop stays fast.

## The baseline

| Property (root pom) | Value now | Meaning |
| --- | --- | --- |
| `api.baseline.version` | `v1.1.0` | the release every contract module is compared against |
| `api.baseline.groupId` | `com.github.weaver-girl.weaver-girl` | the JitPack group id (Central is not live yet) |

The baseline artifact is resolved from JitPack (`<repositories>` in the root pom), because Maven
Central publishing is still blocked on `CENTRAL_*` secrets. Each contract module declares its own
`<oldVersion>` (the artifact id differs), pulling the group id and version from those two
properties. A cold CI runner fetches the jar from JitPack on the first run; it is cached in `~/.m2`
afterwards. If JitPack is unreachable the build fails to resolve the old version — that is treated
as a missing-baseline skip (`ignoreMissingOldVersion`), so a network hiccup does not turn into a
false incompatibility.

**When Maven Central goes live**, switch in one place:

```xml
<api.baseline.groupId>io.github.cc11001100</api.baseline.groupId>
```

and drop the `<repository id="jitpack">` block. The baseline jar then resolves from Central like
any other release.

## Moving the baseline

The baseline is "the last release". Each time a release ships, move it as part of the release:

1. In `RELEASE_PROCEDURE.md`, before tagging `vX.Y.Z`, set `api.baseline.version` to the **previous**
   release (`v<previous>`), so the new tag is checked against it. (This is what the 1.0.1 release
   will do: `v1.1.0` is compared against `v1.0.0`, `v1.2.0` against `v1.1.0`.)
2. After the release is public, the next development cycle can point the baseline at the release
   just cut, so unreleased work is checked against the newest shipped contract.

Keeping the baseline one release behind means a *patch/minor* cannot accidentally break a
consumer, which is the whole point.

## A deliberate MAJOR bump

A binary/source-incompatible change is a MAJOR change by the policy. When you mean it:

1. Bump the project to a new MAJOR (`2.0.0`) and bump `WeaverPlugin.API_VERSION` so old plugins fail
   closed at load (`PluginCompatibilityChecker`).
2. Update `<api.baseline.version>` to the last `1.x` release **and** add the change to `CHANGELOG.md`
   with a migration note.
3. The gate still compares `2.0.0` against `1.x`, so you must relax it for that release only — the
   intended way is to note the break in the release and, if the job must pass, run the release build
   with `-Djapicmp.skip=true` after the CHANGELOG and migration guide are written. Do not silently
   skip it in a minor/patch: that is exactly the change the gate exists to stop.

The same override is the emergency valve before a release: `-Djapicmp.skip=true` turns the check off
for one build; it is *not* wired into any default profile.

## What it catches, and what it does not

Catches (verified on this tree):

- **removing a public type or member** — e.g. deleting
  `MetricRegistry.WINDOW_1HOUR` fails with `WINDOW_1HOUR:FIELD_REMOVED`; deleting a whole class
  fails with `CLASS_REMOVED` and `METHOD_REMOVED`;
- changing a member's signature, static→instance, access narrowing, changing a class's
  superclass/interfaces, and source-incompatible changes (return type, exceptions, generics).

Does **not** catch (by design or limitation):

- **behaviour changes** with an unchanged signature — a method that now throws where it did not, or
  returns a different value. japicmp is a structural diff; behavioural compatibility stays a test
  concern.
- **`final`-modifier changes**: adding `final` to a class or method is only rejected on request; the
  plugin's default treats it as a "possible" change, and this tree's configuration reports it as
  compatible. If you rely on subclassing a type, pin it with a test.
- **module descriptor drift**: the `module-info.java` exports and `requires` are not diffed. The
  `weaver-girl-api` descriptor currently declares only `java.base` while its public signatures use
  `java.instrument` and `jdk.httpserver`; that is a known gap to fix separately, not a baseline
  concern.
- **the plugin `META-INF/weaver-girl-plugin.properties` contract** (`apiVersion`,
  `minimumAgentVersion`) — enforced at plugin *load* time by `PluginCompatibilityChecker`, not here.

## Verifying the gate itself

To prove the gate still works after a tool upgrade, temporarily delete an unused public constant
and run the api module; it must fail. For example, deleting `MetricRegistry.WINDOW_1HOUR` must
produce:

```
com.github.cc11001100.weavergirl.api.metrics.MetricRegistry.WINDOW_1HOUR:FIELD_REMOVED
BUILD FAILURE
```

Restore it afterwards. This is the self-test the 2026-12-02 setup used.
