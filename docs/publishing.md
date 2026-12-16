# Publishing the artifacts

Three ways to make `io.github.cc11001100` artifacts resolvable were measured against this
repository on 2026-11-25. The short version: **Maven Central** is the destination, **JitPack**
is the bridge that exists today, and **a GitHub repository used as a Maven repository** is not
the free hosting it looks like.

Everything below is measured, not assumed. The measurements are reproducible with the commands
quoted.

## Maven Central — the destination

The build is already wired for it and nothing is missing except credentials. What stands in the
way today is not engineering:

| State | Evidence |
| --- | --- |
| `v1.0.0` GitHub Release published | six signed assets, `2026-11-24` |
| Central job ran | `skipped` — `CENTRAL_USERNAME` / `CENTRAL_TOKEN` are not set |
| Artifacts on Central | `https://repo1.maven.org/maven2/io/github/cc11001100/` → 404, and the Central search API returns `numFound: 0` |

The job is `maven-central` in `.github/workflows/release.yml`, gated on
`needs.preflight.outputs.has_central`, and it runs `./mvnw -Pquality-gate,release clean deploy`.
Nothing else has to be written. Set the four secrets described in
[`RELEASE_PROCEDURE.md`](../RELEASE_PROCEDURE.md) and re-cut the tag.

**Why it is the destination rather than the fallback:**

- It is the default. Every Java engineer, every IDE auto-import, every corporate mirror, every
  SCA tool reads it. Anything else needs a `<repository>` block in the consumer's POM.
- It is not a GitHub dependency for the consumer. The build already depends on GitHub for
  Actions; artifact resolution does not have to depend on it too.

**What it costs.** At 1.0 it means publishing the full reactor: 153 modules × (jar + sources +
javadoc + a `.asc` for each) ≈ 1,000 files per version. The measured uncompressed total for one
version, built locally, is **89 MB** (71 MB of jars, 17.8 MB of sources and javadocs). Central
absorbs that; that is what it is for. Note the javadoc jars: `maven-javadoc-plugin` is bound
globally with `failOnError=true`, so a javadoc regression in any of the 153 modules blocks the
whole Central deploy. The GitHub Release half is unaffected — it does not build javadocs per
module.

## JitPack — the bridge that works today

JitPack builds a repository from a git ref **on demand** and serves the result as Maven
coordinates, no account, no credentials, no upload step.

**Measured, end to end:**

```xml
<repository>
  <id>jitpack</id>
  <url>https://jitpack.io</url>
</repository>
```

```xml
<dependency>
  <groupId>com.github.weaver-girl.weaver-girl</groupId>
  <artifactId>weaver-girl-api</artifactId>
  <version>v1.0.0</version>     <!-- any tag or commit; main-SNAPSHOT follows main -->
</dependency>
```

- `v1.0.0` and `main` both report `BUILD SUCCESS` on JitPack, and
  `weaver-girl-api/v1.0.0/weaver-girl-api-v1.0.0.pom` returns 200.
- A clean probe project resolved `com.github.weaver-girl.weaver-girl:weaver-girl-api:v1.0.0`
  and its transitive dependencies, outside this repository's own classpath.
- The first attempt **failed in 25 s** on
  `Required Java version 11 is not met by current version: 1.8.0_292` — JitPack's default JDK.
  [`jitpack.yml`](../jitpack.yml) pins `openjdk17` and skips the verify-phase quality gate,
  which already runs in this repository's CI on every push. Verified locally: the exact
  install command from that file is `BUILD SUCCESS` in 2m13s across the whole reactor.

**What it changes for a consumer:** the group id. JitPack is `com.github.weaver-girl.weaver-girl`
and `com.github.weaver-girl` — **not** `io.github.cc11001100`. Two sets of coordinates for the
same artifact is a decision to make deliberately, not something to end up with by accident.

**Why it is not the destination:** JitPack is third-party infrastructure with no SLA, and a
build happens lazily on first request. Measured here: resolving a commit JitPack had never
built took **2m16s** from a cold local repository (most of it JitPack building the reactor),
against seconds once it is cached. The artifact is also built from a git ref rather than from
the signed release that passed this repository's gate. It is a good answer to "make it
resolvable today", not a place for a project's canonical coordinates.

### The trust difference, measured (2026-12-03)

Consumers of this agent should know exactly what they are trusting when they point a build at
JitPack rather than at the GitHub Release:

