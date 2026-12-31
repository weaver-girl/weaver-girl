package com.github.cc11001100.weavergirl.core;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.pointcut.PointcutExpression;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import com.github.cc11001100.weavergirl.core.context.MdcInjector;
import com.github.cc11001100.weavergirl.core.sampling.SamplingController;
import com.github.cc11001100.weavergirl.core.status.HookTelemetry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

/**
 * ByteBuddy Advice class that gets inlined into target <strong>methods</strong> (regular and
 * static). For constructor interception, see {@link ConstructorAdvice}.
 *
 * <p>Delegates to InterceptorRegistry for interceptor lookup and invocation.
 *
 * <p><strong>skipOn mechanism:</strong> ByteBuddy's {@code skipOn = MethodInvocation.class} means:
 * if onMethodEnter returns a non-null MethodInvocation, the original method body is SKIPPED. If it
 * returns null, the original method executes normally.
 *
 * <p><strong>Return value write-back:</strong> {@code @Advice.Return(readOnly = false)} allows the
 * exit advice to write a modified return value back to the caller. When an interceptor calls {@code
 * invocation.setReturnValue(newValue)}, we assign it to the returnValue parameter, and ByteBuddy
 * stores it into the return-value local variable slot.
 *
 * <p><strong>Automatic MDC injection:</strong> When SLF4J is available, this advice automatically
 * injects trace/span/tenant context from ThreadContext into MDC before method execution and
 * restores the previous MDC state after method completion. This ensures application log statements
 * are automatically correlated with the current trace context without manual MDC management.
 */
public class InterceptAdvice {

  public static final ThreadLocal<MdcInjector.MdcSnapshot> MDC_SNAPSHOT =
      new ThreadLocal<>();

  /**
   * Marker returned by {@link #onMethodEnter} when the exit advice has nothing to do. It is a
   * plain {@code Object}, not a {@link MethodInvocation}, so it does not trigger ByteBuddy's
   * {@code skipOn} — the target method still runs.
   */
  public static final Object NOTHING = new Object();

  /** No frames pushed: the call was either not de-duplicated or fully covered by an outer frame. */


  /**
   * Carries the per-call state from enter to exit.
   *
   * <p>Holding the invocation across the target method means the enter call's before-phase
   * attachments are still there on exit, so nothing has to be drained and restored between the two
   * advices. It also carries the MDC snapshot, whether a cflow frame was pushed, and the dispatch
   * view enter resolved (with the registry generation it was resolved at), so exit does not repeat
   * the lookup and does not need a ThreadLocal or a global cflow check. Public because the inlined
   * advice code lives in the application's package.
   */
  public static final class EnterState {
    public final MethodInvocation invocation;
    public final MdcInjector.MdcSnapshot mdc;
    public final boolean cflowEntered;

    /**
     * The dispatch view enter used. Exit reuses it instead of calling {@code dispatch()} again,
     * which removes a hash lookup and the registry-generation check from every successful
     * invocation. It is only valid while the registry generation is unchanged, so exit also
     * carries the generation it was taken at.
     */
    public final InterceptorHolder.DispatchView dispatch;
    public final long generation;

    /**
     * The method and class names enter already computed. Exit needs both for its runtime match
     * check, and calling {@code Method.getName()} a second time there defeats the JIT's
     * elimination of the defensive Method copy — profiled at ~20 ns per extra call.
     */
    public final String methodName;
    public final String className;

    /**
     * Whether any definition that matched wants an exit-phase callback (see {@link
     * InterceptorHolder.DispatchView#anyExitCallbacks}). When false, exit has nothing to deliver:
     * the whole callback loop, the call-site check and the return-value bookkeeping are skipped.
     */
    public final boolean anyExitCallbacks;

    /**
     * The JVM descriptor of the method, a constant substituted into the woven code. Exit passes it
     * to the return-value snapshot path, which needs the return type but must not trigger a
     * reflective lookup when snapshot recording is off.
     */
        public final String methodDescriptor;
    /**
     * Definition frames this call pushed for cross-method de-duplication; popped on exit.
     * Empty when the call was fully covered by an outer frame.
     */
    /** Public because the inlined advice constructs it in the application's package. */
    public EnterState(
        MethodInvocation invocation,
        MdcInjector.MdcSnapshot mdc,
        boolean cflowEntered,
        InterceptorHolder.DispatchView dispatch,
        long generation,
        String methodName,
        String className,
        String methodDescriptor) {
      this.methodName = methodName;
      this.className = className;
      this.methodDescriptor = methodDescriptor;
      this.anyExitCallbacks = dispatch != null && dispatch.anyExitCallbacks;
      this.invocation = invocation;
      this.mdc = mdc;
      this.cflowEntered = cflowEntered;
      this.dispatch = dispatch;
      this.generation = generation;

    }

