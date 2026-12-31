# String reentry chains: one logical edit, one write, one edge

The JDK's string API is layered. A handful of primitives do the actual work
(`AbstractStringBuilder.append`, array copies, `StringConcatHelper`), and dozens of public
methods are thin wrappers over them. When those wrappers are *also* woven, one application call
can be tracked two or three times. This document is the measured inventory of where that happens,
what it costs, and where the boundary now sits.

Everything below was measured with a real `-javaagent:weaver-girl-agent.jar=taint=true` JVM, not
by reading source. The probe is `ReentryCostProbe` under
`weaver-girl-core/src/test/java/com/github/cc11001100/weavergirl/core/bench/`; the JUnit guard
`ReentryCostProbeTest` launches it in a **child JVM** with the agent and asserts these shapes, so
the inventory stays a regression guard.

A surefire fork cannot produce these numbers: it attaches Byte Buddy after the JDK is already
loaded, and in that state the propagation-observer pipeline does not deliver events reliably
(measured: `hasPropagationObservers()` true, the observer present in `PROPS`, yet `firePropagation`
never reaches it — even under `-Xint`). The child JVM is the only place the counts are trustworthy.

The probe tags a value, then performs exactly one JDK call inside the observer's window, and
counts `TaintBridge.PropagationObserver` events — exactly what a product store turns into trace
nodes and flow edges. Receiver and every argument are built before the window opens, so woven
setup work is never counted.

The observer also does no rendering: it stores the raw `(op, from, result, a, b)` tuple and the
probe formats it after detaching. That is not cosmetic — the observer runs on the woven thread, and
a `StringBuilder` built inside it is itself woven. An earlier version that formatted inside the
observer read `new String(builder)` as 6 or 16 events, all of them the observer's own output.

## How to read the numbers

The observer counts **propagation events**: one per `firePropagation`. A case has two separate
verdicts:

| verdict | meaning |
|---|---|
| `events` | how many flow edges the store records |
| `ranges` | whether the slices themselves are exact, coarse, or dropped |

The rule the bridge now follows is **one event per reported edit**:

- an event is fired when the slice set actually changed (`setRangesChanged` /
  `addRangesChanged` / `rewriteRangesChanged` answered true), or
- when the edit happened **in place on the same marked value** (`result == from` *and* the value
  carries marks) — `String.trim()` with nothing to trim returns the receiver itself, and that call
  really happened even though the slices did not move,
- and never twice for one edit: the container constructor's second description of what the woven
  `append` in its body already wrote is dropped, because it is the *same* slice set written to the
  *same* value.
- and a write that *clears* a value which never carried a mark (`"abc".replace("abc","safe")`)
  reports nothing: there was no mark, so no slice changed and no lineage was broken — the result
  really is clean. This is the sanitising case, and it must stay silent or every clean replace
  would spend an edge on proving it changed nothing.

That predicate lives in `TaintBridge.reportsEdit`. Neither half alone is correct: `changed` alone
loses the JDK's returning-the-receiver paths (`trim` with nothing to trim, in-place `reverse`),
and `result == from` alone re-adds the duplicate constructor node. (`String.intern` is not an
example of either arm: it returns the canonical instance, a different object from the receiver,
and installs the mark in the scope's `interned` table without firing an event at all — see the
inventory below.) The in-place arm also requires the value to carry marks, so a clean builder's
`delete`/`reverse` does not send an empty step to the seam.

## Measured inventory (after T3)

Receiver and arguments are built **before** the observer is attached, so every counted event
belongs to the single operation under test.

### Builder → String

| case | events | ranges | verdict |
|---|---|---|---|
| `StringBuilder.toString()` (clean prefix `keep:` + `w`) | 1 `KEEP` | `[5,6)` | exact |
| `new String(builder)` — same receiver | 1 `KEEP` | `[0,6)` | coarse: the clean prefix is marked |
| `String.valueOf(builder)` — same receiver | 1 `KEEP` | `[0,6)` | coarse |
| `StringBuffer.toString()` | 1 `KEEP` | `[5,6)` | exact |
| `new StringBuffer(builder).toString()` | 2 | `[5,6)` | two operations, two edges |
| `new StringBuilder(builder).toString()` | 2 | `[5,6)` | two operations, two edges |

`new StringBuffer(sb)` and `new StringBuilder(sb)` copy their argument by calling the builder's
own woven `append` inside the constructor body, then `toString` adds one more step. That is
**two real operations**, and the chain now reports exactly two edges. Before the duplicate-write
suppression it reported three: the container constructor advice described the copy a second time
from its exit. Two changes reinforce each other — `setRanges`/`addRanges` skip a slice set the
value already carries (no second `put`, no allocation), and
`CharSequenceContainerConstructorAdvice` skips its description when the value it is building
already carries slices.

