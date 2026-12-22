package com.github.cc11001100.weavergirl.api.util;

import java.util.Arrays;

/**
 * The one place the base reads the current thread's stack, with the skip rules that decide which
 * frame is "the application's".
 *
 * <p>Why a utility rather than the raw APIs: a product's presenters (an IAST collector, an APM
 * exporter) each walk the stack to attach a class/method/line to a finding, and every one of them
 * has to answer the same question — which frames are the <em>user's</em>? The rules are not obvious:
 * advice inlined into a JDK class reports the JDK class as the frame; a woven call through a
 * reflection or method-handle hop shows the hop first; the base's own taint bookkeeping sits
 * between. Written once, they cannot drift between callers (they already had: the base's two
 * private implementations skipped different sets).
 *
 * <h3>What "high performance" means here (measured, Corretto 21, 2026-12-18)</h3>
 *
 * <p>Reading a stack is not free and no API makes it free: the cost is the safepoint plus the walk.
 * Measured ns per read at real stack depth (a chain of distinct classes, so the JIT cannot fold it;
 * host load 9+, so treat these as ratios rather than absolutes):
 *
 * <pre>
 *   depth   new Throwable()   firstExternal   capture(5)   capture()
 *     8         ~4750              ~1390        ~1900      ~4900
 *   200        ~28200              ~1430        ~2050     ~35700
 *   600        ~79300              ~1490        ~1930     ~86800
 * </pre>
 *
 * <p>Read the table as three statements:
 *
 * <ul>
 *   <li><b>The bounded search is flat and the full reads are not.</b> {@code firstExternal} goes
 *       1.9 µs → 5.9 µs over an 8 → 600 frame range; {@code capture()} goes 4.6 µs → 171 µs. The
 *       ratio that matters to a product is the one against the old behaviour: replacing a full
 *       {@code Throwable} trace with the bounded search is ~16x at 600 frames and roughly break-even
 *       at eight.
 *   <li><b>Entering a walker costs ~650–700 ns before any frame is read</b>, and that floor applies
 *       to every bounded variant. It is why the bounded search is not ≤1 µs: it cannot be. What the
 *       bound buys is that the floor stays a floor instead of growing.
 *   <li><b>An answer at the bottom of the stack is the expensive case.</b> When every frame above
 *       the answer is infrastructure — a finding inside a woven {@code java.lang.String} — the
 *       search visits them all, and its cost tracks depth plus one
 *       {@link #isInfrastructure(String)} per frame. {@link #DEFAULT_SEARCH_BUDGET} is what caps
 *       that shape.
 *   <li><b>A full read does not use the walker.</b> A walker pays for a bounded stop; on a
 *       whole-stack read it builds every frame through a stream and measured 1.8–2× slower than a
 *       {@code Throwable}, which fills the array natively. {@link #capture()} and {@link #depth()}
 *       therefore take the {@code Throwable} on every runtime; only {@link #capture(int)} with a
 *       positive bound walks.
 * </ul>
 *
 * <p>The structural optimisations, then, are the caller's to make:
 *
 * <ul>
 *   <li><b>Do not capture at all</b> unless something actually reads the caller — the base's advice
 *       records a deferred request ({@code MethodInvocation#requestCallerCapture}) and walks on the
 *       first read, so an invocation whose hook never asks pays one boolean.
 *   <li><b>Ask for the narrow answer</b> — {@link #firstExternal(String)} rather than {@link
 *       #capture()} when only the caller is wanted.
 *   <li><b>One capture, many views</b> — the scanners take an already-captured array, so a caller
 *       needing a trace as well as a caller pays one walk, not two.
 *   <li><b>Never re-walk per read</b> — cache the result on the object that owns the invocation.
 * </ul>
 *
 * <p><b>Runtime choice.</b> The bounded walk is Java 9+ only ({@code StackWalker}); Java 8 keeps
 * the {@code Throwable} path. Both hand back the same frame sequence (see
 * {@link ThreadStacksWalkerStrategy}), so a caller does not have to know which runtime it is on.
 *
 * @since 1.1.0
 */
public final class ThreadStacks {

