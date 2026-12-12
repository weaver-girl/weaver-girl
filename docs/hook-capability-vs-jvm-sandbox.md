# Hook capability matrix — weaver-girl vs jvm-sandbox

Reviewed 2026-12-05. The question: what does jvm-sandbox (alibaba/jvm-sandbox, the reference
implementation of a Java agent hook base) do that this engine did not, and where does each gap now
stand?

Two layers are distinguished, because they are built differently and fail differently:

- **in-JVM layer** — what the `weaver-girl-weave` engine writes into a class file.
- **native layer** — what `weaver-girl-weave-native` does to a native method's entry point. This is
  the one layer a bytecode weaver (Byte Buddy included) cannot reach.

## Join-point events

| Event | jvm-sandbox | weaver-girl | Where |
|---|---|---|---|
| BEFORE (method entry) | `BEFORE` | `MethodWeaver` `STANDARD` / `CARRY` | in-JVM |
| RETURN (normal exit) | `RETURN` | same, exit hook on every RETURN | in-JVM |
| THROWS (escaping exception) | `THROWS` | same, throwable hook on the method handler | in-JVM |
| LINE (source line reached) | `LINE` | `LineWeaver` | in-JVM |
| CALL_BEFORE / CALL_RETURN / CALL_THROWS | `CALL_*` | `CallWeaver` (`Style.FULL` adds callee name + elapsed ns), and `CallArgsWeaver` / `CallReturnWeaver` / `CALL_THROW` for the plugin-facing probes | in-JVM |
| CALL-SITE ARGUMENTS | (no direct equivalent) | `CallArgsWeaver` — boxes the caller's stack operands and reports them before the invocation, so a JDK sink's arguments are visible without weaving the JDK; an explicit `<init>` plan also captures constructor arguments (`new File(userInput)`), and an `invokedynamic` site's dynamic arguments (lambda captures, concat operands) are reported the same way | weaver-girl only |
| CALL-SITE RETURN VALUE | (no direct equivalent) | `CallReturnWeaver` — boxes and reports what the callee returned, at the caller; with the arguments this is a full data-flow edge through a JDK call | weaver-girl only |
| THROW-SITE (each `athrow`, caught or not) | (no direct equivalent; Greys `throw`) | `ThrowWeaver` — fixes a real gap: a throw caught inside the same method was invisible to the entry/exit protocol | in-JVM |
| CATCH (try-block handler / method exit) | `MODE: catch` (method exit; Byte Buddy cannot see a caught inside the method) | `MethodWeaver.Mode.CATCH` + `CatchAdvice` **and** `CatchWeaver` (true handler-entry instrumentation) | in-JVM |
| FIELD read / write | (via `FIELD` watch modes) | `FieldAccessWeaver` (instruction level) + accessor mode | in-JVM |
| ARRAY element read / write / length | (no direct event) | `ArrayAccessWeaver` | weaver-girl only |
| TYPE CHECK (`instanceof` / `checkcast`) | (no direct event) | `TypeCheckWeaver` | weaver-girl only |
| CONSTANT (`ldc` String) | (no direct event) | `ConstantWeaver` (may replace the literal) | weaver-girl only |
| NUMERIC CONSTANT (`iconst`/`bipush`/`ldc` int, long, float, double) | (no direct event) | `NumericConstantWeaver` — each literal with the opcode that encoded it, read-only | weaver-girl only |
| CLASS CONSTANT (`ldc` Class/`MethodType`) | (no direct event) | `ClassConstantWeaver` — reports the descriptor of every `Type` constant, read-only | weaver-girl only |
| METHOD HANDLE / CONDY (`ldc` `Handle`/`ConstantDynamic`) | (no direct event) | `DynamicConstantWeaver` — the handle's target and kind tag; the condy's name/descriptor and bootstrap, read-only | weaver-girl only |
| MONITOR enter / exit | (no direct event) | `MonitorWeaver` (block form; `ACC_SYNCHRONIZED` unwrapping on the definition path) | weaver-girl only |
| ALLOCATION (`new` / `newarray`) | (no direct event) | `AllocationWeaver`; its optional constructed hook reports the instance's identity after `<init>` returns, which is otherwise visible only by weaving the allocated (possibly JDK) class | weaver-girl only |
| INVOKEDYNAMIC call site | (no direct event) | `IndifiedCallWeaver` — the only way to see a lambda body / `StringConcatFactory` / record method dispatch; its optional argument hook reports each bootstrap argument (the lambda's implementation-method `Handle`, its SAM type, the instantiated type) | weaver-girl only |
| LOOP back-edge | (no direct event) | `LoopWeaver` — a backward jump is a loop re-entry; a method with no back-edge cannot loop | weaver-girl only |
| SWITCH dispatch key / arm | (no direct event) | `SwitchWeaver` — the key a `tableswitch`/`lookupswitch` dispatches on, and (optional) the arm that ran, reported from per-case trampolines | weaver-girl only |
| CONDITIONAL BRANCH outcome | (no direct event) | `BranchWeaver` — each `if*` reports `taken` 0/1 for its site, so branch coverage and a decision trace are observable | weaver-girl only |
| CLASS DEPENDENCIES (header, descriptors, call/field owners, constants, catch types) | (no direct event) | `ClassDependencyWeaver` — a class-level report computed from the class file, no weaving and no class loading; the primitive behind reachability ("which classes can reach `java.lang.Runtime`") | weaver-girl only |
| NUMERIC CONVERSION (`i2l`, `l2i`, `d2i`, `i2b`…) | (no direct event) | `ConversionWeaver` — both the source and the converted value, so a lossy narrowing is visible in a concrete call | weaver-girl only |
| ARITHMETIC result (`iadd`, `lmul`, `idiv`, bitwise…) | (no direct event) | `ArithmeticWeaver` — the value an operator produces, before it reaches any boundary; the only place a computed value is visible | weaver-girl only |
| LOCAL read / write | (no direct event) | `LocalWeaver` — `ILOAD`/`LLOAD`/`FLOAD`/`DLOAD`, their stores and `IINC`, plus `ALOAD`/`ASTORE` in methods without a `NEW` (where no slot can hold an uninitialized reference), with slot and value | weaver-girl only |
| NATIVE method entry/exit | renamed proxy + `setNativeMethodPrefix` | `NativeMethodWeaver` (library natives) **and** `NativeHookRegistry` + JVMTI bridge (any native bound after the bridge loads) | both |

## Where the instruction-level events reach plugins

All 19 in-JVM capabilities above (19 instruction weavers plus the class dependency scan) were
engine-internal until this round. A plugin now reaches them through two small interfaces:

- **`InstructionProbe`** (`PluginContext#registerInstructionProbe`) — per-executed-instruction events:
  arithmetic, conversion, branch outcome, switch arm, allocation (and the constructed instance),
  array access, monitor, string constant, local slot, catch-handler entry, `athrow`, and
  `invokedynamic` sites. Only the families a probe declares are woven, and only into the classes its
  `wants` matcher accepts.

  Since 1.1.0 the eight remaining instruction weavers are reachable through the same interface,
  as new `Event` constants: `LINE` (source line per method), `LOOP` (back-edge), `TYPE_CHECK`
  (`instanceof`/`checkcast`), `CLASS_CONSTANT` (`ldc` of a `Class`/`MethodType`),
  `NUMERIC_CONSTANT` (literal plus the opcode that encoded it), `DYNAMIC_CONSTANT`
  (`MethodHandle`/`ConstantDynamic`), `CALL_ARGS` (a call site's arguments at the caller),
  `CALL_RETURN` (its return value) and `CALL_THROW` (the throwable it left with — jvm-sandbox's
  `CALL_THROWS`, which the base had no event for). Before this round the first eight were
  engine-only: a product could hook a branch but never learn the line it ran on, or see a method's
  outgoing call but not its arguments.

  Two semantics worth stating:

  - `CALL_THROW` reports a throw that **escapes** every caller handler covering that call. A
    `try` the caller wrote itself owns its throw; rewriting its exception table to observe it
    would make the caller's own `catch` dead code, so the report stops at that boundary. A throw
    the caller handles is already visible as the caller's own `CATCH`.
  - The engine excludes its own injections from the call-site families: the boxing an instruction
    weaver emits (`Integer.valueOf`) and any call whose owner is inside the agent namespace are
    not application call sites. Without that, a wildcard call-site plan reports every intercepted
    instruction as three extra "calls".

  `LineWeaver` gained the `(String,int)` hook form so a line arrives with its method. The
  call-site families report per callee; a probe bounds them with
  `InstructionProbe#calleeNarrowing()` (one or more `Callee(owner, name, descriptor)`), so a
  probe that wants the arguments of one JDK call no longer forces every call in the class to be
  wrapped. The default (null) keeps "any callee", so an existing probe is unchanged; an unrequested
  family still stays unrequested.
  
  Since 2026-12-12 the last instruction family is reachable too: `FIELD_ACCESS` reports each
  `getfield`/`putfield` (and static form) with the field's identity, opcode and value, **read-only**
  — a probe can never change what a field receives (a field interceptor still owns replacement).
  `FieldAccessWeaver` grew an optional `observeHook` and a plan whose owner/name may both be null,
  so one weave observes every field of a selected class. A probe bounds it with
  `InstructionProbe#fieldNarrowing()` (`FieldSelector(owner, name)`), the same shape as the callee
  narrowing; the default observes every field access in an accepted class.
  
  The `events()` snapshot is taken **once at registration**, not per event: a probe that returns a
  fresh array each call would otherwise allocate on every reported instruction, and a probe whose
  `events()` throws is contained at registration rather than on the hot path.
- **`ClassDependencyListener`** (`PluginContext#registerClassDependencyListener`) — the class-level
  dependency set of every transformed class, computed from the class file without loading it.

The landing points (`InstructionProbeHooks`, `ClassDependencyHooks`, `SinkSensorHooks`) are process-
wide (a woven `invokestatic` resolves in the application loader), but registration is **per plugin
and keyed by owner**: a second plugin's probe/sensor/listener does not replace the first, and
unloading one plugin withdraws only its own entries. `setProbes`/`setSensors`/`setListeners` remain
as the "this host owns the whole set" form for an embedder or a test. The landing points are typed
per event so each weaver's emitted descriptor matches one exactly; a mismatch would be a
`NoSuchMethodError` on the first woven call. A faulty probe or listener is skipped, never allowed to
change application behaviour.

## Native-layer design difference (important)

jvm-sandbox instruments a native method the way the JDK documents: it renames the declaration to
`prefix + name`, adds a Java wrapper, and registers `setNativeMethodPrefix` so the VM retries a
failed resolution with the prefix stripped. That binds **only** through `RegisterNatives` or a JNI
symbol keyed on the original name, and the project itself gates the feature to JDK ≤ 12 (see
`JvmSandbox.isNativeSupported`).

That had a hard ceiling: **a JDK-internal native** (`System.currentTimeMillis`,
`StackTraceElement.initStackTraceElements`, …) is bound by the VM, has no JNI symbol to rename to,
and could never be observed this way.

`weaver-girl-weave-native` does what a wrapping approach cannot: it takes the JVMTI
`NativeMethodBind` event, receives the address the method will execute at, and replaces that
address with a libffi closure. The closure dispatches into Java (`NativeHookRegistry`), runs the
original implementation through the same JNI convention, then reports the result. Two conditions
bound the reach, both JVM facts rather than policy:

1. **Only bind events fire.** A native method bound before the bridge loaded — most of the JDK's
   own, bound during VM startup — never produces another event, so only methods bound afterwards
   are observed. A `-javaagent` start places the bridge before nearly everything; a dynamic attach
   sees library natives loaded later.
2. **Only registered methods are touched.** The C side replaces the entry of a method only when the
   Java side has registered a rule for it. Wrapping an arbitrary JDK native is not safe in general:
   some (`StackTraceElement.initStackTraceElements`) are invoked by the VM directly, on call paths
   that do not tolerate JNI. That containment was found as a crash during development and is now
   the design: `NativeBridge.register` is consulted at bind time, and unregistered natives are left
   byte-for-byte as the VM bound them.

The verify-proof for both is `NativeBridgeSmokeTest`: it compiles a small JNI fixture on the host,
registers its native `add(int,int)` before loading it, and asserts the enter hook saw `(2,3)` and
the call still returned `5` — i.e. the dispatcher is on a real native method's path.

## Plane of the method-body rewriting

| Concern | jvm-sandbox | weaver-girl | Status |
|---|---|---|---|
| Avoid weaving `main` | `UnsupportedMatcher.isJavaMainBehavior` | `SelfTransformer.isProtectedJoinPoint` — a wildcard plan never selects `static void main(String[])`; an explicit plan still may | done |
| Skip CGLIB/Spring synthetic classes | `UnsupportedMatcher.isNotNecessaryClass` | `SelfTransformer.isGeneratedType` — a wildcard plan never selects a CGLIB proxy/enhancer; an explicit plan may | done |
| Skip lambda classes (`$$Lambda$`) | `UnsupportedMatcher.isUnsupportedClass` | `SelfTransformer.isGeneratedType` covers `$$Lambda$`; a wildcard plan never selects one | done |
| Self-protection | `isJvmSandboxClass` + classloader | `extraNeverRewrite` (`com/github/cc11001100/weavergirl/`) | parity |
| Frame recovery without loading target classes | `getCommonSuperClass` → Object | `MethodWeaver.getCommonSuperClass` returns Object on the unresolvable path | parity |
| Never throw out of a transformer | catches around the whole transform | `SelfTransformer.transform` catches Throwable, returns null | parity |
| Definition-only shape changes | via Byte Buddy `define`/`redefine` | `IntroductionWeaver` / `MemberAddition` / `NativeMethodWeaver` on the definition path | parity |
| `athrow`-site instrumentation | no separate event | `ThrowWeaver` | weaver-girl only |
| A field/value "code lock" so a trace cannot see its own woven code | `AsmCodeLock` (signature byte-sequence lock) | runtime re-entrancy guard `InterceptorHolder.isInCallback` — a hook that calls an app method woven by the same agent is skipped because the callback window is open. This is the *runtime* equivalent of the bytecode lock (which exists because jvm-sandbox's Spy has no such guard). | equivalence (different mechanism) |
| Immediate return / throw from a listener (`ProcessController`) | `ProcessControlException` thrown by the listener, caught around the call | `skipMethod`/`setReturnValue`/`suppressException` on the invocation; the CATCH protocol can swallow | parity for method hooks; no equivalent "abort mid-body at an arbitrary event" |
| A class loaded *after* install matches `bySuperClass`/`byInterface` | n/a (its matcher runs on the loaded type) | `SelfTransformer` reads the class file header on the definition path and its registry walks the superclass/interface names by reading `.class` resources (never defining a class), so a servlet/handler loaded by the container after the agent starts is woven on first load. See `docs/late-loaded-class-matchers.md`. | done |
| CROSS-PROCESS TAINT CARRIER | n/a | `TaintSummaries` — compiles the request scope's source labels into a compact digest and restores it onto an inbound value; the primitive for a cross-service / message-queue flow that every IAST product otherwise hand-rolls as its own header | weaver-girl only |
| SINK CHECK AT A CALL SITE | n/a | `CallSiteSinkWeaver` — a plugin names a callee it cannot weave (`Runtime.exec`, `Statement.execute`) and the base hands the chosen arguments to `Taint.sink` at the caller | weaver-girl only |
| LOUD RASP REJECTION | `ProcessControlException` (a listener exception the engine catches) | `Taint.setBlockThrows(true)` — a refused sink throws `TaintBlockedException` (carrying the sink kind) instead of answering a zero value, so the application's error path renders 403/500; the default continues with a zero value | weaver-girl only |
| BLOCK A TAINTED SINK (RASP) | `ProcessControlException` (abort at an event) | `SinkSite.Target.rejectingOnHit()` — a hit emits the finding then refuses the method body (zero value / void return); a clean value runs normally. Woven, no policy bytecode in the app | weaver-girl only |
| SINK CHECK INSIDE THE METHOD BODY | n/a | `SinkSensorWeaver` — a plugin declares "check the 2nd argument / the returned value" and the base weaves one `Taint.sink(kind, value)` at entry or before return; replaces a product's hand-written `ClassFileTransformer` for a pre-body sink | weaver-girl only |
| Class-isolation per `namespace` | one `SandboxClassLoader` per namespace | one `AgentClassLoader` + per-jar `PluginClassLoader` | parity (stronger: per plugin) |

## What this means for the three goals

1. **Byte Buddy ceiling** — gone. The engine (`weaver-girl-weave`) emits one `invokestatic` per
   protocol step and no longer inherits Byte Buddy's inlining decisions (measured ~2.4× the Byte
   Buddy path per call, ~0.5 ns scaffold overhead; `docs/jit-regression.md`). New events this
   round: call-site (`CallWeaver` FULL style: callee identity + elapsed ns) and throw-site
   (`ThrowWeaver`). A second round added the instruction-level primitives that no method/advice
   API can express: `ConstantWeaver` (string `ldc`), `MonitorWeaver`, `AllocationWeaver`,
   `IndifiedCallWeaver` (`invokedynamic` sites: lambdas, `StringConcatFactory`, records),
   `CatchWeaver` (true handler-entry reporting — a caught-in-method exception, which Byte Buddy
   explicitly cannot instrument), `ArrayAccessWeaver`, and `LoopWeaver` (back-edges). A third
   round closed the remaining instruction families: `SwitchWeaver` (dispatch key),
   `BranchWeaver` (the taken/not-taken outcome of every `if*`), `LocalWeaver` (numeric local
   reads/writes and `IINC`, plus reference loads/stores wherever the verifier guarantees the value
   is initialized), `TypeCheckWeaver` (`instanceof`/`checkcast`), `CallReturnWeaver` (a
   JDK call's return value at the caller), `CallArgsWeaver` (its arguments), and
   `ClassConstantWeaver` (the `Class`/`MethodType` constants `ConstantWeaver` leaves alone),
   `DynamicConstantWeaver` (`ldc` `Handle` / `ConstantDynamic`), and `IndifiedCallWeaver`'s
   bootstrap-argument hook (a lambda's implementation-method `Handle` is only visible there).
   A fourth round filled the remaining gaps: `AllocationWeaver`'s constructed hook (a `new`
   object's identity after `<init>`, observable without weaving the allocated class),
   `LocalWeaver`'s reference loads/stores, `SwitchWeaver`'s arm hook (which jump-table entry a
   switch took, the multi-way counterpart of `BranchWeaver`), `CallArgsWeaver`'s constructor call
   sites — the primitive behind seeing `new File(userInput)` without weaving the JDK — including
   `invokedynamic` dynamic arguments, and `NumericConstantWeaver` (every numeric literal with its
   encoding opcode), plus `ArithmeticWeaver` (the value each arithmetic instruction computes,
   before it reaches any boundary), and `ConversionWeaver` (both sides of a numeric conversion),
   which completes the instruction families. All run through the generic
   `SelfTransformer.addExtraWeaver` extension point, so they apply on both the definition and
   retransform paths without a bespoke planner per capability.
2. **Native layer** — built, and each of its limits is a JVM fact, documented above and in the C
   source. The bridge is `weaver-girl-weave-native`; it is wired in by `WeaverTransformer`:
   `installNativeHookLayer` registers hooks for already-loaded classes and installs a
   `ClassLoadListener` that registers a native method's rule from the class bytes the JVM is
   defining — before it can bind. A native method's rule must exist before its first call; that is
   the only window `NativeMethodBind` offers. Verified end to end on the packed agent 2026-12-05:
   a plugin definition on a JNI fixture's `sum(int,int)` reported `before args=[4,5]` and
   `after -> 9`, and the call still returned 9.
3. **jvm-sandbox borrowing** — the events (BEFORE/RETURN/THROWS/LINE/CALL/THROW/CATCH/FIELD/NATIVE),
   the `getCommonSuperClass`-to-Object rule, the never-throw transformer, the definition-only shape
   rewrites, per-loader isolation, the `main`/CGLIB/lambda selection guards, and a re-entrancy guard
   equivalent to the code lock are all in place. The engine-level CALL (`CallWeaver`, FULL style:
   callee identity + elapsed ns) and THROW (`ThrowWeaver`: every `athrow` with its source line) weavers
   are tested and available as `SelfTransformer` embed points (`setCallSitePlanner` /
   `setThrowSitePlanner`). Since 2026-12-13 the trace-grade call event is plugin-facing too: the
   `InstructionProbe.Event.CALL` family routes `CallWeaver` FULL to the probe landing points
   (`callBefore` / `callAfter` / `callThrew`), so a probe sees a callee's identity and per-call
   elapsed nanoseconds — what `CALL_ARGS`/`CALL_RETURN` do not carry. `callSiteTracking` on
   `AbstractPlugin` keeps its existing meaning (capture the *caller* of an intercepted method).
   Verified end to end on JDK 8/11/17/21 with the packed agent: both an ordinary method hook and a
   JNI-fixture native hook fire, and the call returns its real result.