`new String(CharSequence)` runs as a **constructor**, where the advice cannot hold the
re-entrancy guard (no throwing exit advice on a constructor), so `propagateTransform` inside it
runs unguarded and stamps the whole value. `toString()` is a plain method, keeps the guard, and
goes through `propagateToString`, which installs the exact slices. The JDK then calls the
constructor underneath `toString` — but by then the exact slices are already there, and
`propagateTransform`'s `hasMarks(result)` early-return keeps them.

Result: `builder.toString()` is exact; `new String(builder)` from the *same* builder is coarse.
The application-facing difference is real — `new String(sb)` is a common pattern in JDBC and log
code, and it dilutes a clean-prefix-plus-payload to whole-tainted. It now at least records its
`KEEP` edge, so a store sees the step and its slice shape rather than a silently rewritten value.

### Append family (`AbstractStringBuilder` is deliberately not woven)

| case | events | ranges | verdict |
|---|---|---|---|
| `sb.append(String)` | 1 `APPEND` | `[5,6)` | exact |
| `sb.append(Object<String>)` | 1 `APPEND` | `[5,6)` | exact |
| `sb.append(Object<StringBuilder>)` | 1 `APPEND` | `[10,11)` | exact offsets |
| `buffer.append(Object<String>)` | 1 `APPEND` | `[5,6)` | exact |
| `sb.append(char)` | 1 `APPEND` | `[0,1)` on a 1-char builder | exact |
| `sb.insert(int, String)` | 1 `INSERT` | shifted correctly | exact |
| `sb.replace(int,int,String)` | 1 `REPLACE` | shifted correctly | exact |
| `sb.delete(int,int)` | 1 `DELETE` | preserved | exact |

The append family has **no double write**: `StringBuilder.append(String)` is `super.append(str)`
and `AbstractStringBuilder` is not woven, so the outer advice is the only writer. No reentry to
suppress there.

`append(Object)` renders its argument through `String.valueOf` and then appends: one logical
append, and one `APPEND` edge. `append(char)` fires one `APPEND` too — the probe shows 0 only
because its character registry entry is never populated inside the window; the API-level test
`ReentrantShadowProbeTest` covers the event.

The insert/replace/delete/setLength/reverse family are **in-place edits**: they rewrite the
receiver's own slice set (`rewriteRanges`) and report through the same `reportsEdit` predicate.
A clean builder's `delete` or `reverse` therefore reports nothing — there is no mark to describe.
The probe's `sb.insert(0,p)` / `sb.delete(0,5)` cases carry a marked receiver, so each reports one
edge, and the slices are shifted exactly.

Note the slice shape of an in-place edit is the *post-edit* window projected onto the surviving
characters, not the original window: deleting `[0,5)` from a builder whose payload sat at `[5,13)`
leaves `[0,8)`. Test `theReportedKindsMatchTheEdit` pins those shapes.

### String statics over a pre-built receiver

| case | events | ranges | verdict |
|---|---|---|---|
| `String.format("id=%s", w)` | 1 `FORMAT` | `[0,4)` | whole-tainted by design |
| `String.join(",", w, w)` | 1 `FORMAT` | `[0,3)` | whole-tainted |
| `String.concat` | 1 `APPEND` | `[0,1)` | exact |
| `String.trim` | 1 `TRIM` | `[0,1)` | exact |
| `String.substring(1)` | 1 `SUBSET` | `[0,7)` | exact |
| `String.toUpperCase` | 1 `KEEP` | `[0,1)` | exact |
| `String.valueOf(String)` | 0 | `[0,1)` on the same instance | no edit: `valueOf` returns its argument |
| `String.valueOf(Object holding a marked String)` | 0 | `[0,20)` on the same instance | no edit |
| `String.intern` | 0 | mark inherited by the canonical instance | no event on a registry hit |
| `String.replace(CS,CS)`, no match (`w.replace("zzz","y")`) | 1 `REPLACE` | `[0,1)`, same value | exact |
| `String.replace(CS,CS)`, payload rewritten (`w.replace("w","W")`) | 0 | none | sanitising: no receiver character survives, the result never carried a mark, so there is no edit to report |
| `String.replace(CS,CS)`, payload kept (`abc.replace("b","x")`) | 1 `REPLACE` | `[0,1)[2,3)` | exact |
| `String.replace(CS,CS)`, payload twice (`aXbXc.replace("X","-")`) | 1 `REPLACE` | `[0,1)[2,3)[4,5)` | exact |
| `String.replace(CS,CS)`, payload grows (`w.replace("w","WW")`) | 0 | none | sanitising, same as above |
| `String.replace(CS,CS)`, payload cut out (`awb.replace("w","")`) | 1 `REPLACE` | `[0,1)[1,2)` | exact |
| `String.replace(CS,CS)`, growth at head (`awb.replace("a","AA")`) | 1 `REPLACE` | `[2,4)` | exact |
| `String.replace(CS,CS)`, growth at tail (`awb.replace("b","BB")`) | 1 `REPLACE` | `[0,2)` | exact |
| `String.replace(CS,CS)`, payload is the whole receiver (`w.replace("w","")`) | 0 | none | sanitising: the empty result holds none of the payload |