  /**
   * Frames that are never "the application" for reporting purposes: reflection and method-handle
   * hops, JDK machinery, and build/test harnesses that appear between a hook and its caller.
   *
   * <p>JDK library frames are treated as intermediaries because advice inlined into a JDK class
   * (the taint runtime weaves {@code java.lang.String}) reports that class as a frame; the developer
   * needs the application line that reached it, not {@code java.lang.String}.
   */
  private static final String[] LIBRARY_PREFIXES = {
    "java.",
    "javax.",
    "jdk.",
    "sun.",
    "com.sun.",
    "net.bytebuddy.",
    "org.junit.",
    "org.testng.",
    "org.junit.platform.commons.",
    "org.opentest4j.",
    "org.mockito.",
    "org.jacoco.",
    // Build harnesses. Not a product concern, but it keeps a test's answer deterministic:
    // without them a scan that skips the test class lands on the Surefire runner instead.
    "org.apache.maven."
  };

  /**
   * The base's own classes that can sit between a hook and the application frame: the deferred
   * caller read, the dispatch holder, the taint bookkeeping, and this utility.
   *
   * <p>Matched exactly (including nested classes), never by package prefix: an application or the
   * base's own test fixtures may legitimately live in the same package tree, and a prefix would
   * hide the real caller — the lesson the base's caller search already had to learn in
   * {@code InterceptorHolder.isAgentFrame}.
   *
   * <p>An array rather than a list: {@link #isInfrastructure(String)} runs once per frame of every
   * scan, and a plain array scan allocates nothing where an iterator over a list does.
   */
  private static final String[] BASE_MACHINERY = {
    "com.github.cc11001100.weavergirl.api.util.ThreadStacks",
    "com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation",
    "com.github.cc11001100.weavergirl.api.taint.TaintBridge",
    "com.github.cc11001100.weavergirl.api.taint.TaintPropagation",
    "com.github.cc11001100.weavergirl.api.taint.TaintConcat",
    "com.github.cc11001100.weavergirl.api.taint.TaintFindings",
    "com.github.cc11001100.weavergirl.api.taint.Taint",
    "com.github.cc11001100.weavergirl.api.taint.CommandExecutionSink",
    "com.github.cc11001100.weavergirl.api.taint.SqlExecutionSink",
    "com.github.cc11001100.weavergirl.core.InterceptorHolder"
  };

  /** The package tree every machinery class lives in; only that prefix reaches the exact match. */
  private static final String WEAVER_GIRL_PREFIX = "com.github.cc11001100.weavergirl.";

  /**
   * Frames walked before a bounded caller search gives up.
   *
   * <p>Deep enough for a real request (a framework stack plus filters is a few hundred frames at
   * worst) and shallow enough that the walk stays flat: the bound is what makes the search cost
   * independent of stack depth. A caller that knows its own stack is deeper can ask for more
   * through {@link #firstExternal(String, int)}.
   */
  private static final int DEFAULT_SEARCH_BUDGET = 256;

  /**
   * The Java 9 backend, or null on Java 8.
   *
   * <p>Loaded reflectively on purpose: this class compiles against Java 8, and {@code StackWalker}
   * does not exist there, so a direct reference could not compile. The backend lives under {@code
   * src/main/java9} and is packaged under {@code META-INF/versions/9}, which a Java 9+ runtime
   * resolves and a Java 8 runtime does not; on Java 8 the lookup fails and every entry point takes
   * its {@code Throwable} path. Resolved once — a missing backend is the normal Java 8 state, not
   * an error worth reporting.
   */
  private static final CaptureStrategy WALKER = loadWalker();

  private ThreadStacks() {}

  /**
   * How this runtime captures frames. Package-private: the implementations live beside {@code
   * ThreadStacks} in the multi-release tree and are not part of the public contract.
   */
  interface CaptureStrategy {
    /** Every frame, stopping at {@code maxDepth} when it is positive. */
    StackTraceElement[] capture(int maxDepth);

    /** The number of frames on the stack. */
    int depth();

    /** The first frame that is neither the target nor infrastructure, within {@code budget}. */
    StackTraceElement firstExternal(String targetClassName, int budget);