| Property | GitHub Release (signed) | JitPack |
| --- | --- | --- |
| Artifact signature | Detached GPG `.asc` per asset, verifies against `docs/release-signing-key.asc` (fingerprint `56EF998B96FA1B31`) | **none** — `.asc` returns 404; JitPack's own FAQ: *"Artifact signing is not yet available"* |
| Integrity file | SHA-256 per asset | **sha1 + md5 only** (`.sha256` / `.sha512` return 404) |
| Build source | this repository's `release` workflow, quality gate green, key held in Actions secrets | JitPack's own container, checked out at the tag/commit, `./mvnw … install` |
| Provenance | GitHub's per-asset `digest` field, plus a public build log and workflow run | public `build.log` per ref; no SLSA attestation (`gh attestation verify` → 404) |
| Freezing | tag and assets immutable once uploaded | public builds become immutable after 7 days; within that window a tag can be rebuilt |
| JDK | pinned by the workflow | pinned by `jitpack.yml` for `main`; the v1.0.0 tag predates it and rode JitPack's auto-detected JDK 17 |

What this means in practice: a JitPack jar is **byte-identical in class content** to the signed
release — verified by unpacking both and hashing all 3,906 class/resource files (`0` differing);
only `META-INF/MANIFEST.MF`, the embedded `pom.properties` and `module-info.class` differ, and
only in the version string (`1.0.0-SNAPSHOT` vs `1.0.0`). The **difference is in who vouches for
it**, not in what it does. So the security recommendation is:

- Production / CI that must prove provenance: pin to the **GitHub Release** artifacts and verify
  the `.asc` with the committed key. The JitPack coordinates are a convenience, not the trust root.
- Quick experiments: JitPack is fine, but the `sha1` alongside it is transport integrity, not
  authenticity — it proves nothing about who built the jar.
- Never treat the `main-SNAPSHOT` / commit-hash JitPack build as a release. It tracks the
  development line, which `SECURITY.md` explicitly does not support.