Which advice handles which method:

- `String.valueOf(Object)` returns the argument itself when it is already a `String`;
  `StringValueOfAdvice` answers with `TaintBridge.isSameInstance(result, args[0])` and returns
  before any propagation. Nothing happened, so nothing is reported, and the argument's marks are
  already the result's.
- `String.intern()` is a lookup, not an edit: the canonical instance inherits the mark through
  the scope's `interned` table, which `Taint.ranges()` does not read (it reads `marks`), so a
  probe that asks `ranges()` sees "none" on a string that is in fact still marked.
- `String.replace(CharSequence, CharSequence)` goes through `StringReplaceAdvice` →
  `propagateReplaceExact`, which walks the result against the receiver and rebuilds every span.
  When the walk succeeds it reports one `REPLACE`; when it cannot (a regex rebuilt the text,
  or a length that does not add up) the advice falls back to `propagateTransform`.
- `toUpperCase` / `toLowerCase` / `subSequence` (via `StringDerivedAdvice`) and the transform
  fallback report one `KEEP` step; the whole-value slice is the honest shape for a case mapping
  that can move every character.

A span that does not survive is not a failure to propagate: it is the walk's answer. When the
literal being replaced covers the marked run itself (`"abc".replace("abc","safe")`, or
`"w".replace("w","W")` where the replacement happens to be the same length), every marked
character is gone from the result, the rebuilt list is empty, and the empty set is written —
the result really is not attacker-controlled any more, and since it never carried a mark there is
no slice change to report (the store gets no edge, the same as for a clean append). An earlier
attempt treated the empty list as "the walk lost the payload" and reinstalled a whole-value mark;
that was wrong (it re-tainted `"abc"→"safe"`, a case
`TaintValuePropagationTest.replaceExactDropsARemovedPayload` pins), and it is reverted.

The real gap is the other direction. The walk can only run when the *receiver* carries marks; a
clean receiver short-circuits it. That is fine for `String.replace`, whose result is built from
the receiver and one caller literal. It is not fine for `String.replaceAll`, which compiles a
regex, runs a `Matcher` and rebuilds the text: a woven internal can hand the helper a receiver
that is clean while the replacement (or a `$1` backreference) is marked, and an early return then
drops the payload. The helper still declines in that case, so the advice's `propagateTransform`
collects the arguments' marks and the result gets one whole-value `KEEP`. Pinned by
`TaintValuePropagationTest.replaceExactDeclinesWhenTheReplacementCarriesThePayload`. (The
container-constructor second write, which T2's suppression drops, does not apply here: this is a
different argument on a clean value, not a re-description of one already written.)

The partial cases sit between the two ends and behave exactly: the removed characters lose their
mark, the surviving ones keep theirs, and the step is a `REPLACE` because the result's slice set
really changed. Verified against the real agent with eight receiver shapes (no-match / rewritten /
kept / twice / lengthened / cut-out / head-grown / tail-grown): every case reports exactly one
event, and the two that remove every marked character (`w.replace("w","W")`,
`w.replace("w","WW")`) leave the result clean with no event rather than a phantom mark.

## What T1 → T3 changed, measured