    /**
     * Convenience constructor without a descriptor, kept for callers that only carry names.
     *
     * @param invocation the invocation this call is running
     * @param mdc the MDC snapshot to restore
     * @param cflowEntered whether a cflow frame was pushed
     * @param dispatch the dispatch view resolved on entry
     * @param generation the registry generation at entry
     * @param methodName the intercepted method name
     * @param className the intercepted class name
     */
    public EnterState(
        MethodInvocation invocation,
        MdcInjector.MdcSnapshot mdc,
        boolean cflowEntered,
        InterceptorHolder.DispatchView dispatch,
        long generation,
        String methodName,
        String className) {
      this(invocation, mdc, cflowEntered, dispatch, generation, methodName, className, null);
    }
  }

  /**
   * Entry advice. Deliberately one call: the whole path lives in {@link #enterOutOfLine}.
   *
   * <p>What gets inlined into every woven method is this shell only — a handful of argument reads
   * and one static call. That matters because the JVM inlines the advices <em>into</em> the
   * target method, and HotSpot stops inlining once the caller grows past its size limit:
   * measured on the full inlined path, the emitted method was ~1500 bytes and the trivial getters
   * inside it stopped being inlined, so every {@code getName()} became a real call and a hot hook
   * cost ~60 ns. Keeping the inlined body tiny leaves the budget for the few calls it does make
   * (the guard, the sampler, the one hook) and lets the JIT compile the target method normally.
   *
   * <p>The real path is compiled once, out of line, and is shared by every woven method.
   */
  @Advice.OnMethodEnter(skipOn = MethodInvocation.class)
  public static Object onMethodEnter(
      @Advice.Origin Class<?> targetClass,
      // The reflective method is deliberately not bound: @Advice.Origin Method compiles to a
      // Class.getMethod lookup plus a defensive copy on every invocation (~60 ns), and the woven
      // code only ever needs the name and descriptor, both compile-time constants. Interceptors
      // that want a Method resolve it lazily from the descriptor (MethodInvocation#getMethod).
      @Advice.This(optional = true) Object target,
      @Advice.AllArguments Object[] arguments,
      @Advice.Origin("#m") String weaverGirlMethodName,
      @Advice.Origin("#d") String weaverGirlMethodDescriptor) {
    // The guards stay inline: they are a volatile read, a thread-local read and one cached
    // lookup, and inlining them lets the JIT fold the common "disabled / re-entrant / nothing
    // matches" cases away entirely. Only the work after the guards goes out of line.
    if (!InterceptorHolder.isInterceptionEnabled()) {
      return NOTHING;
    }
    if (InterceptorHolder.shouldSkip()) {
      return NOTHING;
    }
    // siteCache is a one-entry fast path for a call site that repeats the same (class, method).
    // On a miss it resolves through the normal path below, which applies the registry-generation
    // and serial checks; the cache never decides freshness on its own.
    InterceptorHolder.DispatchView dispatch =
        InterceptorHolder.siteCache(targetClass, targetClass.getName(), weaverGirlMethodName);
    if (dispatch == null) {
      return enterOutOfLine(
          targetClass, target, arguments, weaverGirlMethodName, weaverGirlMethodDescriptor);
    }
    if (dispatch.definitions.length == 0 || !dispatch.hasStandardDefs) {
      return NOTHING;
    }
    return enterWithView(targetClass, target, arguments, weaverGirlMethodName,
        weaverGirlMethodDescriptor, dispatch);
  }

  /**
   * The real entry path, called once per invocation through a thin inlined shell.
   *
   * <p>Public so the inlined shell resolves it from the application's loader; it is not API and
   * every woven method calls exactly this.
   *
   * @param targetClass the class that declared the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param weaverGirlMethodName the intercepted method name (a constant in the woven code)
   * @param weaverGirlMethodDescriptor the intercepted method's JVM descriptor (also a constant)
   * @return {@code NOTHING}, a skip-carrying {@link MethodInvocation}, or an {@link EnterState}
   */
  public static Object enterOutOfLine(
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor) {
    return enterOutOfLine(targetClass, target, arguments, weaverGirlMethodName,
        weaverGirlMethodDescriptor, false);
  }

  /**
   * Entry path for the engine's woven hook, with cross-method de-duplication available.
   *
   * <p>The engine always pairs this call with {@link #exitOutOfLine}, so a frame pushed here is
   * always released. The Byte Buddy advice path calls {@link #enterOutOfLine} without the flag:
   * its enter and exit are separate static methods a caller (or a test) may invoke in isolation,
   * and a frame that is never popped would make every later call on that thread look nested.
   *
   * @param targetClass the class that declared the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param weaverGirlMethodName the intercepted method name (a constant in the woven code)
   * @param weaverGirlMethodDescriptor the intercepted method's JVM descriptor (also a constant)
   * @return {@code NOTHING}, a skip-carrying {@link MethodInvocation}, or an {@link EnterState}
   */
  public static Object enterOutOfLineDeduped(
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor) {
    return enterOutOfLine(targetClass, target, arguments, weaverGirlMethodName,
        weaverGirlMethodDescriptor, true);
  }

