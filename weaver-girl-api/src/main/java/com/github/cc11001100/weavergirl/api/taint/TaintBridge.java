package com.github.cc11001100.weavergirl.api.taint;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bootstrap-safe taint store. No dependencies outside the JDK, so the same class can be appended to
 * the bootstrap class loader and shared by {@code java.lang.String} advice and application hooks.
 *
 * <p>Tags live on a per-thread stack of request scopes. Capture copies that stack; restore installs
 * the copy; a later restore of the worker's previous snapshot puts the worker's own scopes back.
 *
 * @since 1.0.0
 */
public final class TaintBridge {

  public static final String SINK_COMMAND = "command-execution";
  public static final String SINK_SQL = "sql";
  public static final String PARAMETER_PREFIX = "http.parameter:";
  public static final String HEADER_PREFIX = "http.header:";
  public static final String COOKIE_PREFIX = "http.cookie:";
  public static final String URI_LABEL = "http.uri";
  public static final String PATH_LABEL = "http.path";
  public static final String QUERY_LABEL = "http.query";
  /** Prefix of a request-body source: the body text of a form, JSON or XML request. */
  public static final String BODY_PREFIX = "http.body:";

  /**
   * Test hook: when true, the {@code ProcessBuilder.start} / {@code Runtime.exec} sink advice
   * records the finding but does not actually spawn the process. Set only by tests; a production
   * plugin must leave it false. It is public because the core instrumentation (a different class
   * loader) reads it, but it is not part of the plugin contract.
   */
  public static volatile boolean suppressProcessStart = false;

  /**
   * Whether a refused RASP sink throws instead of answering a zero value.
   *
   * <p>Read by the woven refusal block through this class, which is on the bootstrap loader, so a
   * JDK class carrying the check can resolve it.
   */
  private static volatile boolean blockThrows = false;

  /**
   * Sets whether a refused sink throws.
   *
   * @param enabled true to throw
   */
  public static void setBlockThrows(boolean enabled) {
    blockThrows = enabled;
  }

  /**
   * Whether a refused sink throws.
   *
   * @return true when blocked calls throw
   */
  public static boolean blockThrows() {
    return blockThrows;
  }

  static volatile boolean ready = false;

  private static final SnapshotData EMPTY_SNAPSHOT =
      new SnapshotData(new ArrayList<IdentityHashMap<Object, ArrayList<Range>>>());

  /**
   * The per-thread request scopes, innermost first.
   *
   * <p>Never null: a thread that has not opened a scope yet has an empty deque. That choice is a
   * JIT decision, not a tidiness one. Every taint helper starts with {@code STACK.get()} and
   * branches on {@code stack == null}; a thread that only runs untainted work (startup, health
   * checks, an idle pool thread between requests) compiles those helpers with that branch always
   * taken. HotSpot then looks for the {@code null} path and, finding it never taken, emits a
   * {@code speculate_null_assert} guard for it. The first real request that opens a scope makes
   * every one of those guards fail at once and the method is made not entrant — measured on the
   * first request after four seconds of scope-free startup: {@code lookup}, {@code top},
   * {@code setRanges} and {@code lookupNumber} all deoptimized in the same millisecond.
   * Keeping the deque non-null removes the never-taken branch, so there is nothing to speculate
   * about.
   */
  private static final ThreadLocal<ArrayDeque<Scope>> STACK = new EmptyScopeStack();
  private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<int[]>();

  /** Nesting counter for value rendering: a toString sink reached from a render must not recurse. */
  private static final ThreadLocal<int[]> RENDER_DEPTH = new ThreadLocal<int[]>();

  /**
   * Nesting counter for observer dispatch.
   *
   * <p>An observer is product code, and an IAST observer does real work on the reporting thread.
   * That work can be a sink itself: rendering the finding, parsing the payload, emitting it into a
   * SQL syntax-error path that the JDBC probe observes, and around again. A nested observation that
   * came from the same thread's dispatch reports nothing — the outer dispatch has the flow — which
   * stops that recursion without suppressing a genuine sequential finding (the depth returns to
   * zero before the next call site runs).
   */
  private static final ThreadLocal<int[]> DISPATCH_DEPTH = new ThreadLocal<int[]>();
  /** Frames for command-sink advice. Nested exec/start stay inside the outer frame until exit. */
  private static final ThreadLocal<ArrayDeque<Boolean>> EXEC_FRAMES =
      new ThreadLocal<ArrayDeque<Boolean>>();
  private static final CopyOnWriteArrayList<SinkObserver> OBSERVERS =
      new CopyOnWriteArrayList<SinkObserver>();

  static {
    // The field exists for a caller that reached this class through a loader where the bridge is
    // absent (it is appended to the bootstrap loader, so the app loader resolves a different
    // copy). In this class it is necessarily already true; keep the write so the flag has one
    // home, and keep the read cheap.
    ready = true;
  }

  private TaintBridge() {}

  /** Receives one detail per tainted slice of a sink argument. */
  public interface SinkObserver {
    void onFinding(String sourceLabel, String sinkKind, String argument, int start, int end);
  }

  /**
   * One tainted slice. Public because the bridge is appended to the bootstrap loader while {@link
   * Taint} stays with the application: a package-private type would make {@link
   * Taint#ranges(Object)} fail with {@code IllegalAccessError} across those two loaders.
   *
   * <p>{@code via} names an intermediary that owns the slice when it is not the recorded value
   * itself — the block of a gzip stream whose bytes were later written to an output buffer. A
   * consumer resolving {@code via} reads the intermediary's marks; when the intermediary is gone,
   * the slice falls back to the recorded value, so a stale reference can never lose the flow.
   */
  public static final class Range {
    public final int start;
    public final int end;
    public final String source;
    /** An object whose marks this slice re-exports, or null for a slice of the value itself. */
    public final Object via;

    Range(int start, int end, String source) {
      this(start, end, source, null);
    }

    Range(int start, int end, String source, Object via) {
      this.start = start;
      this.end = end;
      this.source = source;
      this.via = via;
    }
  }

  static final class Scope {
    final IdentityHashMap<Object, ArrayList<Range>> marks =
        new IdentityHashMap<Object, ArrayList<Range>>();
    /**
     * Interned strings read in this scope: the canonical instance is shared process-wide and must
     * never be marked (a mark there would leak into every later request), so the origin is kept
     * beside the identity instead of on it. See {@link #propagateIntern}.
     */
    final IdentityHashMap<Object, ArrayList<Range>> interned =
        new IdentityHashMap<Object, ArrayList<Range>>();
    /**
     * Integral and character primitives seen in this scope, keyed by their value. A primitive is a
     * value, not an identity, so a parsed {@code int} or a {@code char} read out of an array cannot
     * carry a mark itself; the registry says "in this request, the number 10086 came from
     * {@code http.parameter:q}". Two equal numbers in one request are conflated — the documented
     * price of following a primitive at all.
     */
    final HashMap<Long, ArrayList<Range>> numbers = new HashMap<Long, ArrayList<Range>>();
    /** Floating point primitives: their bit patterns share a space of their own. */
    final HashMap<Long, ArrayList<Range>> decimals = new HashMap<Long, ArrayList<Range>>();
    /**
     * Integral values produced by an arithmetic operation over request data (see
     * {@link #tagDerived}). Kept apart from {@link #numbers} because "derived from request data"
     * is a weaker fact than "this number is request data": a sink that would judge a raw number
     * must not treat a hash of it as attacker text.
     */
    final HashMap<Long, ArrayList<Range>> derived = new HashMap<Long, ArrayList<Range>>();
    /**
     * Floating point values produced by an arithmetic operation over request data: the bit
     * pattern is the key, kept apart from {@link #derived}'s integral space.
     */
    final HashMap<Long, ArrayList<Range>> derivedDecimals = new HashMap<Long, ArrayList<Range>>();
    /** Derived objects that re-export an intermediary's marks (a buffer's bytes, a filter stream). */
    final IdentityHashMap<Object, ArrayList<Range>> vias =
        new IdentityHashMap<Object, ArrayList<Range>>();

    /**
     * {@code (value, source)} pairs this request declared safe for one sink family: an encoder that
     * makes the value harmless for XSS but not for SQL marks the pair authoritative for
     * {@code "xss"} only, and the sink check skips that source there while still reporting it
     * elsewhere. Keyed by a small composite id, not by the value alone, because the exemption is
     * per source and a value can carry several.
     */
    final java.util.HashSet<String> exempted = new java.util.HashSet<String>();