    /**
     * The first frame the filter accepts, within {@code budget}; stops walking at the answer.
     *
     * <p>Used by consumers whose skip rule is their own (the core resolves the caller of a woven
     * target by loader, not by name) but still want the bounded walk.
     */
    StackTraceElement firstMatching(FrameFilter filter, int budget);
  }

  /**
   * Resolves the Java 9 backend once.
   *
   * <p>{@code Class.forName} with a null target class and no reflective call: a missing backend is
   * the normal Java 8 state, and this runs from the static initialiser, where a throw would make
   * every entry point unusable.
   */
  private static CaptureStrategy loadWalker() {
    try {
      Class<?> backend =
          Class.forName("com.github.cc11001100.weavergirl.api.util.ThreadStacksWalkerStrategy");
      return (CaptureStrategy) backend.getDeclaredConstructor().newInstance();
    } catch (Throwable unavailable) {
      // Java 8, or an entry the loader did not expose. Neither is an error.
      return null;
    }
  }

  /**
   * The current thread's stack, shallowest first, stopping at {@code maxDepth} frames.
   *
   * <p>Frame 0 is this method itself (both capture paths omit their own helper frames), frame 1 is
   * the caller; the scanners below skip this class by name, so a caller needs no index arithmetic.
   *
   * @param maxDepth the most frames to return, or a non-positive value for all of them
   * @return at most {@code maxDepth} frames, never null
   */
  public static StackTraceElement[] capture(int maxDepth) {
    CaptureStrategy walker = WALKER;
    if (walker != null && maxDepth > 0) {
      // A bounded read: the walker stops at maxDepth frames and never visits the rest. On a deep
      // stack that is the whole win — measured 1.9 µs flat against 28 µs for a full Throwable
      // at 200 frames.
      return walker.capture(maxDepth);
    }
    // A full read. Throwable on every runtime, including Java 9+: it fills the array natively in
    // one pass, while a full StackWalker walk builds each frame through a stream — measured
    // ~1.8–2x slower at both 8 and 200 frames. (A walker also omits Hidden frames — reflection
    // glue — which would make its frame sequence differ from the Java 8 path; one code path per
    // shape keeps every runtime handing back the same array.)
    StackTraceElement[] all = new Throwable().getStackTrace();
    if (maxDepth <= 0 || all.length <= maxDepth) {
      return all;
    }
    return Arrays.copyOf(all, maxDepth);
  }

  /**
   * The first frame the filter accepts, walking from the caller down and stopping at the answer.
   *
   * <p>This is the general form of the caller search: consumers whose notion of "the application's
   * frame" is their own (the core resolves a woven target's caller by class loader, not by name)
   * get the bounded walk without having to re-implement it. The filter must be cheap — it runs once
   * per frame — and must not capture, or the walk it is trying to shorten starts another one.
   *
   * @param filter decides whether a frame is the answer
   * @param budget the most frames to walk, or a non-positive value for the whole stack
   * @return the first matching frame, or null
   */
  public static StackTraceElement firstMatching(FrameFilter filter) {
    return firstMatching(filter, DEFAULT_SEARCH_BUDGET);
  }

  /**
   * The same scan with an explicit frame budget; see {@link #firstMatching(FrameFilter)}.
   *
   * @param filter decides whether a frame is the answer
   * @param budget the most frames to walk, or a non-positive value for the whole stack
   * @return the first matching frame, or null
   */
  public static StackTraceElement firstMatching(FrameFilter filter, int budget) {
    CaptureStrategy walker = WALKER;
    if (walker != null) {
      return walker.firstMatching(filter, budget);
    }
    StackTraceElement[] all = new Throwable().getStackTrace();
    int limit = budget > 0 && budget < all.length ? budget : all.length;
    for (int i = 0; i < limit; i++) {
      if (filter.accept(all[i].getClassName(), all[i].getMethodName())) {
        return all[i];
      }
    }
    return null;
  }