  private static Object enterOutOfLine(
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor,
      boolean dedupe) {
    try {
      // Global kill-switch: one volatile read; when disabled, incur zero dispatch cost.
      // NOTHING rather than null: the exit advice then bails out immediately instead of taking
      // the defensive path that allocates an invocation only to discard it unused.
      if (!InterceptorHolder.isInterceptionEnabled()) {
        return NOTHING;
      }
      // Re-entrancy guard: a hook calling another intercepted method on this thread must not be
      // intercepted again, or a hook that touches a woven type recurses until StackOverflowError.
      // Checked before dispatch so the nested call pays one ThreadLocal read and nothing else.
      if (InterceptorHolder.shouldSkip()) {
        return NOTHING;
      }
      InterceptorRegistry registry = InterceptorHolder.getRegistry();
      if (registry == null) {
        return NOTHING;
      }

      // The method name and descriptor are compile-time constants substituted into the woven
      // code, so neither costs anything. The reflective {@code method} parameter is deliberately
      // never touched: reading it compiles to a Class.getMethod lookup plus a defensive copy on
      // every call (~60 ns), and it is only needed for the rare path that inspects the signature.
      String methodName = weaverGirlMethodName;
      String className = targetClass.getName();
      // Cache miss: resolve through the normal path, then hand off to the shared body.
      InterceptorHolder.DispatchView dispatch = InterceptorHolder.dispatch(targetClass, methodName);
      InterceptorHolder.publishSiteCache(targetClass, className, methodName, dispatch);
      if (dedupe && dispatch.definitions.length > 0) {
        // One logical call may traverse several woven methods (a Clojure fn's invoke ->
        // invokeStatic, a Scala companion's static forwarder -> its MODULE$ instance). A definition
        // already active on this thread's chain is an inner hop: deliver nothing here, and let the
        // outer exit release the frame.
        String[] names = new String[dispatch.definitions.length];
        for (int i = 0; i < names.length; i++) {
          names[i] = dispatch.definitions[i].getName();
        }
        int pushed = InterceptorHolder.pushCallFrames(names);
        if (pushed == 0) {
          return NOTHING;
        }
        // The exit that pairs with this entry must free exactly this many frames; it does not
        // know how many, so the per-call depth stack carries the count.
        InterceptorHolder.enterCallDepth(pushed);
      }
      if (dispatch.definitions.length == 0 || !dispatch.hasStandardDefs) {
        return NOTHING;
      }
      Object entered = enterWithView(
          targetClass, target, arguments, weaverGirlMethodName, weaverGirlMethodDescriptor,
          dispatch);
      if (entered == NOTHING && dedupe) {
        // Frames were pushed above, but this enter produced no carrier for exit to hand back.
        // The exit tail skips a NOTHING carrier (it is deliberately a no-op marker), so the pop
        // that should pair with the push would never run: the names stay active on this thread
        // for the rest of the process, and every later call of the same method is treated as an
        // inner hop of a call that already returned. Measured: the second call of a method whose
        // hooks only have a before callback never fired again on that thread.
        //
        // Release the frames here, so a NOTHING carrier is exactly "nothing pushed".
        InterceptorHolder.exitCallDepth();
      }
      return entered;
    } catch (Throwable e) {
      return null;
    }
  }