    /**
     * Sink reports already emitted in this request, keyed by value identity + source + sink kind.
     *
     * <p>A getter rendered into a log inside a loop is one flow, not one per iteration: without
     * this set a single tainted object printed a million times produces a million findings,
     * floods the exporter and spends the request's time in a callback. Over the cap the set is
     * cleared, so a pathological request cannot grow it without limit.
     */
    final java.util.HashSet<Long> reported = new java.util.HashSet<Long>();

    /** A style-stable id for a {@code (value, source)} pair in this scope. */
    String exemptKey(Object value, String source) {
      return System.identityHashCode(value) + ":" + source;
    }

    /**
     * A cheap {@code (value, source, sink)} key for the de-duplication set.
     *
     * <p>Built from hashes rather than a concatenated string: a getter in a log loop reaches this
     * on every line, and allocating three Strings per line to look them up would dominate what
     * the optimisation saves. A hash collision only means one flow is reported once fewer, never
     * that an application's behaviour changes.
     */
    long reportKey(Object value, String source, String sinkKind) {
      long v = System.identityHashCode(value);
      long src = source == null ? 0 : source.hashCode();
      long sink = sinkKind == null ? 0 : sinkKind.hashCode();
      return (v * 0x9E3779B97F4A7C15L) ^ (src << 24) ^ sink;
    }
    /**
     * Eviction candidates for the per-scope mark cap, keyed by source label.
     *
     * <p>Reclaim must not walk {@code marks.entrySet()}: an {@code IdentityHashMap}'s entry set is
     * one of the JDK classes the bootstrap append has NOT put beside the bridge, and iterating it
     * from a woven advice throws {@code ClassCircularityError}. So the bridge records candidates as
     * they are written (a single-source value is appended here under its label), and only a table
     * already past the cap consults the list. {@link ArrayList} (bootstrap-resolvable) is the only
     * structure used inside the reclaim.
     *
     * <p>{@code null} until the first single-source write; a scope that never reaches the cap
     * never allocates it.
     */
    HashMap<String, ArrayList<Object>> evictable;


    /**
     * Process-unique id, assigned when the scope opens. An exporter de-duplicating per request
     * needs an identity even when the thread has no trace span (a pool worker has a scope but no
     * span); this is it, and it dies with the scope.
     */
    final long id = SCOPE_IDS.incrementAndGet();
  }

