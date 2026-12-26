# Supply chain: what a release contains, and how that is enforced

`scripts/supply-chain-check.py` is the machine-readable half of the release story: it answers
"what is in these jars, and can the same bytes be produced again?" with checks that fail the
build rather than paragraphs that describe an intention. It runs

- at the end of `scripts/release-check.sh` (the full tag gate), and
- alone as `scripts/release-check.sh --supply-chain-only`, which is the fast path a contributor
  uses while editing a dependency (about 40 s on a warm `~/.m2`, and it skips the JDK 17
  prerequisite that only the publication artifacts need).

## The four checks

| Check | What is verified | How it fails |
| --- | --- | --- |
| SBOM | `target/bom.json` is a CycloneDX document with at least one third-party component | absent, wrong `bomFormat`, or a BOM that lists only the project's own modules |
| Reproducible | two `clean package` builds of `weaver-girl-api` and of a shaded plugin jar agree byte for byte, and their entries carry the pinned release date | hashes differ, or entries are stamped with the build time |
| Wrapper | `.mvn/wrapper/maven-wrapper.properties` pins `distributionSha256Sum`, and the pin matches the distribution its `distributionUrl` names | no pin, or a pin belonging to a different archive |
| NOTICE | `NOTICE` names every non-`weaver-girl` artifact the SBOM lists | the file is absent, or a component is not named |

The gate always regenerates the BOM before it reads it: a BOM left over from an older pom is worse
than none, because every check below it would pass against a dependency set the repository no
longer has.

## Why the aggregate BOM, and why at `validate`

The CycloneDX plugin is bound at the **reactor root only** (`<inherited>false</inherited>`) with
`makeAggregateBom`, on the **`validate`** phase.

- Aggregate, not per module: the contract modules (`weaver-girl-api`, `weaver-girl-weave`,
  `weaver-girl-core`, `weaver-girl-testkit`, the bridges) declare their dependencies `provided`,
  because the agent ships them. A per-module BOM of those modules lists **zero** components.
  Measured: `weaver-girl-api` alone → 0 components; the reactor → 176 components, 12 of them
  third-party.
- Root only: without `<inherited>false</inherited>` every family aggregator and every leaf jar
  wrote its own partial BOM into its own `target/` (measured: `weaver-girl-plugins-http/target/
  bom.json` with 2 components), and nothing told the reader which one was the inventory.
- `validate`, not `package`: the aggregate goal only sees the modules of the *current* reactor
  session. Bound to `package`, a partial reactor such as `./mvnw -pl weaver-girl-api -am package`
  wrote a BOM with two components — exactly the command a contributor runs while editing the API.
  At `validate` the whole reactor is walked without compiling anything (about 5 s over 168
  modules), so the gate's own partial-reactor builds cannot truncate the inventory.

## Reproducibility: what `project.build.outputTimestamp` does and does not buy

`pom.xml` sets

```xml
<project.build.outputTimestamp>2026-12-26T00:00:00Z</project.build.outputTimestamp>
```

and both jar entries and the shaded plugin jars are stamped with that date (`unzip -l` shows
`2026-12-26 00:00` for every entry). The measured hashes for two consecutive `clean package`
runs:

```
weaver-girl-api-1.1.0.jar                    7cbd1bce3836ac8c42a7d106f4139cc7decbbdc5677147f0d6193e79e8aac365
weaver-girl-plugin-hikari-1.1.0.jar (shaded)  3c96ecf5dd9718dd1b68a228f366df2b95d20aeb4fbe273318c3ad623cfb4924
```

Two facts worth knowing, both measured rather than assumed:

1. **The jar can be reproducible without the property.** `maven-jar-plugin` normalises entry
   timestamps to 1980 on its own, so removing the property still hash-matched across two builds
   here. The property's real contribution is a *meaningful* release date instead of 1980 or "now";
   that is why the gate checks the stamp *and* the hashes, since either alone is vacuous.
2. **The stamp is a statement about a commit, not about this machine.** Two builds of the same
   tree agree; two builds of different trees do not, so the gate compares builds it made itself
   rather than a hash stored in the repository.

## What is not covered yet

- **Build provenance / attestations (SLSA).** The release publishes signed jars and a checksum,
  but nothing attests "this artifact was built from this commit by this workflow". GitHub's
  `attest-build-provenance` action can add that without new credentials; it is not wired yet.
- **A vulnerability scan.** The SBOM is the prerequisite for one (Grype/Trivy/`osv-scanner`
  against `target/bom.json`), but no scan runs in CI. Inventories make audits possible; they do
  not perform them.
- **The Docker image's chain.** `container.yml` builds and publishes the image; it does not carry
  the SBOM or the NOTICE into it.

## The wrapper pin

`distributionSha256Sum=2de8fb0e…b2bd935d` in `.mvn/wrapper/maven-wrapper.properties` is the
SHA-256 of `apache-maven-3.10.3-bin.zip` (cross-recorded in `.mvn/wrapper/checksums.json`, which
the gate compares against). Both directions were proven on this machine:

```
# cache miss, correct pin → the wrapper downloads, verifies, and bootstraps
MAVEN_USER_HOME=/tmp/mvn-bootstrap-test ./mvnw -v   → Apache Maven 3.10.3 …, exit 0

# wrong pin → the wrapper refuses to run the distribution
distributionSha256Sum=0000…0 ./mvnw -v
  → Error: Failed to validate Maven distribution SHA-256, … exit 1
```

A pin is only checked on a cache miss, which is why the gate also cross-checks the pin against
`checksums.json`: a hash that silently belongs to another Maven build would otherwise go unnoticed
on any machine with a warm `~/.m2/wrapper`.

## NOTICE

`NOTICE` lists third-party components grouped by project, with the versions and licences the SBOM
records, and is cross-checked against the SBOM by artifact name — so adding a dependency without
updating `NOTICE` fails the gate. Test-only and build-only dependencies are not redistributed and
are not listed. The file also travels inside the distribution archive, next to `LICENSE`
(`weaver-girl-agent/src/assembly/dist.xml`), so a downloader has the attribution without the
source tree.