  /**
   * Entry work after the guards and the dispatch view are already in hand.
   *
   * <p>Out of line and shared by every woven method, so the inlined shell stays small enough for
   * the JIT to keep optimising the target method (see {@link #onMethodEnter}).
   *
   * @param targetClass the class that declared the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param weaverGirlMethodName the intercepted method name
   * @param weaverGirlMethodDescriptor the intercepted method's JVM descriptor
   * @param dispatch the already-resolved dispatch view
   * @return {@code NOTHING}, a skip-carrying {@link MethodInvocation}, or an {@link EnterState}
   */
  public static Object enterWithView(
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor,
      InterceptorHolder.DispatchView dispatch) {
    try {
      String methodName = weaverGirlMethodName;
      String className = targetClass.getName();
      InterceptorDefinition[] defs = dispatch.definitions;

      InterceptorHolder.incrementInterceptorInvocationCount();

      // Sampling check: skip interception if not sampled this invocation.
      if (!SamplingController.getInstance().shouldSample()) {
        return NOTHING;
      }

      // Automatic MDC injection: capture previous MDC state and inject trace/span/tenant
      // context from ThreadContext so application logs are automatically correlated.
      MdcInjector.MdcSnapshot mdc = null;
      if (MdcInjector.isMdcAvailable()) {
        mdc = MdcInjector.inject();
      }

      // Per-call allocation instead of a pooled instance. Measured on this machine: a pooled
      // acquire+release pair costs ~38 ns — two ThreadLocal operations plus two full-field resets
      // — while a fresh MethodInvocation costs ~7 ns. The pool saves an allocation into a TLAB
      // and pays more than it saves, so the advice allocates.
      //
      // The invocation carries the method's name and descriptor rather than the reflective
      // Method. An interceptor that asks for the Method still gets it — resolved lazily, once —
      // but a deployment whose hooks only read the name pays nothing for it.
      MethodInvocation invocation = MethodInvocation.forWovenCall(
          targetClass, methodName, weaverGirlMethodDescriptor, target, arguments);


      // Call-site capture is opt-in per definition AND deferred: a full stack walk costs ~780 ns
      // and StackWalker's caller read ~455 ns on this machine, while almost no hook reads the
      // caller. The advice therefore only records the request; the first getCallerClass()/name/line
      // read performs the walk once (see MethodInvocation.requestCallerCapture). Almost every
      // invocation now pays one boolean store instead of the walk.
      if (dispatch.tracksCallSite) {
        invocation.requestCallerCapture(dispatch.methodKey);
      }

      // cflow tracking: push current method onto the cflow stack before evaluating
      // runtime conditions, so nested cflow expressions can see this method in their
      // caller chain. Pop on exit. Skipped entirely — no string, no ThreadLocal work — when no
      // cflow() expression has ever been built, which is the overwhelmingly common case.
      boolean cflowEntered = PointcutExpression.isCflowTrackingRequired();
      if (cflowEntered) {
        PointcutExpression.enterCflow(className, methodName);
      }
      // Allocating the around list is only worth it when some definition can use it.
      List<InterceptorDefinition> aroundDefs = dispatch.anyAround ? new ArrayList<>() : null;
      for (int i = 0; i < defs.length; i++) {
        InterceptorDefinition def = defs[i];
        if (def.getAdviceMode() == InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE) {
          continue; // before-only mode, dispatched by AsyncArgumentAdvice on entry
        }
        if (def.getPointcut()
            .matchRuntime(
                className,
                methodName,
                // A constructor's pointcut may name its parameter types (byConstructor(String,int));
                // passing null would let it match every constructor of the class.
                "<init>".equals(methodName)
                    ? parameterTypesOfDescribedMethod(targetClass, weaverGirlMethodDescriptor)
                    : null,
                arguments,
                null,
                null,
                target)) {
          if (!InterceptorHolder.shouldInvoke(def.getName())) {
            continue; // circuit breaker is open
          }
          if (aroundDefs != null && def.getInterceptor().hasAround()) {
            aroundDefs.add(def);
          } else {
            // Invoke @Before / non-around callbacks before any @Around advice.
            long hookStart = HookTelemetry.startNanos();
            // One thread-local lookup serves both the enter and the exit of this callback window:
            // the slot is the thread's depth counter itself, so incrementing and decrementing it
            // needs no second lookup. That is the point of callbackDepthSlot(), and this is the hot
            // per-callback path it was written for.
            int[] callbackDepth = InterceptorHolder.callbackDepthSlot();
            callbackDepth[0]++;
            try {
              def.getInterceptor().before(invocation);
              HookTelemetry.record(def.getName(), true, hookStart);
            } catch (Throwable e) {
              InterceptorHolder.logInterceptorError(def.getName(), "before", e);
              HookTelemetry.record(def.getName(), false, hookStart);
            } finally {
              if (callbackDepth[0] > 0) {
                callbackDepth[0]--;
              }
            }
          }
        }

        if (dispatch.anyInstanceBound
            && def.getPointcut().isInstanceBound()
            && !invocation.hasPerInstance()) {
          Object perInstance = PerInstanceStore.getOrCreate(target);
          invocation.setPerInstance(perInstance);
        }
      }

      // Execute around-advice callbacks in priority order. Each around interceptor
      // may call proceed() to continue, or skip the method entirely. If any
      // around interceptor skips, the original method body does not execute.
      //
      // proceedCalled is a chain-wide flag: once one interceptor calls proceed(), it
      // stays true for the rest of the chain, so it cannot tell whether THIS interceptor
      // proceeded. The depth delta does — a callback that advanced the depth proceeded,
      // a callback that left it unchanged did not and short-circuits the call.
      boolean proceedAllowed = true;
      for (int a = 0; aroundDefs != null && a < aroundDefs.size(); a++) {
        InterceptorDefinition def = aroundDefs.get(a);
        long hookStart = HookTelemetry.startNanos();
        try {
          // Mark invocation as proceedable before invoking around advice
          invocation.setProceedable(true);
          int depthBefore = invocation.getProceedDepth();
          int[] callbackDepth = InterceptorHolder.callbackDepthSlot();
          callbackDepth[0]++;
          try {
            def.getInterceptor().around(invocation);
          } finally {
            if (callbackDepth[0] > 0) {
              callbackDepth[0]--;
            }
          }
          if (invocation.getProceedDepth() == depthBefore) {
            proceedAllowed = false;
            invocation.setSkipMethod(true);
          }
          HookTelemetry.record(def.getName(), true, hookStart);
        } catch (Throwable e) {
          InterceptorHolder.logInterceptorError(def.getName(), "around", e);
          HookTelemetry.record(def.getName(), false, hookStart);
          proceedAllowed = false;
          invocation.setSkipMethod(true);
        }
      }

      // If any around interceptor did not call proceed(), prevent the method from executing.
      // This distinguishes "interceptor skipped" from "interceptor ran but forgot to call proceed"
      // and avoids the previous isProceedable() check which conflated depth exhaustion with skipping.
      if (invocation.isSkipped() || !proceedAllowed) {
        // Returning the invocation triggers skipOn: the original method body does not execute,
        // and onMethodExit receives this same invocation via @Advice.Enter and releases it. The
        // MDC snapshot has to travel through the ThreadLocal here because the skip signal itself
        // must be the invocation.
        if (mdc != null) {
          MDC_SNAPSHOT.set(mdc);
        }
        return invocation;
      }

      // Not skipped: keep the invocation alive across the target method. Exit reads it from this
      // carrier, so before-phase attachments stay on the invocation instead of being drained and
      // restored. The dispatch view travels too, so exit does not repeat the registry lookup.
      //
      // The one case that does not need a carrier is a method whose hooks only want `before`: no
      // exit callback is registered (dispatch.anyExitCallbacks is false), no cflow frame was pushed,
      // and the MDC bridge either was off for the whole call or wrote nothing to restore. Returning
      // NOTHING there lets the woven exit tail take its original return straight through, so the
      // common lightweight-observation shape stops paying for a boxed return, an Object[] the hook
      // would allocate and throw away, and an exit call with nothing to deliver.
      //
      // Correctness hinges on MDC: inject() returns the shared EMPTY_SNAPSHOT when SLF4J is present
      // but nothing was written, so "non-null" is not the test — "wrote nothing" is. A snapshot that
      // did write must be carried so exit can restore it.
      if (!dispatch.anyExitCallbacks
          && !cflowEntered
          && (mdc == null || mdc.wroteNothing())) {
        return NOTHING;
      }
      return new EnterState(
          invocation,
          mdc,
          cflowEntered,
          dispatch,
          InterceptorHolder.currentGeneration(),
          methodName,
          className,
          weaverGirlMethodDescriptor);
    } catch (Throwable e) {
      // Never let any error (including OOM, StackOverflow) escape the advice
      return null;
    }
  }