  private static final java.util.concurrent.atomic.AtomicLong SCOPE_IDS =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * The per-scope cap on marked values. Zero means unbounded (the default). A mark is an
   * identity-table entry plus a range list — measured ~400 B per distinct value in a servlet
   * request — so a batch job that tags a million strings would cost hundreds of MB inside the
   * application's heap. A deployment sets this cap (the open-iast product does, from its memory
   * budget) and the bridge degrades gracefully: past the cap one reclaim runs (same-source
   * intermediates merge, and the entry at the end of a chain, written by {@link #setRanges}, is
   * never refused), and only when nothing can be merged is a NEW value not marked.
   *
   * @param maxMarksPerScope the cap, or 0 for unbounded
   * @since 1.2.0
   */
  public static void setMaxMarksPerScope(int maxMarksPerScope) {
    MAX_MARKS_PER_SCOPE = maxMarksPerScope > 0 ? maxMarksPerScope : 0;
  }

  /** The cap installed by {@link #setMaxMarksPerScope(int)}, or 0. */
  public static int maxMarksPerScope() {
    return MAX_MARKS_PER_SCOPE;
  }

  /** The cap. volatile: a plugin sets it once at startup, and the advice reads it on every tag. */
  private static volatile int MAX_MARKS_PER_SCOPE = 0;

  /** Whether this scope has already printed its cap notice (one line, not one per value). */
  private static final ThreadLocal<boolean[]> CAP_NOTICE = new CapNotice();

  /**
   * The cap notice's thread-local storage. A named subclass, not an anonymous one: every nested
   * class of the bridge is appended to the bootstrap loader by an explicit resource list, and an
   * anonymous {@code $1}/{@code $2} numbering shifts whenever the file gains or loses another
   * anonymous class ({@link TaintBridgeClasses} has a test that fails on exactly that).
   */
  static final class CapNotice extends ThreadLocal<boolean[]> {
    @Override
    protected boolean[] initialValue() {
      return new boolean[1];
    }
  }

  /**
   * Whether a NEW value may be added to {@code scope} under the cap. A value already in the table
   * always may (it is an update, not growth).
   *
   * <p>Past the cap the answer is not a flat "no": one {@link #reclaimMarkSpace} runs first. A
   * deformation chain ({@code acc = acc + "x"} in a loop) marks one intermediate String per step,
   * all carrying the same source; those intermediates are values the application dropped on the
   * next line, and pinning them is what makes a long chain cost hundreds of MB. Only when nothing
   * can be merged does a new value get refused — and the value at the end of the chain still
   * reaches a sink through {@link #setRanges}, which never refuses a write.
   */
  private static boolean underCap(Scope scope, Object value) {
    int cap = MAX_MARKS_PER_SCOPE;
    if (cap <= 0 || scope.marks.size() < cap) {
      return true;
    }
    if (scope.marks.containsKey(value)) {
      return true;
    }
    if (reclaimMarkSpace(scope, cap)) {
      return true;
    }
    boolean[] noticed = CAP_NOTICE.get();
    if (!noticed[0]) {
      noticed[0] = true;
      System.err.println("[weaver-girl] taint scope reached " + cap
          + " marked values and nothing could be merged; new values are not marked for the rest "
          + "of this request");
    }
    return false;
  }

  /**
   * Cuts {@code scope.marks} back under the cap by folding same-source intermediate values.
   *
   * <p>An append loop ({@code acc = acc + "x"} per iteration) marks one intermediate String per
   * step, and every one of them carries exactly one source label. Those intermediates are values
   * the application dropped on the next line, so most of them can be reclaimed without losing a
   * single source label: the surviving value for each source keeps the label.
   *
   * <p>Only values whose every span names one source are candidates. A value with several sources
   * is never dropped: it is the only place those labels coexist, so dropping it would lose one.
   *
   * <p>The reclaim is bounded: it inspects at most {@code cap / 4 + 64} entries, then stops. It is
   * a graceful degradation, not a guarantee.
   *
   * <p>The candidates are collected first and removed afterwards. Removing during the walk of the
   * same {@code IdentityHashMap} throws {@code ConcurrentModificationException}, which the advice
   * around the call swallows as a degraded marking — i.e. a reclaim that never runs while the
   * message claims a value was dropped.
   *
   * @return true when at least one entry was reclaimed
   */
  private static boolean reclaimMarkSpace(Scope scope, int cap) {
    HashMap<String, ArrayList<Object>> bySource = scope.evictable;
    if (bySource == null || bySource.isEmpty()) {
      return false;
    }
    // Keep one value per source label: the label survives, so a later sink on the surviving value
    // still names the origin. Everything else is a same-source intermediate that can go.
    //
    // The scan is bounded so the reclaim itself can never become the hot path: at most this many
    // source groups per call, and the loop stops as soon as the table is back under the cap.
    int groupsLeft = (cap / 4) + 64;
    for (ArrayList<Object> members : bySource.values()) {
      if (--groupsLeft < 0) {
        break;
      }
      if (members.size() < 2) {
        continue;
      }
      // Drop oldest-first; the newest member stays (a chain's newest intermediate is closest to
      // the value the application still holds).
      while (members.size() > 1) {
        Object candidate = members.remove(0);
        scope.marks.remove(candidate);
        if (scope.marks.size() < cap) {
          return true;
        }
      }
    }
    return scope.marks.size() < cap;
  }

  /** The only source label of a ranges list when every span names that one source, else null. */
  private static String singleSourceOf(ArrayList<Range> ranges) {
    if (ranges == null || ranges.isEmpty()) {
      return null;
    }
    String only = null;
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      String source = range.source;
      if (source == null || source.isEmpty()) {
        return null;
      }
      if (only == null) {
        only = source;
      } else if (!only.equals(source)) {
        return null;
      }
    }
    return only;
  }

  /** How many same-source witnesses one label keeps for eviction before it drops the oldest. */
  private static final int EVICTABLE_WITNESSES = 8;

  /**
   * Records {@code value} as an eviction candidate under its single source label.
   *
   * <p>Only single-source values are candidates: a multi-source value is the sole witness of the
   * coexistence of its labels, so dropping it would lose one. Nothing is recorded once the label's
   * list already holds a value — one witness per label is enough for reclaim to free space.
   */
  private static void rememberEvictable(Scope scope, Object value, ArrayList<Range> ranges) {
    int cap = MAX_MARKS_PER_SCOPE;
    if (cap <= 0) {
      return;
    }
    String single = singleSourceOf(ranges);
    if (single == null) {
      return;
    }
    HashMap<String, ArrayList<Object>> bySource = scope.evictable;
    if (bySource == null) {
      bySource = new HashMap<String, ArrayList<Object>>();
      scope.evictable = bySource;
    }
    ArrayList<Object> group = bySource.get(single);
    if (group == null) {
      group = new ArrayList<Object>(4);
      bySource.put(single, group);
    }
    // Bound the witness list itself: past this many same-source values, older ones are redundant.
    if (group.size() >= EVICTABLE_WITNESSES) {
      group.remove(0);
    }
    group.add(value);
  }

  /**
   * The last resort when {@link #reclaimMarkSpace} cannot make room: drop one entry that carries a
   * single source label which another entry in the table still carries. No source label is lost, so
   * a later sink on the surviving value still names the origin; only a specific intermediate becomes
   * unmarked, which is the documented precision cost of a cap.
   *
   * <p>Returns without doing anything when every entry is multi-source (each is the only witness of
   * some label), which is the case the cap cannot trim without losing a source.
   */
  private static void evictOneRedundantMark(Scope scope) {
    HashMap<String, ArrayList<Object>> bySource = scope.evictable;
    if (bySource == null) {
      return;
    }
    for (ArrayList<Object> members : bySource.values()) {
      if (members.size() < 2) {
        continue;
      }
      // A second same-source value exists: the label is not lost by dropping the older one.
      Object candidate = members.remove(0);
      scope.marks.remove(candidate);
      return;
    }
  }



  /** Deep copy of the scope stack, top scope first. Object keys keep identity. */
  static final class SnapshotData {
    final ArrayList<IdentityHashMap<Object, ArrayList<Range>>> scopes;

    SnapshotData(ArrayList<IdentityHashMap<Object, ArrayList<Range>>> scopes) {
      this.scopes = scopes;
    }
  }

  public static void addObserver(SinkObserver observer) {
    if (observer != null) {
      OBSERVERS.add(observer);
    }
  }

  public static void removeObserver(SinkObserver observer) {
    OBSERVERS.remove(observer);
  }

  /** Re-entrancy guard for advice that runs inside {@code String} / {@code StringBuilder}. */
  public static boolean tryEnter() {
    // `ready` is not checked here: the class cannot be executing a method while its own static
    // initialiser has failed, so the field is necessarily true on every call that reaches this
    // line. Reading a volatile on the hottest path in the engine for a constant was pure cost.
    int[] depth = DEPTH.get();
    if (depth == null) {
      depth = new int[] {0};
      DEPTH.set(depth);
    }
    if (depth[0] > 0) {
      return false;
    }
    depth[0] = 1;
    return true;
  }

  public static void leave() {
    int[] depth = DEPTH.get();
    if (depth != null) {
      depth[0] = 0;
    }
  }

  /**
   * Releases the guard only when this advice frame acquired it. Used on the exception path, where
   * {@code @Advice.Enter} still says whether {@link #tryEnter()} succeeded but nothing else runs.
   *
   * @param entered the value {@link #tryEnter()} returned for this frame
   */
  public static void release(boolean entered) {
    if (entered) {
      leave();
    }
  }

  /**
   * Reference-identity comparison for advice code.
   *
   * <p>Lives here so the inlined advice never compares a {@code String} parameter with {@code ==}
   * directly (a static analyser cannot tell that {@code String.valueOf(Object)} returning the very
   * same instance is exactly what is being tested). {@code Object} parameters keep the identity
   * semantics explicit.
   *
   * @param a first value
   * @param b second value
   * @return true when both refer to the same instance
   */
  public static boolean isSameInstance(Object a, Object b) {
    return a == b;
  }

  /**
   * Opens a command-sink frame and returns whether this frame owns the re-entrancy guard. Nested
   * {@code Runtime.exec} / {@code ProcessBuilder.start} calls see the guard until {@link
   * #endExecObservation()} runs on the way out.
   */
  public static boolean beginExecObservation() {
    boolean entered = tryEnter();
    ArrayDeque<Boolean> frames = EXEC_FRAMES.get();
    if (frames == null) {
      frames = new ArrayDeque<Boolean>();
      EXEC_FRAMES.set(frames);
    }
    frames.addFirst(Boolean.valueOf(entered));
    return entered;
  }

  /** Pops the command-sink frame and releases the guard only if this frame acquired it. */
  public static void endExecObservation() {
    ArrayDeque<Boolean> frames = EXEC_FRAMES.get();
    if (frames == null || frames.isEmpty()) {
      return;
    }
    boolean entered = frames.removeFirst().booleanValue();
    if (frames.isEmpty()) {
      EXEC_FRAMES.remove();
    }
    if (entered) {
      leave();
    }
  }

  public static void openScope() {
    // The deque is never null (see STACK); opening a scope only pushes onto it.
    STACK.get().addFirst(new Scope());
  }

  public static void closeScope() {
    ArrayDeque<Scope> stack = STACK.get();
    if (!stack.isEmpty()) {
      stack.removeFirst();
    }
  }

  /**
   * Mark {@code value} with the source {@code source}. The value itself is marked with
   * {@code [0, length)}; a non-empty boxed number additionally registers its value in the number
   * registry so a later {@code parseInt} of equal text still sees the origin after the box has been
   * re-rendered (a {@code String[]} of digits handed to a parser loses the string identity).
   *
   * @param value the value to mark
   * @param source the origin label
   * @since 1.0.0
   */
  public static void tag(Object value, String source) {
    if (value == null || source == null) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    if (!underCap(top, value)) {
      return;
    }
    int len = value instanceof CharSequence ? ((CharSequence) value).length() : 0;
    ArrayList<Range> ranges = top.marks.get(value);
    if (ranges == null) {
      ranges = new ArrayList<Range>(2);
      top.marks.put(value, ranges);
      ranges.add(new Range(0, len, source));
    } else if (!containsSourceRange(ranges, len, source)) {
      // The same whole-value mark from the same source is one slice, not one per call. A value
      // re-tagged inside a loop (an HTTP capture run again, a propagator that runs on every
      // call) would otherwise grow an unbounded list that every lookup then walks.
      ranges.add(new Range(0, len, source));
    }
    registerBoxedNumber(value, source);
    if (value instanceof CharSequence) {
      registerParsedValues((CharSequence) value, source);
    }
  }

  /** Whether {@code ranges} already holds the whole-value slice from {@code source}. */
  private static boolean containsSourceRange(
      ArrayList<Range> ranges, int length, String source) {
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      if (range.start == 0 && range.end == length && source.equals(range.source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * A tainted string is very often read as a primitive: {@code Integer.parseInt(s)},
   * {@code s.charAt(0)}. Those results are primitives with no
   * identity, so the value's possible readings are registered now, keyed by value. Registering on
   * tag (rather than only when a parser advice sees the text) means a value read through a helper
   * the parser advice cannot attribute still finds its origin.
   */
  private static void registerParsedValues(CharSequence text, String source) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    // Most tagged values are not numbers. A cheap pre-scan avoids materialising and parsing the
    // string on every tag: only a string whose first non-blank character can start a number (or a
    // boolean word, or a single character readable as a code point) is worth the conversion.
    int length = text.length();
    int first = 0;
    while (first < length && Character.isWhitespace(text.charAt(first))) {
      first++;
    }
    if (first >= length) {
      return;
    }
    char head = text.charAt(first);
    boolean maybeNumber =
        (head >= '0' && head <= '9')
            || head == '-' || head == '+' || head == '.'
            || head == 't' || head == 'T' || head == 'f' || head == 'F';
    if (!maybeNumber && length - first > 2) {
      return;
    }
    String value = text.toString().trim();
    if (value.isEmpty() || value.length() > 19) {
      return;
    }
    try {
      Long integral = Long.valueOf(Long.parseLong(value));
      registerNumberValue(top, integral.longValue(), source);
    } catch (NumberFormatException notAnInteger) {
      // Not an integer: the character reading below still applies to single characters.
    }
    if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
      registerNumberValue(top, "true".equalsIgnoreCase(value) ? 1L : 0L, source);
    }
    if (value.length() == 1) {
      registerNumberValue(top, value.charAt(0), source);
    } else if (value.length() <= 2) {
      // A code point beyond the BMP fits in two chars; register it when it decodes to one point.
      int codePoint = Character.codePointAt(value, 0);
      if (Character.charCount(codePoint) == value.length()) {
        registerNumberValue(top, codePoint, source);
      }
    }
  }

  private static void registerNumberValue(Scope scope, long value, String source) {
    Long key = Long.valueOf(value);
    ArrayList<Range> ranges = scope.numbers.get(key);
    if (ranges == null) {
      ranges = new ArrayList<Range>();
      scope.numbers.put(key, ranges);
    }
    if (!hasLabel(ranges, source)) {
      ranges.add(new Range(0, 0, source));
    }
  }

  /**
   * A tainted <em>string</em> that parses to a number puts the number's value into the registry:
   * application code routinely takes a parameter, parses it to {@code int}/{@code long}, and then
   * re-renders the number, at which point the string identity is gone. Registering the parsed value
   * is what lets the type-completeness flow survive.
   *
   * @param text the tainted text
   * @param source the origin label
   * @since 1.0.0
   */
  public static void tagNumberText(CharSequence text, String source) {
    if (text == null || source == null) {
      return;
    }
    Long integral = parseIntegral(text);
    if (integral != null) {
      ArrayDeque<Scope> stack = STACK.get();
      Scope top = stack.isEmpty() ? null : stack.peekFirst();
      if (top != null) {
        ArrayList<Range> ranges = top.numbers.get(integral);
        if (ranges == null) {
          ranges = new ArrayList<Range>();
          top.numbers.put(integral, ranges);
        }
        if (!hasLabel(ranges, source)) {
          ranges.add(new Range(0, 0, source));
        }
      }
    }
  }

  /**
   * If {@code value} is an integral wrapper ({@link Integer}/{@link Long}/{@link Short}/
   * {@link Byte}/{@link Character}), record its value in the number registry so a later
   * {@code String.valueOf} or comparison still finds the origin. Kept private: callers use
   * {@link #tag} or {@link #tagNumberText}.
   */
  private static void registerBoxedNumber(Object value, String source) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    Long key = null;
    HashMap<Long, ArrayList<Range>> table = null;
    if (value instanceof Integer || value instanceof Long || value instanceof Short
        || value instanceof Byte) {
      key = Long.valueOf(((Number) value).longValue());
      table = top.numbers;
    } else if (value instanceof Character) {
      key = Long.valueOf(((Character) value).charValue());
      table = top.numbers;
    } else if (value instanceof Boolean) {
      key = Long.valueOf(((Boolean) value).booleanValue() ? 1L : 0L);
      table = top.numbers;
    }
    if (key == null || table == null) {
      return;
    }
    ArrayList<Range> ranges = table.get(key);
    if (ranges == null) {
      ranges = new ArrayList<Range>();
      table.put(key, ranges);
    }
    if (!hasLabel(ranges, source)) {
      ranges.add(new Range(0, 0, source));
    }
  }

  private static Long parseIntegral(CharSequence text) {
    int n = text.length();
    if (n == 0 || n > 20) {
      return null;
    }
    int i = 0;
    boolean negative = false;
    if (text.charAt(0) == '-' || text.charAt(0) == '+') {
      negative = text.charAt(0) == '-';
      i = 1;
      if (n == 1) {
        return null;
      }
    }
    long value = 0;
    for (; i < n; i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return null;
      }
      value = value * 10 + (c - '0');
    }
    return Long.valueOf(negative ? -value : value);
  }

  /** Whether this thread currently has a request scope. A cheap gate before doing any work. */
  public static boolean hasScope() {
    return !STACK.get().isEmpty();
  }

  /**
   * The id of the innermost scope open on this thread, or 0 when none is. Stable for the scope's
   * life and different for every request, so an exporter can de-duplicate within one request
   * without a trace id.
   *
   * @since 1.0.0
   */
  public static long currentScopeId() {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return 0L;
    }
    return stack.peekFirst().id;
  }

  public static boolean isTainted(Object value) {
    return hasAnyMark(value);
  }

  /**
   * Whether {@code value} carries any mark at all, without building the merged slice list.
   *
   * <p>{@code lookup} allocates an {@code ArrayList} and copies every scope's ranges even when one
   * table has a hit. This runs on the hot path of every taint check - a {@code toString}, every
   * string operation, every argument of every sink - so the allocation is avoided: one
   * {@code IdentityHashMap} probe per scope answers the question.
   */
  public static boolean hasAnyMark(Object value) {
    if (value == null) {
      return false;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return false;
    }
    // Fast path for the common shape: one request scope. The enhanced-for iterator would allocate
    // one object on every taint check; peekFirst does not. Nested scopes (a servlet filter opening
    // one inside another) fall through to the full walk.
    if (stack.size() == 1) {
      Scope only = stack.peekFirst();
      return only != null
          && (hasRange(only.marks.get(value))
              || hasRange(only.interned.get(value))
              || hasRange(only.vias.get(value)));
    }
    for (Scope scope : stack) {
      if (hasRange(scope.marks.get(value))
          || hasRange(scope.interned.get(value))
          || hasRange(scope.vias.get(value))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasRange(ArrayList<Range> ranges) {
    return ranges != null && !ranges.isEmpty();
  }

  public static boolean hasSource(Object value, String source) {
    if (source == null) {
      return false;
    }
    ArrayList<Range> ranges = lookup(value);
    if (ranges == null) {
      return false;
    }
    for (int i = 0; i < ranges.size(); i++) {
      if (source.equals(ranges.get(i).source)) {
        return true;
      }
    }
    return false;
  }

  public static List<String> sources(Object value) {
    LinkedHashSet<String> labels = new LinkedHashSet<String>();
    ArrayList<Range> ranges = lookup(value);
    if (ranges != null) {
      for (int i = 0; i < ranges.size(); i++) {
        labels.add(ranges.get(i).source);
      }
    }
    return new ArrayList<String>(labels);
  }

  /**
   * Adds every source label marked on this thread's open scopes to {@code into}.
   *
   * <p>Lives on the bridge because the scope table does: the labels describe what this thread's
   * request carried, regardless of which value first recorded them. The input is a
   * {@code LinkedHashSet}, so the caller gets first-seen order for a stable digest.
   *
   * @param into the set to fill
   */
  public static void collectCurrentScopeLabels(Set<String> into) {
    if (into == null) {
      return;
    }
    ArrayDeque<Scope> scopes = STACK.get();
    if (scopes.isEmpty()) {
      return;
    }
    for (Scope scope : scopes) {
      collectScopeLabels(scope.marks, into);
      collectScopeLabels(scope.interned, into);
    }
  }

  private static void collectScopeLabels(
      IdentityHashMap<Object, ArrayList<Range>> table, Set<String> into) {
    for (ArrayList<Range> ranges : table.values()) {
      if (ranges == null) {
        continue;
      }
      for (int i = 0; i < ranges.size(); i++) {
        Range range = ranges.get(i);
        if (range != null && range.source != null) {
          into.add(range.source);
        }
      }
    }
  }

  /**
   * Drop every mark for {@code value} on this thread. This is what a sanitiser hook calls after it
   * has proved the value can no longer carry an injection payload.
   *
   * @return true when at least one mark was removed
   */
  public static boolean clear(Object value) {
    if (value == null) {
      return false;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return false;
    }
    boolean removed = false;
    for (Scope scope : stack) {
      if (scope.marks.remove(value) != null) {
        removed = true;
      }
    }
    return removed;
  }

  /**
   * Drop the marks for {@code value} that carry {@code source}, leaving other sources in place.
   *
   * @return true when at least one mark was removed
   */
  public static boolean clear(Object value, String source) {
    if (value == null || source == null) {
      return false;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return false;
    }
    boolean removed = false;
    for (Scope scope : stack) {
      ArrayList<Range> ranges = scope.marks.get(value);
      if (ranges == null) {
        continue;
      }
      for (int i = ranges.size() - 1; i >= 0; i--) {
        if (source.equals(ranges.get(i).source)) {
          ranges.remove(i);
          removed = true;
        }
      }
      if (ranges.isEmpty()) {
        scope.marks.remove(value);
      }
    }
    return removed;
  }

  /**
   * Merged ranges of {@code value} across this thread's scopes. Public for the same reason {@link
   * Range} is: {@link Taint} may live in a different loader from this bootstrap copy.
   */
  public static ArrayList<Range> lookup(Object value) {
    if (value == null) {
      return null;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Range> merged = null;
    for (Scope scope : stack) {
      ArrayList<Range> found = scope.marks.get(value);
      if (found != null && !found.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(found);
      }
      // An interned string carries its origin beside its identity, not on it; read it here so a
      // sink sees the pool entry as tainted for the request that interned it.
      ArrayList<Range> inherited = scope.interned.get(value);
      if (inherited != null && !inherited.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(inherited);
      }
      ArrayList<Range> linked = scope.vias.get(value);
      if (linked != null && !linked.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(linked);
      }
    }
    return resolveVia(merged);
  }

  /**
   * A slice recorded {@code via} an intermediary is answered from the intermediary's current
   * marks, projected onto the slice's own interval. When the intermediary can no longer be read
   * (the stream block was discarded), the original slice is kept rather than dropped: the flow
   * outlives the carrier, which is what a stored/streamed value needs.
   */
  private static ArrayList<Range> resolveVia(ArrayList<Range> merged) {
    if (merged == null) {
      return null;
    }
    boolean any = false;
    for (int i = 0; i < merged.size(); i++) {
      if (merged.get(i).via != null) {
        any = true;
        break;
      }
    }
    if (!any) {
      return merged;
    }
    ArrayList<Range> out = new ArrayList<Range>(merged.size());
    for (int i = 0; i < merged.size(); i++) {
      Range range = merged.get(i);
      if (range.via == null) {
        out.add(range);
        continue;
      }
      ArrayList<Range> inner = lookup(range.via);
      if (inner == null || inner.isEmpty()) {
        out.add(new Range(range.start, range.end, range.source));
        continue;
      }
      int offset = range.start;
      int span = range.end - range.start;
      for (int j = 0; j < inner.size(); j++) {
        Range child = inner.get(j);
        if (child.end > child.start) {
          // A sliced intermediary: project its window onto the link's own interval.
          int start = offset + Math.max(0, child.start);
          int end = offset + Math.max(child.start, Math.min(child.end, span));
          if (start < end) {
            out.add(new Range(start, end, child.source));
          }
        } else if (span > 0) {
          // A whole-object mark on the intermediary covers the whole linked window.
          out.add(new Range(offset, offset + span, child.source));
        } else {
          // Both sides are whole-object (a byte[] buffer linked to a byte[] result): the derived
          // value is tainted as a whole object, which is what a zero-length range means.
          out.add(new Range(offset, offset, child.source));
        }
      }
    }
    return out;
  }

  static void setRanges(Object value, ArrayList<Range> ranges) {
    // The scope is fetched on the call site, not through top(): top() returns null when the stack
    // is empty, and C2 compiles a request-free startup with "the result is always null". The first
    // populated request then hits a null_assert_or_unreached0 trap (measured: this method made
    // not entrant in the same millisecond the first scope opened). isEmpty() + peekFirst() gives
    // the compiler the non-null fact directly instead of a nullable parameter it has to trust.
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null) {
      return;
    }
    Scope top = stack.peekFirst();
    if (ranges == null || ranges.isEmpty()) {
      top.marks.remove(value);
      return;
    }
    // A deformation chain writes one intermediate value per step through here (append/concat/sub
    // advice), and without a cap on this entry the intermediates are exactly what pins hundreds of
    // MB in a long chain (measured: 30k appends retained 446 MB after a full GC). This entry is
    // still not allowed to REJECT the write — the value at the end of a chain must reach a sink —
    // so the cap is enforced by reclaiming (same-source intermediates merge) and, only when
    // reclaim cannot make room, by evicting the least likely-needed mark: one that carries one
    // source whose label another entry still carries.
    int cap = MAX_MARKS_PER_SCOPE;
    if (cap > 0 && top.marks.size() >= cap && !top.marks.containsKey(value)) {
      if (!reclaimMarkSpace(top, cap)) {
        evictOneRedundantMark(top);
      }
    }
    top.marks.put(value, ranges);
    rememberEvictable(top, value, ranges);
  }

  /**
   * Replace the ranges of a mutable value (a {@code StringBuilder} after {@code delete},
   * {@code insert}, {@code replace}, {@code setLength} or {@code reverse}) with a recomputed set.
   * The old entry is dropped from every scope first, so an inherited range cannot survive in an
   * outer scope and reappear with stale offsets.
   */
  static void rewriteRanges(Object value, ArrayList<Range> ranges) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null) {
      return;
    }
    for (Scope scope : stack) {
      scope.marks.remove(value);
    }
    if (ranges != null && !ranges.isEmpty()) {
      stack.peekFirst().marks.put(value, ranges);
    }
  }

  /**
   * Replace a value's slices with {@code ranges}, folding and capping them first.
   *
   * <p>The bounded counterpart of {@link #setRanges}: a helper that can legitimately produce more
   * spans than {@link #MAX_RANGES_PER_VALUE} (a {@code repeat} of a many-sliced value lays every
   * slice down once per copy) must not put an unbounded list in the scope. Same-source touching
   * spans fold first; only then is the hard cap applied, preferring the widest spans, so
   * tainted-ness and the overall coverage are kept while the count stays bounded.
   */
  static void setRangesBounded(Object value, ArrayList<Range> ranges) {
    if (ranges != null && ranges.size() > MAX_RANGES_PER_VALUE) {
      ArrayList<Range> folded = foldSameSource(ranges);
      ranges = folded.size() > MAX_RANGES_PER_VALUE ? coalesce(folded) : folded;
    }
    setRanges(value, ranges);
  }

  /**
   * The most ranges kept on one value before they are coalesced. This is the ASan lesson applied
   * to intervals: the shadow is bounded. A statement or JSON body assembled from many request
   * parts otherwise accumulates one slice per part forever, which both slows every later lookup and
   * floods the sink report. Merging only runs once the cap is exceeded, so ordinary values keep
   * the exact slices they always had.
   */
  /**
   * How many sink reports one request may remember for de-duplication.
   *
   * <p>Past this the set is cleared: a request with more distinct flows than any report can show
   * keeps reporting correctly, at the price of re-reporting an earlier pair. Unbounded growth
   * would be a memory leak in a long-lived request scope.
   */
  public static final int MAX_REPORTED_PER_SCOPE = 4096;

  static final int MAX_RANGES_PER_VALUE = 64;

  static void addRanges(Object value, ArrayList<Range> ranges) {
    // Same shape as setRanges: fetch the stack, reject the empty one, then peekFirst(), so the
    // non-null fact reaches the compiler rather than a nullable top() it can speculate against.
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null || ranges == null || ranges.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.marks.get(value);
    if (existing == null) {
      top.marks.put(value, ranges);
      return;
    }
    // Merge the new ranges into the existing list BEFORE folding: folding must see both, or a new
    // range lands after the fold and a later fold never touches it.
    existing.addAll(ranges);
    // Same-source folding: a source that grows in touching runs folds into one span as it is
    // appended, so a long value built from one request value never accumulates one span per append.
    ArrayList<Range> folded = foldSameSource(existing);
    // Many distinct sources can still exceed the hard cap; then keep the widest spans only.
    if (folded.size() > MAX_RANGES_PER_VALUE) {
      folded = coalesce(folded);
    }
    top.marks.put(value, folded);
  }

  /**
   * Collapse touching or overlapping ranges of one source into one span without sorting the whole
   * list: walk the ranges and merge into a small source-indexed table. Below ~2 ranges there is
   * nothing to do. This is the "fingerprint the source" half of bounded amplification — a long
   * string assembled from one request value keeps one span per source instead of one per append.
   */
  static ArrayList<Range> foldSameSource(ArrayList<Range> ranges) {
    ArrayList<Range> out = new ArrayList<Range>(ranges.size());
    // A tiny open-addressed table from source to the index of its current run in `out`.
    HashMap<String, Integer> bySource = new HashMap<String, Integer>();
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      if (range.source == null || range.start >= range.end) {
        continue;
      }
      Integer at = bySource.get(range.source);
      if (at == null) {
        bySource.put(range.source, out.size());
        out.add(range);
        continue;
      }
      int index = at.intValue();
      Range current = out.get(index);
      // Merge only into the most recent run of this source. Ranges are produced in append order,
      // so a source that recurs later gets a new run; that keeps the fold from claiming a span it
      // does not cover (the gap between runs stays clean).
      if (range.start <= current.end) {
        out.set(index, new Range(current.start, Math.max(current.end, range.end), current.source));
      } else {
        // The same source reappears after clean text: start a new run (keep both spans).
        out.add(range);
        // Point the table at the new run so later touching ranges merge into it.
        bySource.put(range.source, out.size() - 1);
      }
    }
    return out;
  }

  /**
   * The range orders {@link #coalesce} uses. Named nested types, not anonymous ones, for the same
   * reason {@link EmptyScopeStack} is named: every nested class of the bridge is appended to the
   * bootstrap loader by an explicit resource list, and an anonymous {@code $1}/{@code $2} numbering
   * shifts whenever the file gains or loses another anonymous class.
   */
  private static final BySourceThenWindow BY_SOURCE_THEN_WINDOW = new BySourceThenWindow();

  private static final WidestFirst WIDEST_FIRST = new WidestFirst();

  private static final ByWindow BY_WINDOW = new ByWindow();

  /** Source first, then start, then end: the order {@link #coalesce}'s run-folding expects. */
  static class BySourceThenWindow implements java.util.Comparator<Range> {
    @Override
    public int compare(Range a, Range b) {
      String sa = a.source == null ? "" : a.source;
      String sb = b.source == null ? "" : b.source;
      int s = sa.compareTo(sb);
      if (s != 0) {
        return s;
      }
      if (a.start != b.start) {
        return a.start - b.start;
      }
      return a.end - b.end;
    }
  }

  /** Widest span first, which is the order that keeps the most coverage under the cap. */
  static class WidestFirst implements java.util.Comparator<Range> {
    @Override
    public int compare(Range a, Range b) {
      int sa = a.end - a.start;
      int sb = b.end - b.start;
      if (sa != sb) {
        return sb - sa;
      }
      return a.start - b.start;
    }
  }

  /** Start then end: the natural reading order of the surviving spans. */
  static class ByWindow implements java.util.Comparator<Range> {
    @Override
    public int compare(Range a, Range b) {
      return a.start != b.start ? a.start - b.start : a.end - b.end;
    }
  }

  /**
   * Fold touching or overlapping ranges of one source into one span and keep at most
   * {@link #MAX_RANGES_PER_VALUE}, preferring the widest. Tainted-ness is unchanged (the same
   * source still covers a superset of characters); only the exact slice boundaries relax, and only
   * for values that already carried more slices than any report can show.
   */
  static ArrayList<Range> coalesce(ArrayList<Range> ranges) {
    ArrayList<Range> sorted = new ArrayList<Range>(ranges);
    java.util.Collections.sort(sorted, BY_SOURCE_THEN_WINDOW);
    ArrayList<Range> out = new ArrayList<Range>(sorted.size());
    String current = null;
    int runStart = 0;
    int runEnd = 0;
    boolean open = false;
    for (Range range : sorted) {
      if (open
          && range.source != null
          && range.source.equals(current)
          && range.start <= runEnd) {
        if (range.end > runEnd) {
          runEnd = range.end;
        }
        continue;
      }
      if (open) {
        out.add(new Range(runStart, runEnd, current));
      }
      current = range.source;
      runStart = range.start;
      runEnd = range.end;
      open = true;
    }
    if (open) {
      out.add(new Range(runStart, runEnd, current));
    }
    if (out.size() <= MAX_RANGES_PER_VALUE) {
      return out;
    }
    // Prefer the widest spans: a shipped report cannot show thousands of slices anyway.
    java.util.Collections.sort(out, WIDEST_FIRST);
    ArrayList<Range> kept = new ArrayList<Range>(out.subList(0, MAX_RANGES_PER_VALUE));
    java.util.Collections.sort(kept, BY_WINDOW);
    return kept;
  }

  public static void emit(String sinkKind, String argument) {
    emitValue(sinkKind, argument);
  }

  /**
   * Sink entry for any value, not just strings. Non-{@link CharSequence} values are tagged as a
   * whole object at capture time ({@code [0,0)}), so their rendered text is reported as the slice.
   */
  /**
   * Whether any sink observer is registered.
   *
   * <p>A caller that would otherwise render a value to text before calling {@link #emitValue}
   * checks this first: with no observer the render is pure cost, and in a block-only deployment
   * (RASP that does not report) there never is one.
   *
   * @return true when at least one observer is registered
   * @since 1.0.0
   */
  public static boolean hasObservers() {
    return !OBSERVERS.isEmpty();
  }

  public static void emitValue(String sinkKind, Object value) {
    if (sinkKind == null || value == null) {
      return;
    }
    // Cheap gate first: with no subscriber a sink is pure overhead on the application's thread.
    // An IAST/RASP deployment always registers one; a trace-only deployment registers none and
    // pays nothing for the sink checks woven into every method.
    if (OBSERVERS.isEmpty()) {
      return;
    }
    ArrayList<Range> ranges = lookup(value);
    if (ranges == null || ranges.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    Scope scope = stack.isEmpty() ? null : stack.peekFirst();
    if (scope != null && allSourcesReported(scope, sinkKind, value, ranges)) {
      // Every flow of this value for this sink was already reported in this request. Skip the
      // render entirely: that is the difference between a getter in a log loop costing one
      // report and costing one per line.
      return;
    }
    // Rendering the value runs the object's own toString, which application code supplies. Two
    // hazards, both handled here:
    //  - a toString that throws must not turn an observation into a crash (fall back to identity);
    //  - a toString that is itself a sink would recurse. The render depth stops it: a nested emit
    //    during a render reports nothing, and the outer call still does.
    int[] nesting = RENDER_DEPTH.get();
    if (nesting != null && nesting[0] > 0) {
      return;
    }
    if (nesting == null) {
      nesting = new int[] {0};
      RENDER_DEPTH.set(nesting);
    }
    nesting[0]++;
    String argument;
    try {
      argument = String.valueOf(value);
    } catch (Throwable unrenderable) {
      argument = value.getClass().getName();
    } finally {
      nesting[0]--;
    }
    int length = argument.length();
    boolean textual = value instanceof CharSequence;
    ArrayList<Range> slices = new ArrayList<Range>();
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      int start = textual ? range.start : 0;
      int end = textual ? range.end : length;
      start = Math.max(0, Math.min(start, length));
      end = Math.max(0, Math.min(end, length));
      if (range.source == null || start >= end) {
        continue;
      }
      if (scope != null
          && scope.exempted.contains(sinkKind + "|" + scope.exemptKey(value, range.source))) {
        // The request declared this value safe for this sink family from this source.
        continue;
      }
      Range slice = new Range(start, end, range.source);
      if (!containsSlice(slices, slice)) {
        slices.add(slice);
      }
    }
    for (int s = 0; s < slices.size(); s++) {
      Range slice = slices.get(s);
      // One report per (value, source, sink) in this request. A getter rendered in a loop is one
      // flow; without this a single tainted object printed N times reports N findings.
      if (scope != null) {
        long key = scope.reportKey(value, slice.source, sinkKind);
        if (!scope.reported.add(key)) {
          continue;
        }
        if (scope.reported.size() > MAX_REPORTED_PER_SCOPE) {
          scope.reported.clear();
        }
      }
      // A dispatch already running on this thread means the observer's own work reached a sink.
      // Reporting it would recurse (an IAST observer's reporting path can itself touch a woven
      // sink); the outer call has the flow and reports it.
      int[] dispatchDepth = DISPATCH_DEPTH.get();
      if (dispatchDepth != null && dispatchDepth[0] > 0) {
        continue;
      }
      if (dispatchDepth == null) {
        dispatchDepth = new int[] {0};
        DISPATCH_DEPTH.set(dispatchDepth);
      }
      dispatchDepth[0]++;
      try {
        for (int i = 0; i < OBSERVERS.size(); i++) {
          try {
            OBSERVERS.get(i)
                .onFinding(slice.source, sinkKind, argument, slice.start, slice.end);
          } catch (Throwable ignored) {
            // A subscriber must not break the sink hook.
          }
        }
      } finally {
        dispatchDepth[0]--;
      }
    }
  }

  /**
   * Whether every source on {@code value} has already produced a report for this sink in this
   * request.
   *
   * <p>Checked before the value is rendered, so the common "same object printed again" case costs
   * a set lookup instead of a {@code toString} plus a slice walk.
   */
  private static boolean allSourcesReported(
      Scope scope, String sinkKind, Object value, ArrayList<Range> ranges) {
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      if (range.source == null) {
        continue;
      }
      if (!scope.reported.contains(scope.reportKey(value, range.source, sinkKind))) {
        return false;
      }
    }
    return true;
  }

  private static boolean containsSlice(ArrayList<Range> slices, Range range) {
    for (int i = 0; i < slices.size(); i++) {
      Range kept = slices.get(i);
      if (kept.start == range.start
          && kept.end == range.end
          && range.source.equals(kept.source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Declares {@code value}'s flow from {@code source} harmless for {@code sinkKind} only.
   *
   * <p>An encoder makes a value safe for one context and not another: HTML-escaping prevents XSS
   * but leaves SQL injection intact. A sink check consults this and skips the pair for that one
   * sink kind; every other sink still sees the flow. The exemption dies with the request scope,
   * like every other mark.
   *
   * @param value the value the encoder produced
   * @param source the source label the exemption applies to
   * @param sinkKind the sink family the value is safe for
   * @return true when the pair was recorded
   */
  public static boolean exemptFromSink(Object value, String source, String sinkKind) {
    if (value == null || source == null || sinkKind == null) {
      return false;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return false;
    }
    Scope top = stack.peekFirst();
    // The key carries the sink kind as well: the pair is safe for THIS family, and another sink
    // must still report. Store kind + pair so the check in emitValue is one lookup.
    top.exempted.add(sinkKind + "|" + top.exemptKey(value, source));
    return true;
  }

  public static Object emptySnapshot() {
    return EMPTY_SNAPSHOT;
  }

  /**
   * {@code String.intern()} holds the original string's sources.
   *
   * <p>The JVM interns the pool entry, not the new string: {@code new String(raw).intern()}
   * returns the canonical instance, which was created (and possibly stored in the pool) before the
   * request. Writing slices onto that instance would leak one request's taint into every other
   * request that touches the same literal, so the canonical instance is never marked. Instead a
   * derived object-level mark says "whoever received this text through {@code intern} inherits the
   * argument's origin", and the string constant pool resolves the identity of the canonical
   * instance. The mark is looked up by the result's text, so a pool entry interned once grows a
   * second reader correctly without being mutated itself.
   *
   * @param result the value {@code intern} returned (the canonical instance)
   * @param source the string whose sources it carries
   * @since 1.0.0
   */
  public static void propagateIntern(String result, String source) {
    if (result == null || source == null) {
      return;
    }
    List<String> labels = sources(source);
    if (labels.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> inherited = top.interned.get(result);
    if (inherited == null) {
      inherited = new ArrayList<Range>();
      top.interned.put(result, inherited);
    }
    int length = result.length();
    for (int i = 0; i < labels.size(); i++) {
      String label = labels.get(i);
      boolean seen = false;
      for (int j = 0; j < inherited.size(); j++) {
        if (label.equals(inherited.get(j).source)) {
          seen = true;
          break;
        }
      }
      if (!seen) {
        inherited.add(new Range(0, length, label));
      }
    }
  }

  /**
   * Register that a primitive {@code value} is request data, for the rest of this request.
   *
   * <p>A primitive is a value and the JVM copies it on every assignment, so it has no identity to
   * carry a mark. The registry keys on the value itself: after a parser turns a tainted string into
   * an {@code int}, re-rendering that same number or comparing it back to a Text node keeps the
   * origin. Equal numbers from two parameters share one bucket within a request (see {@link
   * #tagNumber}); the registry is per-scope, so nothing leaks across requests.
   *
   * @param value the primitive's numeric value
   * @param source the origin labels it carries
   * @since 1.0.0
   */
  public static void tagNumber(long value, List<String> source) {
    if (source == null || source.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.numbers.get(Long.valueOf(value));
    if (existing == null) {
      existing = new ArrayList<Range>();
      top.numbers.put(Long.valueOf(value), existing);
    }
    for (int i = 0; i < source.size(); i++) {
      String label = source.get(i);
      if (label != null && !hasLabel(existing, label)) {
        existing.add(new Range(0, 0, label));
      }
    }
  }

  /**
   * {@link #tagNumber} for floating point values; {@code doubleToLongBits} separates the value's
   * bit pattern from the integral registry's key space.
   *
   * @param bits {@code Double.doubleToLongBits(value)} or {@code Float.floatToIntBits(value)}
   * @param source the origin labels it carries
   * @since 1.0.0
   */
  public static void tagDecimal(long bits, List<String> source) {
    if (source == null || source.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.decimals.get(Long.valueOf(bits));
    if (existing == null) {
      existing = new ArrayList<Range>();
      top.decimals.put(Long.valueOf(bits), existing);
    }
    for (int i = 0; i < source.size(); i++) {
      String label = source.get(i);
      if (label != null && !hasLabel(existing, label)) {
        existing.add(new Range(0, 0, label));
      }
    }
  }

  /**
   * Registers that an integral value was <em>derived</em> from a value registered here by an
   * arithmetic operation (a hash of a hash code, a length plus one).
   *
   * <p>Bytes have no identity, but JVM code treats an operand of {@code + - * / % ^} as a value:
   * the instruction checker can ask whether the source was derived from request data on the same
   * instruction. This records the fact once, keyed on the value like {@link #tagNumber} — it is
   * not a claim that the value <em>is</em> request text, only that it descended from it.
   *
   * @param value the primitive's numeric value
   * @param source the origin labels it derives from
   * @since 1.1.0
   */
  public static void tagDerived(long value, List<String> source) {
    if (source == null || source.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.derived.get(Long.valueOf(value));
    if (existing == null) {
      existing = new ArrayList<Range>();
      top.derived.put(Long.valueOf(value), existing);
    }
    for (int i = 0; i < source.size(); i++) {
      String label = source.get(i);
      if (label != null && !hasLabel(existing, label)) {
        existing.add(new Range(0, 0, label));
      }
    }
  }

  /**
   * The sources an integral value was derived from, or null. Deliberately separate from
   * {@link #lookupNumber}: a derived value is tracked for a follow-up operation, but it is not
   * itself "request data" for a sink check.
   *
   * @param value the primitive's value
   * @return the labels as ranges ({@code [0,0)}), or null
   * @since 1.1.0
   */
  public static ArrayList<Range> lookupDerived(long value) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Range> merged = null;
    Long key = Long.valueOf(value);
    for (Scope scope : stack) {
      ArrayList<Range> found = scope.derived.get(key);
      if (found != null && !found.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(found);
      }
    }
    return merged;
  }

  /**
   * {@link #tagDerived} for floating point values: {@code doubleToLongBits} separates the key
   * space, exactly as the plain decimal registry does.
   *
   * @param bits the value's bit pattern
   * @param source the origin labels it derives from
   * @since 1.1.0
   */
  public static void tagDerivedDecimal(long bits, List<String> source) {
    if (source == null || source.isEmpty()) {
      return;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.derivedDecimals.get(Long.valueOf(bits));
    if (existing == null) {
      existing = new ArrayList<Range>();
      top.derivedDecimals.put(Long.valueOf(bits), existing);
    }
    for (int i = 0; i < source.size(); i++) {
      String label = source.get(i);
      if (label != null && !hasLabel(existing, label)) {
        existing.add(new Range(0, 0, label));
      }
    }
  }

  /**
   * The sources a floating point value was derived from, or null.
   *
   * @param bits the value's bit pattern
   * @return the labels as ranges ({@code [0,0)}), or null
   * @since 1.1.0
   */
  public static ArrayList<Range> lookupDerivedDecimal(long bits) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Range> merged = null;
    Long key = Long.valueOf(bits);
    for (Scope scope : stack) {
      ArrayList<Range> found = scope.derivedDecimals.get(key);
      if (found != null && !found.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(found);
      }
    }
    return merged;
  }

  /**
   * The sources registered for an integral value on this thread, or null.
   *
   * @param value the primitive's value
   * @return the labels as ranges ({@code [0,0)}), or null when the value was never tainted
   * @since 1.0.0
   */
  public static ArrayList<Range> lookupNumber(long value) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Range> merged = null;
    Long key = Long.valueOf(value);
    for (Scope scope : stack) {
      ArrayList<Range> found = scope.numbers.get(key);
      if (found != null && !found.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(found);
      }
    }
    return merged;
  }

  /**
   * The sources registered for a floating point bit pattern on this thread, or null.
   *
   * @param bits the value's bit pattern
   * @return the labels as ranges ({@code [0,0)}), or null
   * @since 1.0.0
   */
  public static ArrayList<Range> lookupDecimal(long bits) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Range> merged = null;
    Long key = Long.valueOf(bits);
    for (Scope scope : stack) {
      ArrayList<Range> found = scope.decimals.get(key);
      if (found != null && !found.isEmpty()) {
        if (merged == null) {
          merged = new ArrayList<Range>();
        }
        merged.addAll(found);
      }
    }
    return merged;
  }

  /**
   * Make {@code value} re-export the marks {@code carrier} holds <em>now</em>: an object-level
   * slice recording the carrier as its intermediary. Used where copying intervals would need a
   * length the hook cannot know (a buffer's byte array) or a read the hook cannot see (a filter
   * stream's next read). The caller decides whether the carrier had marks when the link was made;
   * the link is resolved by {@link #lookup} whenever the value is asked about taint, so data that
   * arrives later is still followed.
   *
   * @param value the derived object
   * @param carrier the object whose marks it re-exports
   * @since 1.0.0
   */
  public static void setVia(Object value, Object carrier) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null || carrier == null || value == carrier) {
      return;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.vias.get(value);
    if (existing == null) {
      existing = new ArrayList<Range>(1);
      top.vias.put(value, existing);
    }
    existing.add(new Range(0, 0, "", carrier));
    // Drop an earlier link to a different carrier: the last writer owns the value.
    for (int i = existing.size() - 2; i >= 0; i--) {
      if (existing.get(i).via != carrier) {
        existing.remove(i);
      }
    }
  }

  private static boolean hasLabel(ArrayList<Range> ranges, String label) {
    for (int i = 0; i < ranges.size(); i++) {
      if (label.equals(ranges.get(i).source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Wrap a task so the scopes captured on the submitting thread are active while it runs and the
   * worker thread's previous scopes are put back afterwards. Returns {@code task} unchanged when
   * the submitting thread has no scope or the task is already wrapped, so a clean submission pays
   * nothing.
   *
   * <p>This is the API entry for manual carries (a custom thread, a reactor callback). JDK
   * executors are wrapped automatically when the agent's taint instrumentation is installed.
   *
   * @param task the task to wrap
   * @return the wrapping task, or the original when no wrap is needed
   * @since 1.0.0
   */
  public static Runnable wrap(Runnable task) {
    if (task == null || !hasScope() || task instanceof WrappedRunnable) {
      return task;
    }
    return new WrappedRunnable(task, capture());
  }

  /**
   * {@link Callable} variant of {@link #wrap(Runnable)}.
   *
   * <p>The returned value is computed with the submitting thread's scopes active. Marks written to
   * that value live in the worker's temporary scopes and are dropped when the task finishes, so a
   * caller that needs the result tainted must transfer it explicitly (for example via {@link
   * #capture()} inside the task).
   *
   * @param task the task to wrap
   * @param <V> the result type
   * @return the wrapping task, or the original when no wrap is needed
   * @since 1.0.0
   */
  public static <V> Callable<V> wrap(Callable<V> task) {
    if (task == null || !hasScope() || task instanceof WrappedCallable) {
      return task;
    }
    return new WrappedCallable<V>(task, capture());
  }

  /** Runnable wrapper that activates a captured taint snapshot around {@link Runnable#run()}. */
  public static final class WrappedRunnable implements Runnable {
    private final Runnable delegate;
    private final Object snapshot;

    WrappedRunnable(Runnable delegate, Object snapshot) {
      this.delegate = delegate;
      this.snapshot = snapshot;
    }

    @Override
    public void run() {
      Object previous = capture();
      restore(snapshot);
      try {
        delegate.run();
      } finally {
        restore(previous);
      }
    }

    @Override
    public String toString() {
      return "TaintWrapped[" + delegate + "]";
    }
  }

  /** Callable wrapper that activates a captured taint snapshot around {@link Callable#call()}. */
  public static final class WrappedCallable<V> implements Callable<V> {
    private final Callable<V> delegate;
    private final Object snapshot;

    WrappedCallable(Callable<V> delegate, Object snapshot) {
      this.delegate = delegate;
      this.snapshot = snapshot;
    }

    @Override
    public V call() throws Exception {
      Object previous = capture();
      restore(snapshot);
      try {
        return delegate.call();
      } finally {
        restore(previous);
      }
    }

    @Override
    public String toString() {
      return "TaintWrapped[" + delegate + "]";
    }
  }

  public static Object capture() {
    ArrayDeque<Scope> stack = STACK.get();
    ArrayList<IdentityHashMap<Object, ArrayList<Range>>> scopes =
        new ArrayList<IdentityHashMap<Object, ArrayList<Range>>>();
    for (Scope scope : stack) {
      IdentityHashMap<Object, ArrayList<Range>> copy =
          new IdentityHashMap<Object, ArrayList<Range>>();
      for (Map.Entry<Object, ArrayList<Range>> entry : scope.marks.entrySet()) {
        copy.put(entry.getKey(), cloneRanges(entry.getValue()));
      }
      scopes.add(copy);
    }
    return new SnapshotData(scopes);
  }

  public static void restore(Object snapshot) {
    // Clearing rather than removing the thread-local keeps STACK non-null for this thread, which
    // is what every taint helper's JIT profile is compiled against (see STACK).
    if (!(snapshot instanceof SnapshotData)) {
      STACK.get().clear();
      return;
    }
    SnapshotData data = (SnapshotData) snapshot;
    if (data.scopes.isEmpty()) {
      STACK.get().clear();
      return;
    }
    ArrayDeque<Scope> stack = new ArrayDeque<Scope>();
    for (int i = 0; i < data.scopes.size(); i++) {
      Scope scope = new Scope();
      IdentityHashMap<Object, ArrayList<Range>> saved = data.scopes.get(i);
      for (Map.Entry<Object, ArrayList<Range>> entry : saved.entrySet()) {
        scope.marks.put(entry.getKey(), cloneRanges(entry.getValue()));
      }
      stack.addLast(scope);
    }
    STACK.set(stack);
  }

  /**
   * The request-scope deque for every thread; see {@link #STACK}.
   *
   * <p>A named subclass rather than an anonymous one: anonymous classes get synthetic names whose
   * order depends on every other anonymous class in this file, and this class is appended to the
   * bootstrap loader by an explicit resource list — a name that shifts is a {@code
   * NoClassDefFoundError} waiting for a later edit. A named type keeps that list stable.
   */
  static final class EmptyScopeStack extends ThreadLocal<ArrayDeque<Scope>> {
    @Override
    protected ArrayDeque<Scope> initialValue() {
      return new ArrayDeque<Scope>();
    }
  }

  /**
   * Whether this thread's stack exists at all. Package-private for the test that pins the invariant
   * every taint helper's compiled profile depends on; a null stack is a bug, not a state.
   *
   * @return true when the thread-local stack is non-null
   */
  static boolean emptyStackIsNeverNull() {
    return STACK.get() != null;
  }

  private static ArrayList<Range> cloneRanges(ArrayList<Range> ranges) {
    ArrayList<Range> copy = new ArrayList<Range>(ranges.size());
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      copy.add(new Range(range.start, range.end, range.source));
    }
    return copy;
  }
}