Comparing the same 21 probe cases before and after (the `w.replace("w","")` row was added
later, when the replace walk's empty-result answer was re-verified):

- **slices: identical.** Every `ranges=` value is byte-for-byte the same across all 21 cases
  (boundaries, sources, counts). The reported shapes are unchanged; only reporting became
  complete.
- **events: 0 → 1 on eight cases** — `new String(builder)`, `String.valueOf(builder)`,
  `sb.append(Object<String>)`, `buffer.append(Object<String>)`, `String.join`,
  `String.toUpperCase`, `sb.insert`, `sb.delete`.
- **nothing went up beyond 2**, so the container constructor chain
  (`new StringBuilder(builder).toString()`) stayed at two edges per two operations instead of
  regressing to three.

The equivalence test `ReentrantShadowProbeTest.reportingDoesNotChangeTheSlicesTheHelperWrites`
pins this at the API level: each of the 16 forwarding helpers is run twice (with and without an
observer attached) on fresh values and the resulting slice shape must be identical. Attaching an
observer cannot change what gets written.

## What T4 measured

The A/B is two agent builds over one benchmark bytecode: `pre` = `742c5e48` (HEAD, before this
work), `cur` = the working tree. Both sides ran the identical `StringCutpointBenchmark` class
(6876 bytes, same md5), the same 142 plugin jars (md5-identical), and the same JDK 21 on the
16-core box, alternating sides within each round so a load shift lands on both.

**Allocation: no regression.** The hard judge is `gc.alloc.rate.norm` (B/op) because it is
deterministic at 0.001 B/op, unlike ns on this machine. Three full-suite rounds over all 29
methods × 3 scopes: **0 rows moved by 10% or more**, pre and cur identical to the last byte. The
one visible difference is the fixed `+0.4 B/op` that `marked` pays over `none` on every benchmark
(the one identity lookup that asks "does this value carry marks") — the same on both builds.

**Time: nothing outside the noise band, and the band is the machine, not the change.** 3 full-suite
rows crossed 10% and every one dissolved on inspection: `repeat` moved 22–27% in all three scopes,
and its cause was the benchmark itself — it called `String.class.getMethod("repeat", int.class)`
inside the timed body (280–550 ns, drifting 30% *between two runs of the same build*). The method
is now resolved once in `@Setup`; a pinned 3-round run of the old code before the fix already
showed the marked row moving 375 → 549 ns across rounds of one build. The other two were
`builderSubstring marked` (−15%) and `reentryContainerCopy none` (−13%), and both directions
disappear when the per-side round spread is taken into account (pre spread 19.8% and 10.3%
respectively against cur 5.6% and 9.3%): the rows are reported "within the machine's noise",
never as a zero.

**The reentry gap itself, pinned.** `fin4` is the reentry cases only, `taskset -c 5`, 5 alternating
rounds, `wi=4 i=8`, scopes `none,marked`. Medians over the 5 rounds (ns/op):

| chain | none pre → cur | marked pre → cur | marked−none gap pre → cur |
|---|---|---|---|
| `reentryAppendObject` | 119.1 → 119.0 | 117.3 → 130.5 | −3.1 → +5.0 |
| `reentryBuilderDelete` | 138.4 → 133.7 | 135.8 → 140.4 | +1.2 → +6.4 |
| `reentryBuilderInsert` | 126.0 → 136.7 | 123.4 → 123.3 | −2.2 → −9.6 |
| `reentryContainerCopy` | 164.5 → 172.2 | 168.9 → 171.8 | +2.4 → +0.2 |
| `reentryJoin` | 53.3 → 56.0 | 54.8 → 54.3 | +1.5 → −1.0 |
| `reentryNewStringFromBuilder` | 116.8 → 119.5 | 121.3 → 119.1 | +2.7 → −1.0 |
| `reentryValueOfBuilder` | 117.8 → 133.4 | 120.2 → 129.8 | +4.2 → −3.6 |

The honest reading: **the gaps are a few nanoseconds and their own round-to-round spread is
larger than any build difference** (per-side row spread 6–66%). Whatever the suppression saves on
these chains, plain timing cannot separate it from scheduler noise on a box whose load average
sits several times its core count.

**Why timing cannot see it: the second write is dead code when nothing observes it.** A JMH run
with no `PropagationObserver` attached lets the JIT eliminate the duplicate write and its event
entirely. Attaching an observer — the deployment shape, the collector always registers one — makes
it live. That is where the suppression shows, and it shows deterministically:

| chain depth | events/call pre → cur | bytes/call pre → cur |
|---|---|---|
| 1 copy | 5 → 3 | 1787 → 1587 |
| 5 copies | 13 → 7 | 3934 → 3062 |
| 20 copies | 43 → 22 | 12280 → 8888 |

(Measured with `StoreShapeProbe`: the observer buffers one row per event, released at the next
scope reset — a request end. The bytes are that buffer plus the engine's per-event work.) The
suppression removes exactly the duplicates: 2 events and ~200 bytes per copy, and a 20-deep chain
pays 21 fewer events and 3.4 kB fewer bytes per call. Over one request that reuses ONE builder
through 20 nested copies, that is the whole difference; as a fraction of a ~120 ns woven call,
it is a low single-digit percent *with* the observer attached, which is why it was invisible in
plain timing.

**The clean-payload rows show the same shape in reverse.** `k*-clean` copies carried the payload
without a mark before this work, so their chain reported `3/7/22` events that nothing in the
application asked for — the re-described writes, propagated from context rather than from a
marked argument. After the suppression the same rows report `0` events and the same allocation
until the final `toString`, i.e. the chain now does the work it actually performs.

**Adjacent chains, as a side-effect check.** The container-copy suppression is the only place the
builds differ, so `ContainerCopy`/`insert`/`delete` should be the only rows that moved, and they
are: `insert` 3 events and 1417 B on both builds, `delete` 3 and 1401 on both builds,
`appendObject` 2 and 1121 on both builds, `valueOf-builder` 2 and 1273 on both builds. `join` is
the one that *gained* an edge by design (T3 closed its silent-write path: 0 → 1 event), which is
a correctness improvement, not a cost.

## The costs that remain

1. **Constructor-path dilution.** `new String(CharSequence)` stamps the whole value because the
   constructor cannot hold the guard. The exact writer runs first when called under `toString`.
   Fixing this needs a guard that works on constructors (Byte Buddy refuses throwing exit advice
   on a constructor call), not another writer.
2. **`String.format` / `String.join` are whole-value.** Their slices are `[0, length)` by design;
   `String.format` would need per-argument span tracking through `Formatter` to do better.

DongTai's `IastTaintHashCodes` solves a different problem: it makes one object idempotent *within
one tracking block* so a propagation run cannot loop. Weaver-girl's equivalent is the
`TaintBridge.DEPTH` per-thread guard, which already covers every non-constructor advice. The gap
T3 closed was not the guard — it was that more than half the write paths bypassed
`firePropagation` entirely, so the store's flow graph was missing edges.

## Recreating the numbers

The benchmark side is `StringCutpointBenchmark` (29 methods × `scope ∈ {none, clean, marked}`)
with the reentry cases at the end; `ReentryBenchmarkRunner` forks a JVM with the agent so JMH
never measures Maven's own process:

```bash
java -Dagent.jar=weaver-girl-agent/target/weaver-girl-agent-1.1.0.jar \
     -Dagent.arg=taint=true,plugins=weaver-girl-agent/target/plugins \
     -Djmh.wi=3 -Djmh.i=5 -Djmh.f=0 -Djmh.prof=gc -Djmh.include='.*' \
     -cp 'weaver-girl-core/target/test-classes:<deps>' \
     com.github.cc11001100.weavergirl.core.bench.ReentryBenchmarkRunner
```

`-Djmh.include` is a **method-name** pattern (the runner prefixes `StringCutpointBenchmark.`);
passing a fully qualified name yields `No benchmarks to run`. Without `-Dagent.jar` the runner
runs the unwoven floor on purpose (it prints so), which is the smoke test's baseline, not a
measurement mode. The A/B that compares two builds must pass `plugins=<dir>` on both sides: a
missing plugins directory leaves the JDK cutpoints unwoven, and the numbers then look
impossibly good (measured: `join` 650 → 53 ns).

## What this guards

- `ReentryCostProbeTest` (child JVM, real agent): every count and slice in the tables above.
- `ReentrantShadowProbeTest` (API level, no agent): equivalence of writes with and without an
  observer, exactly one event per forwarding helper, the `OpKind` reported per edit, the
  "second description of one edit reports nothing" rule, "an unmarked value reports nothing",
  "an observer failure does not lose the marks", and the sanitising replace (a walk that removes
  every marked character writes the empty set and reports nothing).
- `StringCutpointBenchmarkSmokeTest` (child JVM with the agent): the cost pair for all seven
  reentry chains (each marked run finite and within an order of magnitude of its unmarked
  twin — a containment failure, not a performance gate) and a JMH run of the `reentry*` cases
  across all three scopes, so the measurement machinery itself cannot rot silently.
- `StoreShapeProbe` / `DeepCopyProbe` (child JVM, observer attached) are the two probes behind
  the event and byte counts above; they print, they do not gate, because the deterministic
  columns already come out byte-identical on both builds and a gate would only pin this
  machine.
- `TaintValuePropagationTest` pins the two contracts the walk must not break while being
  optimised: a replaced-away payload leaves the result clean
  (`replaceExactDropsARemovedPayload`) and a marked replacement over a clean receiver is
  declined rather than dropped (`replaceExactDeclinesWhenTheReplacementCarriesThePayload`).