  /**
   * Exit advice shell: one call, same reason as {@link #onMethodEnter}.
   *
   * <p>{@code @Advice.Thrown} and {@code @Advice.Return} are bound writable because the out-of-line
   * path can replace them (an interceptor may suppress an exception or override the return value).
   * The shell passes them through and stores whatever comes back.
   */
  @Advice.OnMethodExit(onThrowable = Throwable.class)
  public static void onMethodExit(
      @Advice.Enter Object enterValue,
      @Advice.Origin Class<?> targetClass,
      @Advice.This(optional = true) Object target,
      @Advice.AllArguments Object[] arguments,
      @Advice.Thrown(readOnly = false, typing = Assigner.Typing.DYNAMIC) Throwable throwable,
      @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object returnValue,
      @Advice.Origin("#m") String weaverGirlMethodName,
      @Advice.Origin("#d") String weaverGirlMethodDescriptor) {
    // enterValue == NOTHING is the overwhelmingly common case and needs no work at all: no state
    // was created, no callback is registered for the exit phase.
    if (enterValue == NOTHING) {
      return;
    }
    // A one-element array carries the two replaced values back without an allocation on the
    // path that does not replace anything: the allocation was enough to make the out-of-line
    // shape slower than the inlined one it replaced.
    Object[] replaced = InterceptorHolder.exitResultSlot();
    replaced[0] = throwable;
    replaced[1] = returnValue;
    exitOutOfLine(
        enterValue, targetClass, target, arguments, replaced,
        weaverGirlMethodName, weaverGirlMethodDescriptor);
    throwable = (Throwable) replaced[0];
    returnValue = replaced[1];
  }



  /**
   * The real exit path, called once per invocation through the thin inlined shell.
   *
   * @param enterValue the value the entry path returned
   * @param targetClass the class that declared the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param enterValue the value the entry path returned
   * @param targetClass the class that declared the intercepted method
   * @param target the receiver, or null for a static method
   * @param arguments the method arguments
   * @param replaced in: {@code [throwable, returnValue]}; out: the possibly replaced pair
   * @param weaverGirlMethodName the intercepted method name
   * @param weaverGirlMethodDescriptor the intercepted method's JVM descriptor
   */
  public static void exitOutOfLine(
      Object enterValue,
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      Object[] replaced,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor) {
    try {
      exitOutOfLine0(
          enterValue, targetClass, target, arguments, replaced,
          weaverGirlMethodName, weaverGirlMethodDescriptor);
    } finally {
      // Paired with the de-duplicated enter: free the frames this entry pushed. A plain
      // enterOutOfLine never pushed any, so the pop is a cheap no-op for that path.
      InterceptorHolder.exitCallDepth();
    }
  }