The remaining risk is upstream, not ours. To rebuild a tag, JitPack requires a GitHub **push
permission** on the repository (its FAQ: *"To delete a build you need to have git push permissions
to your git repository"*), and the requester must be signed in on JitPack. So the exposure is not
"anyone on the internet": it is anyone with push access to `weaver-girl/weaver-girl`, measured here
as the org members with that permission. That same set controls the tags that `release.yml`
signs, and the repository currently has no tag-protection ruleset and no required environment
gating the `GPG_PRIVATE_KEY` secrets (the only environment configured is `github-pages`). The
JitPack window is therefore a *one-hour-7-day version* of a weakness that already exists on the
signed path. Tightening tag protection and adding a protected environment for the release job is
the fix; it is written down here rather than solved here.

## A GitHub repository as a Maven repository

This is the option in the question, and it does not give what it appears to give. There are two
distinct things people mean by it:

### GitHub Packages (`maven.pkg.github.com`)

Publishing works, and it is well supported by Actions. **Consuming does not come for free.**
GitHub's documentation is explicit: *"You need an access token to publish, install, and delete
private, internal, and public packages."* For a public package that still means every consumer
needs a `settings.xml` with `GITHUB_TOKEN` or a PAT. Measured here:
`https://maven.pkg.github.com/weaver-girl/weaver-girl/` answers `401` to an anonymous request.

For an open-source hook base whose pitch is "add one jar", requiring a GitHub token before a
single dependency resolves is a worse first-contact experience than not publishing at all.

### A plain repository served as static files

The genuinely free version: deploy a Maven layout (`group/artifact/version/...`) to
`raw.githubusercontent.com` or GitHub Pages, and consumers add that URL as a `<repository>`.
`raw.githubusercontent.com` serves anonymously (measured: 200), so this does work.

It is a worse deal than JitPack and it is manual:

- **No lazy build.** Every version must be built, signed and uploaded by hand — ~1,000 files
  and ~89 MB per version — and no checksum or metadata is generated for you.
- **A ratchet on repository size.** GitHub Pages and repositories have size limits, and a
  repository grows permanently with every version. The 89 MB above is one version of 153
  modules; the cost compounds.
- **Same second coordinate space** as JitPack, with none of JitPack's automation.

It is only worth it if the artifacts must be served from infrastructure the project already
controls and JitPack's third-party dependency is unacceptable. That is not the case here.

## Is Central actually *necessary*? Measured 2026-12-16

Short answer: **no — every artifact consumers need is resolvable today, without Central.** Central
is the *destination* for discoverability and the default IDE/mirror path, not a prerequisite for
another build to use this project.

Evidence for each way an upstream build consumes this project:

| Consumer need | Covered today by | Measured |
| --- | --- | --- |
| Compile a product plugin against the API | JitPack `com.github.weaver-girl.weaver-girl:weaver-girl-api:v1.1.0` | a dedicated consumer POM (its own empty local repo, no parent) resolved the artifact + transitives and compiled a real `AbstractPlugin` subclass to `.class` |
| Take testkit into a downstream test build | same JitPack coordinates (`weaver-girl-testkit`) | already in use: `open-iast-java-agent` defaults to `com.github.weaver-girl.weaver-girl:v1.1.0` with a JitPack `<repository>`; it compiles offline from `~/.m2` (`mvn -o -pl iast-api compile` → success) |
| Run the agent at runtime | GitHub Release `weaver-girl-agent-1.1.0-dist.zip` (+ `.asc`, `.sha256`) | the signed release assets exist and verify against `docs/release-signing-key.asc`; `java-darwin` consumes the agent from the local `~/.m2` (`io.github.cc11001100:weaver-girl-agent:1.1.0`) installed from source |
| A whole reactor of ~153 modules | JitPack builds it on demand | `weaver-girl-api/core/agent` at `v1.1.0` all return 200 on JitPack |

So a downstream build has two working routes **today**: JitPack coordinates (no credentials, one
`<repository>` block, *different group id*) and the signed GitHub Release / a source `install` into
`~/.m2` (`io.github.cc11001100`). What Central buys:

- **The default coordinate.** `io.github.cc11001100:*` with no `<repository>` block. Every IDE
  auto-import, corporate mirror and SCA tool reads Central; anything else needs per-project wiring.
- **Stable, signed, non-lazy serving.** JitPack builds from a git ref on first request (measured
  cold resolve ~2m), serves no `.asc` and only sha1; Central serves from `repo1` with the `.asc`.
- **One group id instead of two.** Today the same artifact has two coordinate spellings, which is
  exactly the "decision made by accident" `docs/publishing.md` warns about at the top.

What Central is **not** required for: resolving the jar in a consumer build. That already works.

The publishing pipeline itself was re-measured this pass: `mvn -Prelease clean deploy
-Dgpg.skip=true` against a local `file://` repository produced the full Maven layout (454 jars,
151 `-sources`, 151 `-javadoc`, 164 poms, 62 MB) — the build side is complete; only the four
`CENTRAL_*`/GPG secrets in `RELEASE_PROCEDURE.md` are missing.

**Both gate failures are now fixed (2026-12-17).** `release.yml`'s `maven-central` job runs
`-Pquality-gate,release clean deploy`, and the quality gate had been red on `main` since
2026-12-04 — CI history on this repo was **92 failures / 8 successes** in the last 100 runs. A
gate that red-blocks every commit cannot vouch for a release. The two causes, both measured
locally, are now closed:

1. **`CallWeaver` aliased the jacoco probe slot.** It parked its temp value at
   `parameterSlots+2`, which is wrong for any method with a local of its own; on a
   coverage-instrumented class the trace-grade `CALL` family never reached a probe. Fixed by
   reading the real `maxLocals` in a prepass, as the sibling weavers already do.
2. **A wildcard retransform wove the instrumentation agents themselves.** `ClassMatcher.any()`
   reaches every loaded class, including Mockito's inline advice and the jacoco runtime; weaving
   one of them closes a cycle through `Object.equals`'s `$jacocoInit` and overflows the stack.
   Fixed by skipping `org.mockito.` / `org.jacoco.` on both screening paths.

Verified on a clean checkout: `mvn clean test -pl weaver-girl-core -am` with jacoco is now
**BUILD SUCCESS — 1601 tests, 0 failures, 0 stack overflows** (811 tests used to crash the fork).
`main`'s `Build & Test` and the JDK 8/11/17/21 compatibility matrix are green as of 2026-12-17.

**One gate remains red, and it is a coverage floor, not a defect.** The `quality-gate` job fails
on `weaver-girl-core` at instructions 0.79 / branches 0.64 against floors 0.80 / 0.70. That is a
backlog item that grew while `main`'s tests were crashing (coverage was never re-measured), not
something a bug fix closes. The Central job runs the same gate, so it cannot reach green until the
floor is met (new tests) or the still-in-flight taint code is exempted deliberately. Decide which
before the next tag; JitPack and the GitHub Release remain unaffected.

## Recommended sequence

0. **First time doing this?** [`publishing-to-central-tutorial.md`](publishing-to-central-tutorial.md)
   is the step-by-step walkthrough for the account side (namespace, token, secrets) and for
   proving the pipeline before a tag.
1. **Verify the Central namespace and set the four secrets.** This is the only remaining step
   for the destination; the workflow is already written and already skipped for exactly this
   reason. Re-cutting `v1.0.0` then publishes the real coordinates.
2. **Keep JitPack as the interim.** It is already working for any tag or commit, with no
   credentials, so a consumer can resolve the project today while Central waits on the
   namespace.
3. **Do not add GitHub Packages** — it would force a token on consumers and duplicate the
   coordinates a third time.
4. **Do not build a hand-maintained static repository** unless both Central and JitPack become
   unacceptable; per-version cost and repository size make it the worst of the three.

## If Central is unavailable for a while

JitPack already covers "resolvable now". Document the JitPack coordinates next to the Central
ones in the README's dependency section, clearly marked as the interim coordinates, so a reader
is never left guessing which group id to write.