  /**
   * Whether a frame is "the application's" for this consumer.
   *
   * <p>Handed the frame's class and method name rather than a {@code StackTraceElement}: a walk
   * evaluates this once per frame, and handing over an element would mean allocating one per
   * skipped frame — exactly the cost the bounded walk exists to avoid. The element itself is
   * built only for the frame that answers.
   *
   * @since 1.1.0
   */
  public interface FrameFilter {
    /**
     * Whether the frame ends the search.
     *
     * @param className the dotted class name of the frame
     * @param methodName the method name of the frame
     * @return true to answer with this frame
     */
    boolean accept(String className, String methodName);
  }

  /**
   * The current thread's stack, shallowest first.
   *
   * <p>Frame 0 is this method itself, frame 1 is the caller. This walks the whole stack, which on a
   * deep stack is the expensive operation; when only the caller is wanted use {@link
   * #firstExternal(String)} or {@link #externalCaller(String)} instead.
   *
   * @return every frame, never null
   */
  public static StackTraceElement[] capture() {
    // Always the Throwable on a full read: it fills the array natively in one pass, while a full
    // StackWalker walk builds every frame through a stream — measured ~1.8-2x slower at 8 and 200
    // frames. Bounded reads ({@link #capture(int)}) still use the walker, where stopping early is
    // what pays. Frame 0 is this method itself on both paths, so callers see no difference.
    return new Throwable().getStackTrace();
  }

  /**
   * The number of frames on the current thread's stack.
   *
   * <p>On Java 8 this is a full capture (there is no cheaper way to count), so a hot path should
   * prefer a bounded search over this. On Java 9+ it is a walk that only counts, building no
   * frames.
   *
   * @return the depth, including this call's own frame
   */
  public static int depth() {
    // Throwable on every runtime: a counting StackWalker walk costs the same as a Throwable
    // capture at depth (measured 24 µs vs 28 µs at 200 frames) and omits Hidden frames, which
    // would make depth() disagree with {@link #capture()} on the same stack. One path, one number.
    return new Throwable().getStackTrace().length;
  }

  /**
   * The first frame that is neither {@code targetClassName}'s own code nor infrastructure — i.e.
   * the application code that called into the target.
   *
   * <p>This is the hot-path entry point: it stops walking as soon as the answer is found, so its
   * cost does not grow with stack depth. The budget is {@link #DEFAULT_SEARCH_BUDGET} frames; a
   * stack deeper than that (a synthetic recursion probe) needs {@link #firstExternal(String,
   * int)}. Null means no frame within the budget qualified — every one was infrastructure.
   *
   * @param targetClassName the dotted name of the intercepted class, or null to skip only
   *     infrastructure
   * @return the frame, or null when no frame in the budget qualifies
   */
  public static StackTraceElement firstExternal(String targetClassName) {
    return firstExternal(targetClassName, DEFAULT_SEARCH_BUDGET);
  }

  /**
   * The same search with an explicit frame budget.
   *
   * <p>A budget of {@code n} means "consider at most {@code n} frames": a stack whose application
   * frame sits below that depth reports null rather than paying for the walk. Used when a caller
   * knows its own stack is deeper than the default.
   *
   * @param targetClassName the dotted name of the intercepted class, or null
   * @param budget the most frames to walk, or a non-positive value for the whole stack
   * @return the frame, or null
   */
  public static StackTraceElement firstExternal(String targetClassName, int budget) {
    CaptureStrategy walker = WALKER;
    if (walker != null) {
      return walker.firstExternal(targetClassName, budget);
    }
    StackTraceElement[] all = new Throwable().getStackTrace();
    int limit = budget > 0 && budget < all.length ? budget : all.length;
    for (int i = 0; i < limit; i++) {
      StackTraceElement frame = all[i];
      String className = frame.getClassName();
      if (targetClassName != null && className.equals(targetClassName)) {
        continue;
      }
      if (isInfrastructure(className)) {
        continue;
      }
      return frame;
    }
    return null;
  }