  private static void exitOutOfLine0(
      Object enterValue,
      Class<?> targetClass,
      Object target,
      Object[] arguments,
      Object[] replaced,
      String weaverGirlMethodName,
      String weaverGirlMethodDescriptor) {
    Throwable throwable = (Throwable) replaced[0];
    Object returnValue = replaced[1];
    try {
      // Global kill-switch: when disabled, skip all after/onException callbacks.
      // Drop whatever state enter left behind.
      if (!InterceptorHolder.isInterceptionEnabled()) {
        releaseEntered(enterValue);
        storeExit(replaced, throwable, returnValue);
        return;
      }

      // The name and descriptor are compile-time constants in the woven code; the reflective
      // {@code method} parameter is only consulted on the defensive fallback path below, so the
      // normal path never pays the Class.getMethod lookup it compiles to.
      String methodName = weaverGirlMethodName;

      // A method whose hooks only want the before callback has nothing to deliver on the way out.
      // The expensive exit work — the callback loop, the per-hook match re-check, the call-site
      // branch and the return-value versioning — is cleared from the inlined bytecode as soon as
      // the JIT can prove targets are not those definitions, so the common case here is two field
      // reads and a branch. The cheap restores still run.
      if (enterValue instanceof EnterState && !((EnterState) enterValue).anyExitCallbacks) {
        EnterState entered = (EnterState) enterValue;
        if (entered.mdc != null) {
          MdcInjector.restore(entered.mdc);
        }
        if (entered.cflowEntered) {
          PointcutExpression.exitCflow(
              entered.className, entered.methodName);
        }
        storeExit(replaced, throwable, returnValue);
        return;
      }

      // Resolve the invocation and the per-call state enter left behind:
      // - MethodInvocation: the skip path, which must return the invocation itself to skipOn.
      // - EnterState: the normal path; the same invocation is still alive.
      // - null/Map: enter bailed out defensively; keep the old behaviour of acquiring a context
      //   so after/onException callbacks still see the call.
      MethodInvocation context;
      MdcInjector.MdcSnapshot mdc = null;
      boolean mdcFromThreadLocal = false;
      boolean cflowEntered;
      InterceptorHolder.DispatchView carried = null;
      long carriedGeneration = 0L;
      if (enterValue instanceof MethodInvocation) {
        context = (MethodInvocation) enterValue;
        mdc = MDC_SNAPSHOT.get();
        mdcFromThreadLocal = true;
        cflowEntered = PointcutExpression.isCflowTrackingRequired();
      } else if (enterValue instanceof EnterState) {
        EnterState state = (EnterState) enterValue;
        context = state.invocation;
        mdc = state.mdc;
        cflowEntered = state.cflowEntered;
        carried = state.dispatch;
        carriedGeneration = state.generation;
      } else {
        // Defensive path: enter bailed out before it could hand anything over. The invocation is
        // fresh, so there is nothing to release. It gets the same name and descriptor constants
        // the normal path uses, so even this branch never forces a reflective lookup.
        context = MethodInvocation.forWovenCall(
            targetClass, methodName, weaverGirlMethodDescriptor, target, arguments);
        if (enterValue instanceof Map) {
          context.restoreAttachments((Map<String, Object>) enterValue);
        }
        mdc = MDC_SNAPSHOT.get();
        mdcFromThreadLocal = true;
        cflowEntered = PointcutExpression.isCflowTrackingRequired();
      }

      // Store the original return value / throwable into the invocation context.
      // In the skip path the invocation is reused, and before/around advice may have already
      // set a return value via setReturnValue(); initReturnValue() would clobber it with the
      // (null) default return slot that ByteBuddy left behind for the skipped body, so only
      // initialize when nothing has been overridden yet.
      //
      // The throwable is the TARGET method throwing, not a hook failing. It must not touch the
      // interceptor error counters: those describe hook health, and a target method throwing is
      // ordinary application behaviour (a validation failure, a deliberate demo exception) that a
      // healthy deployment sees on a fraction of its requests. Counting it there fed
      // AgentStatus.getPressureFactor an "error ratio" of application exceptions, which pushed
      // graceful degradation into raising the sampling rate (1/50) and silently dropping
      // interception on a perfectly healthy app. A hook that actually throws is counted where it
      // happens, by HookTelemetry.record(def.getName(), false, hookStart), which is the production
      // writer of those counters.
      if (throwable != null) {
        context.setThrowable(throwable);
      } else if (!context.isReturnOverridden()) {
        context.initReturnValue(returnValue);
      }

      String className = targetClass.getName();

      InterceptorRegistry registry = InterceptorHolder.getRegistry();
      if (registry == null) {
        storeExit(replaced, throwable, returnValue);
        return;
      }

      // Reuse the view enter resolved whenever the registry has not changed since. A registration
      // during the call bumps the generation, so a changed hook set falls back to a fresh lookup
      // rather than running against a stale view.
      InterceptorHolder.DispatchView dispatch;
      if (carried != null && carriedGeneration == InterceptorHolder.currentGeneration()) {
        dispatch = carried;
      } else {
        dispatch = InterceptorHolder.dispatch(targetClass, methodName);
      }
      InterceptorDefinition[] defs = dispatch.definitions;
      for (int d = 0; d < defs.length; d++) {
        InterceptorDefinition def = defs[d];
        if (def.getAdviceMode() == InterceptorDefinition.AdviceMode.ARGUMENT_REWRITE) {
          continue; // before-only mode, dispatched by AsyncArgumentAdvice on entry
        }
        if (def.getPointcut().matchRuntime(
            className, methodName, null, arguments, returnValue, throwable, target)) {
          if (!InterceptorHolder.shouldInvoke(def.getName())) {
            continue; // circuit breaker is open
          }
          long hookStart = HookTelemetry.startNanos();
          InterceptorHolder.enterCallback();
          try {
            Interceptor interceptor = def.getInterceptor();
            if (throwable != null) {
              interceptor.onException(context);
              // A resilience wrapper (e.g. @RetryOnException) may have re-invoked the
              // target body and replaced the throwable with the last attempt's failure.
              // The advice's throwable parameter is bound at exit entry, so re-read the
              // context so the write-back below propagates the replacement. Suppressed
              // exceptions are handled by the suppression branch below and left intact.
              Throwable current = context.getThrowable();
              if (current != null && !context.isExceptionSuppressed()) {
                throwable = current;
              }
            } else {
              interceptor.after(context);
              // @Timeout injects a TimeoutException into the context when the method ran
              // longer than its deadline; surface it to the caller instead of letting the
              // stale (successful) return slip through. Normal interceptors never set a
              // throwable in after(), so this stays a no-op for everyone else.
              Throwable current = context.getThrowable();
              if (current != null && !context.isExceptionSuppressed()) {
                throwable = current;
              }
            }
            try {
              interceptor.afterFinally(context);
            } catch (Throwable e) {
              InterceptorHolder.logInterceptorError(def.getName(), "afterFinally", e);
              HookTelemetry.record(def.getName(), false, hookStart);
            }
            HookTelemetry.record(def.getName(), true, hookStart);
          } catch (Throwable e) {
            // Catch Throwable to prevent OOM/StackOverflow from plugins
            // crashing the target application
            InterceptorHolder.logInterceptorError(
                def.getName(), throwable != null ? "onException" : "after", e);
            HookTelemetry.record(def.getName(), false, hookStart);
          } finally {
            InterceptorHolder.exitCallback();
          }
        }
      }

      // Handle exception suppression: if an interceptor called suppressException()
      // and there was a throwable, clear it so it doesn't propagate.
      if (context.isExceptionSuppressed() && throwable != null) {
        throwable = null; // Clear the throwable so it doesn't propagate
        if (context.isReturnOverridden()) {
          returnValue = context.getReturnValue();
        }
      }

      // Write back: if an interceptor explicitly set a return value, replace
      // the original/default return value with the override.
      if (context.isReturnOverridden()) {
        returnValue = context.getReturnValue();
      } else if (context.isSkipped() && throwable == null) {
        // A hook called skipMethod() but supplied no value. The engine runs the body before it can
        // know this (it has no skipOn equivalent), so the best it can do here is return the type's
        // default rather than the body's result — the same observable outcome as skipping, without
        // rewriting the method's control flow.
        returnValue =
            defaultValueOf(
                com.github.cc11001100.weavergirl.api.interceptor.MethodDescriptors
                    .returnType(targetClass, weaverGirlMethodDescriptor));
      }

      // Version the return value for downstream consumers (tracing, caching).
      if (throwable == null) {
        try {
          // The counter is resolved once per method by the dispatch view, so the hot path pays an
          // atomic increment instead of a concurrent-map lookup.
          long version = dispatch.versionCounter.incrementAndGet();
          // The snapshot object is the expensive half (~40 ns: one global-id bump, a clock read
          // and a reflective getReturnType()) and only a deployment that polls latestSnapshot()
          // can ever read it back. snapshotRecordingEnabled() is false until something actually
          // asks, so an application that never does pays only the atomic increment above.
          if (com.github.cc11001100.weavergirl.api.interceptor.ReturnVersion
              .snapshotRecordingEnabled()) {
            // The return type comes from the descriptor without a reflective lookup; a return
            // type is only needed here, on the opt-in snapshot path, when a deployment actually
            // reads latestSnapshot().
            com.github.cc11001100.weavergirl.api.interceptor.ReturnSnapshot snapshot =
                new com.github.cc11001100.weavergirl.api.interceptor.ReturnSnapshot(
                    returnValue,
                    version,
                    methodName,
                    com.github.cc11001100.weavergirl.api.interceptor.MethodDescriptors
                        .returnType(targetClass, weaverGirlMethodDescriptor));
            context.setReturnSnapshot(snapshot);
            // Publish to the durable registry as well: a consumer reading it later cannot rely on
            // the per-call invocation.
            com.github.cc11001100.weavergirl.api.interceptor.ReturnVersion.recordSnapshot(
                dispatch.methodKey, snapshot);
          }
        } catch (Throwable versionError) {
          // Never let bookkeeping break the return path
        }
      }

      // Restore MDC to the state before this intercepted method executed. The snapshot normally
      // travels with the call; only the skip path has to use the ThreadLocal.
      if (mdc != null) {
        MdcInjector.restore(mdc);
        if (mdcFromThreadLocal) {
          MDC_SNAPSHOT.remove();
        }
      }

      // cflow tracking: pop the frame enter pushed. EnterState records whether it pushed one; the
      // skip and defensive paths fall back to the global flag, and exitCflow only pops a matching
      // top frame, so the common no-cflow case does no ThreadLocal work at all.
      if (cflowEntered) {
        PointcutExpression.exitCflow(className, methodName);
      }
      // The invocation was allocated for this call only; the JVM collects it. Nothing to return
      // to a pool (see the note in enterOutOfLine on why pooling was removed).
      storeExit(replaced, throwable, returnValue);
      return;
    } catch (Throwable e) {
      // Never let any error (including OOM, StackOverflow) crash the target application.
      try {
        releaseEntered(enterValue);
      } catch (Throwable poolError) {
        System.err.println(
            "[weaver-girl] Failed to release MethodInvocation to pool: " + poolError.getMessage());
      }
      storeExit(replaced, throwable, returnValue);
      return;
    }
  }

  /** Writes the two values exit may replace back into the shell's carrier. */
  private static void storeExit(Object[] replaced, Throwable throwable, Object returnValue) {
    replaced[0] = throwable;
    replaced[1] = returnValue;
  }

  /**
   * The parameter types of a method descriptor, cached per (class, descriptor).
   *
   * <p>Only a signature matcher needs them, and parsing a descriptor allocates: the cache keeps
   * that off the hot path for every other pointcut shape.
   */
  private static Class<?>[] parameterTypesOfDescribedMethod(
      Class<?> targetClass, String descriptor) {
    if (targetClass == null || descriptor == null) {
      return null;
    }
    String key = targetClass.getName() + '|' + descriptor;
    Class<?>[] cached = PARAMETER_TYPES.get(key);
    if (cached != null) {
      return cached;
    }
    try {
      Class<?>[] parsed =
          com.github.cc11001100.weavergirl.api.interceptor.MethodDescriptors
              .parameterTypesOf(targetClass, descriptor);
      PARAMETER_TYPES.put(key, parsed);
      return parsed;
    } catch (Throwable unavailable) {
      return null;
    }
  }

  /** Parsed parameter types by {@code class|descriptor}, so a signature matcher costs one lookup. */
  private static final java.util.concurrent.ConcurrentHashMap<String, Class<?>[]> PARAMETER_TYPES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** The zero/null value of a return type, used when a skipped hook supplies no override. */
  private static Object defaultValueOf(Class<?> returnType) {
    if (returnType == null || returnType == void.class) {
      return null;
    }
    if (returnType == boolean.class) {
      return Boolean.FALSE;
    }
    if (returnType == char.class) {
      return (char) 0;
    }
    if (returnType == byte.class) {
      return (byte) 0;
    }
    if (returnType == short.class) {
      return (short) 0;
    }
    if (returnType == int.class) {
      return 0;
    }
    if (returnType == long.class) {
      return 0L;
    }
    if (returnType == float.class) {
      return 0f;
    }
    if (returnType == double.class) {
      return 0d;
    }
    return null;
  }

  /**
   * Drops any per-call state an enter value still holds so a recycled invocation cannot retain
   * the target. The method advice allocates one invocation per call rather than pooling, so there
   * is no pool to return it to; this only clears the references. Public because the inlined
   * advice runs in the application's package.
   *
   * @param enterValue the value {@code onMethodEnter} returned
   */
  public static void releaseEntered(Object enterValue) {
    if (enterValue instanceof MethodInvocation) {
      ((MethodInvocation) enterValue).clear();
    } else if (enterValue instanceof EnterState) {
      ((EnterState) enterValue).invocation.clear();
    }
  }
}