  /**
   * The first frame that is neither {@code targetClassName}'s own code nor infrastructure, from
   * frames the caller already captured.
   *
   * <p>Takes the frames from {@link #capture()} so a caller needing a trace as well as a caller
   * pays one walk.
   *
   * @param frames the frames from {@link #capture()}
   * @param targetClassName the dotted name of the intercepted class, or null to skip only
   *     infrastructure
   * @return the frame, or null when every frame is infrastructure
   */
  public static StackTraceElement externalCaller(
      StackTraceElement[] frames, String targetClassName) {
    if (frames == null) {
      return null;
    }
    // Skips are decided by class name, not by a fixed index: an array the caller built, or a
    // helper in between, shifts the depth, and a fixed index then either misses a base frame or
    // eats an application one.
    for (StackTraceElement frame : frames) {
      String className = frame.getClassName();
      if (targetClassName != null && className.equals(targetClassName)) {
        continue;
      }
      if (isInfrastructure(className)) {
        continue;
      }
      return frame;
    }
    return null;
  }

  /**
   * Captures and scans in one call; same contract as {@link #externalCaller(StackTraceElement[],
   * String)} but stops walking at the first answer.
   *
   * @param targetClassName the dotted name of the intercepted class, or null
   * @return the application frame, or null
   */
  public static StackTraceElement externalCaller(String targetClassName) {
    return firstExternal(targetClassName);
  }

  /**
   * Whether a class name is one the scanner skips: the base's own machinery, library
   * infrastructure, or a JDK package.
   *
   * <p>Exposed so a product that keeps its own walk can apply exactly the base's rules instead of
   * re-deriving them.
   *
   * @param className the dotted class name, or null
   * @return true when the frame is not the application's
   */
  public static boolean isInfrastructure(String className) {
    if (className == null || className.isEmpty()) {
      return true;
    }
    // A one-character switch keeps this affordable: it runs once per frame of every scan, and
    // most application packages are ruled out by a single char comparison instead of thirteen
    // startsWith calls. Measured 2.7 ns (jdk-style frame) / 4.7 ns (application frame) per call.
    // (An earlier 21 ns reading was a benchmark artifact, not this method: it was an
    // @Setup(Level.Invocation) counter, which costs about that much on its own.)
    switch (className.charAt(0)) {
      case 'j':
        // "java.", "javax." and "jdk." share the leading 'j'. Narrow by the next character
        // before comparing: an application package that merely starts with 'j' (joda.*,
        // jersey.*) then fails one cheap check instead of three startsWith calls. The order is
        // the frequency on a real stack: java.lang., javax.*, jdk.internal.
        if (className.startsWith("java.")) {
          return true;
        }
        if (className.length() > 4 && className.charAt(3) == 'a') {
          return className.startsWith("javax.");
        }
        return className.length() > 3 && className.charAt(2) == 'k' && className.startsWith("jdk.");
      case 's':
        return className.startsWith("sun.");
      case 'c':
        if (className.startsWith("com.sun.")) {
          return true;
        }
        // Only the base's own tree can be machinery, and only an exact name (or its nested
        // class) is — never a package prefix, see BASE_MACHINERY.
        return className.startsWith(WEAVER_GIRL_PREFIX) && isMachinery(className);
      case 'n':
        return className.startsWith("net.bytebuddy.");
      case 'o':
        // Six prefixes, but they all share "org."; testing that once and then the second
        // word saves five redundant comparisons on a non-matching org.* name — the common
        // case (an org.* application package).
        if (!className.startsWith("org.")) {
          return false;
        }
        return className.startsWith("org.junit.")
            || className.startsWith("org.testng.")
            || className.startsWith("org.opentest4j.")
            || className.startsWith("org.mockito.")
            || className.startsWith("org.jacoco.")
            || className.startsWith("org.apache.maven.");
      default:
        return false;
    }
  }

  /**
   * Whether a class under {@link #WEAVER_GIRL_PREFIX} is one of the base's own machinery classes.
   */
  private static boolean isMachinery(String className) {
    for (String machinery : BASE_MACHINERY) {
      if (className.equals(machinery)) {
        return true;
      }
      // A nested class of a machinery class is machinery; a class that merely shares its prefix
      // (TaintBridgeThing) is not.
      if (className.length() > machinery.length()
          && className.charAt(machinery.length()) == '$'
          && className.startsWith(machinery)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The caller-search frame budget in effect when no explicit budget is given.
   *
   * @return the default budget
   */
  public static int defaultSearchBudget() {
    return DEFAULT_SEARCH_BUDGET;
  }
}
