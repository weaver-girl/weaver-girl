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
      new SnapshotData(
          new ArrayList<IdentityHashMap<Object, ArrayList<Range>>>(), new long[0]);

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
   *
   * <p>The <em>empty</em> answer is a separate folded branch: the startup traffic that warms every
   * helper sees {@code ArrayDeque.isEmpty()} answer true on every call, so C2 compiles
   * {@code isEmpty()} itself ({@code head == tail}) with only that value and flips on the first
   * populated scope. Measured on a minimal reproduction of the shape
   * ({@code docs/examples/DequeFlip.java}): {@code java.util.ArrayDeque.isEmpty} is made not
   * entrant the moment a scope opens. There is no structural fix that keeps the deque non-empty
   * without a scope, so the mitigation is the install-time warm-up's interleaving (see
   * {@code TaintWarmup}); the residual trap is on a JDK method, not on the bridge's own code.
   */
  private static final ThreadLocal<ArrayDeque<Scope>> STACK = new EmptyScopeStack();

  /**
   * This thread's re-entrancy depth ({@link #tryEnter()}). Named subclass, initialised in
   * {@code initialValue()} — see {@link #STACK} for why both matter. The {@code null} read is not
   * emitted: a thread's first advice call allocates inside {@code ThreadLocal}, where HotSpot
   * initialises it, so there is no nullable return for C2 to fold.
   */
  private static final ThreadLocal<int[]> DEPTH = new PerThreadCounter();

  /** Nesting counter for value rendering: a toString sink reached from a render must not recurse. */
  private static final ThreadLocal<int[]> RENDER_DEPTH = new PerThreadCounter();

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
  private static final ThreadLocal<int[]> DISPATCH_DEPTH = new PerThreadCounter();

  /**
   * Frames for command-sink advice. Nested exec/start stay inside the outer frame until exit.
   *
   * <p>Same shape as {@link #STACK}: never null, opened only by the advice that ends it. A new
   * thread's first {@code Runtime.exec} had a {@code null}-returning read here too, which C2 folded
   * into a {@code null_check} trap as soon as the startup traffic warmed this method without it.
   */
  private static final ThreadLocal<ArrayDeque<Boolean>> EXEC_FRAMES = new ExecFrames();
  private static final CopyOnWriteArrayList<SinkObserver> OBSERVERS =
      new CopyOnWriteArrayList<SinkObserver>();
  /**
   * Propagation-event observers ({@link PropagationObserver}).
   *
   * <p>Deliberately an {@link java.util.ArrayList}, not a {@code CopyOnWriteArrayList}: the array
   * list's inner array is already bootstrap-resolvable (the bridge's own static init touches it),
   * and the registration path is startup-only. The read on the hot path is {@code PROPS == null},
   * which keeps a zero-observer deployment at one field read per propagation.
   *
   * <p>Copy-on-write by hand: {@link #addPropagationObserver} replaces the list instead of appending
   * to it, so a thread walking it never sees a concurrent mutation.
   */
  private static volatile java.util.ArrayList<PropagationObserver> PROPS = null;

  static {
    // The field exists for a caller that reached this class through a loader where the bridge is
    // absent (it is appended to the bootstrap loader, so the app loader resolves a different
    // copy). In this class it is necessarily already true; keep the write so the flag has one
    // home, and keep the read cheap.
    ready = true;
  }

  private TaintBridge() {}

  /**
   * The taint store's pluggable backend: a plugin may replace the default per-thread store with
   * its own (a graph store, a disk-backed tier, a shared-memory one), and every woven advice and
   * the bridge's own helpers go through it.
   *
   * <p>The contract is the bridge's per-thread scope stack: one deque of scopes per thread,
   * LIFO, each scope a value-to-slices map. An implementation that keeps that shape unchanged (a
   * compressed map, a graph, an off-heap tier inside a scope) needs no weaving change; one that
   * changes the shape gets the same call sequence a woven advice issues.
   *
   * <p>The default implementation is the bridge's own; {@link TaintBridge#installStore} swaps it
   * process-wide, so a plugin registers <b>before the first request</b>.
   *
   * @since 1.2.0
   */
  public interface TaintStore {
    /** Pushes a fresh scope for this thread. */
    void openScope();

    /** Pops this thread's innermost scope. */
    void closeScope();

    /** Whether this thread has at least one open scope. */
    boolean hasScope();

    /** The innermost scope's id, or 0 when none is open. */
    long currentScopeId();

    /** Marks {@code value} with {@code source} in the innermost scope. */
    void tag(Object value, String source);

    /** Whether {@code value} carries any mark in this thread's scopes. */
    boolean isTainted(Object value);

    /** Whether {@code value} carries any mark; the cheap form {@code isTainted} delegates to. */
    boolean hasAnyMark(Object value);

    /** The slices {@code value} carries, or null when it has none. */
    java.util.ArrayList<Range> lookup(Object value);

    /** Removes every mark from {@code value} across this thread's scopes; true when one was removed. */
    boolean clear(Object value);

    /** Copies this thread's scopes into a transportable snapshot. */
    Object capture();

    /** Replaces this thread's scopes with a snapshot from {@link #capture()}. */
    void restore(Object snapshot);

    /** Copies every source label in this thread's open scopes into {@code into}. */
    void collectLabels(java.util.Set<String> into);
  }

  /**
   * Builds one slice for a backend's {@link TaintStore#lookup} answer: the SPI's {@code Range}
   * constructor is package-private (its {@code via} field is an internal link), so a backend that
   * lives in another package needs this factory.
   *
   * @param start the slice's start offset in the value
   * @param end the slice's end offset (exclusive)
   * @param source the source label
   * @return the slice
   * @since 1.2.0
   */
  public static Range range(int start, int end, String source) {
    return new Range(start, end, source);
  }

  public interface SinkObserver {
    /** Receives one detail per tainted slice of a sink argument. */
    void onFinding(String sourceLabel, String sinkKind, String argument, int start, int end);
  }

  /**
   * Receives one event per propagation step the engine performs: "this value was derived from
   * that value by this kind of edit".
   *
   * <p>This is the seam a product's graph store builds its derivation DAG from. Without it a store
   * can only record the source and the sink, so every flow it reports is a single hop — the whole
   * deformation chain between them is invisible, and a request that morphs one value a thousand
   * times adds a thousand nodes' worth of information the store never sees.
   *
   * <p>The parameters describe the edit in the engine's own coordinates, so a backend can call its
   * own operator without re-deriving anything:
   *
   * <ul>
   *   <li>{@code op} — the kind of edit; the vocabulary is the base's, see {@link OpKind}.
   *   <li>{@code from} — the value the result was derived from (the receiver of
   *       {@code substring}, the original of {@code trim}, the parent of a split), or {@code null}
   *       when the derivation is from several values.
   *   <li>{@code result} — the value the edit produced.
   *   <li>{@code a}/{@code b} — the two numeric operands of the edit where the op has them
   *       ({@code substring}: start/end; {@code repeat}: count and the receiver's length; {@code
   *       split}: the number of pieces and 0).
   * </ul>
   *
   * <p>Only the value-carrying ops are reported, and only for a pair the engine actually linked:
   * an op whose {@code from} carries no mark at the time of the edit is not reported, because there
   * is no derivation to record. A backend that also wants source tags should use
   * {@link TaintStore#tag(Object, String)}.
   *
   * @since 1.2.0
   */
  public interface PropagationObserver {
    /**
     * One propagation step.
     *
     * @param op what kind of edit this was
     * @param from the value it derived from, or null when it derived from several
     * @param result the value it produced
     * @param a the first numeric operand, or 0
     * @param b the second numeric operand, or 0
     */
    void onPropagation(OpKind op, Object from, Object result, int a, int b);
  }

  /**
   * The kinds of edit a {@link PropagationObserver} is told about.
   *
   * <p>Deliberately a closed, small vocabulary rather than one kind per advice: a store keyed on
   * these values can map each one to its own node shape, and a new advice that performs an
   * existing kind of edit needs no observer change. {@link #KEEP} is a plain hand-off (a copy, a
   * mapper that returns the same text) — the one kind that does not change the value's geometry.
   *
   * @since 1.2.0
   */
  public enum OpKind {
    /** {@code substring}/{@code subSequence}: keep the window {@code [a,b)} and rebase to zero. */
    SUBSET,
    /** {@code trim}/{@code strip*}: cut {@code a} characters on the left and {@code b} on the right. */
    TRIM,
    /** {@code append}/{@code concat}: the result is the receiver with text appended at {@code a}. */
    APPEND,
    /** {@code insert(pos,len)}: text of length {@code b} was inserted at {@code a}. */
    INSERT,
    /** {@code delete(from,to)}: the window {@code [a,b)} was removed. */
    DELETE,
    /** {@code replace(from,to,newLen)}: the window was replaced by {@code b} characters. */
    REPLACE,
    /** {@code toUpperCase}/{@code toLowerCase}: same length, same offsets. */
    CASE,
    /** {@code format}/{@code join}: offsets are not recoverable, the result is whole-tainted. */
    FORMAT,
    /** {@code repeat(n)}: the receiver laid down {@code a} times, each copy {@code b} long. */
    REPEAT,
    /** {@code split}: one receiver became {@code a} pieces. */
    SPLIT,
    /** A decode (Base64/URL/charset round trip): the decoded text is attacker data again. */
    DECODE,
    /** An encode: the result keeps the flow and gains an encoding shape. */
    ENCODE,
    /** A plain reference: a copy or a hand-off that does not change the text. */
    KEEP,
    /**
     * A container element: one value written into a slot of an array/list/map and read back out
     * ({@code castore}, {@code aastore}, {@code toCharArray}, {@code new String(char[])}). The
     * element is a different datum from the container's text, so it carries its own step rather
     * than a {@code KEEP}: a store can then say "the value came out of a slot" instead of
     * presenting an unexplained hand-off, and the slot's index survives as operand {@code a}.
     *
     * <p>Added LAST on purpose: downstream products switch on this enum and some mirror the kind
     * into their own persisted graph, so a constant inserted in the middle would renumber the ones
     * after it (the base's own {@code OpKind} table is append-only, like the store's).
     *
     * @since 1.2.0
     */
    CONTAINER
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
    /**
     * The id of the scope this one was captured from, or 0 for a scope opened normally.
     *
     * <p>{@link #restore} has to give every activated scope its own id (a virtual-thread task
     * must not report the scope it copied as its own), but a restored scope is still the SAME
     * request as the one it came from. Writing that fact down is what lets a product on the seam
     * answer "which request is this worker serving" — matched on {@code parentId == opening
     * request's id}, not on the restored scope's own id.
     */
    final long parentId;

    Scope() {
      this(0L);
    }

    Scope(long parentId) {
      this.parentId = parentId;
    }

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
     * Eviction candidates for {@link #setRanges}'s cap, keyed by source label.
     *
     * <p>Reclaim must not walk {@code marks.entrySet()}: an {@code IdentityHashMap}'s entry set is
     * one of those JDK classes the bootstrap append has NOT put beside the bridge, and iterating it
     * from a woven advice throws {@code ClassCircularityError}. So the bridge records candidates as
     * they are written: a value with exactly one source is appended here under that label, and only
     * once the table is past the cap does {@link #setRanges} consult this list. {@link ArrayList}
     * (bootstrap-resolvable) is the only structure used.
     *
     * <p>{@code null} until the first single-source write; a scope that never reaches the cap
     * never allocates it.
     */
    HashMap<String, ArrayList<Object>> evictable;

    /**
     * The CharSequence a {@code java.util.regex.Matcher} was created over.
     *
     * <p>{@code Matcher.input()} is Java 9+, and the woven JDK class has to stay runnable on 8;
     * recording the argument of {@code Pattern.matcher(CharSequence)} here is what lets the
     * replace advice find the value a regex rewrite consumed (Scala's {@code Regex.replaceAllIn}
     * is exactly that call).
     */
    final IdentityHashMap<Object, Object> matcherInputs = new IdentityHashMap<Object, Object>();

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
     * Process-unique id, assigned when the scope opens. An exporter de-duplicating per request
     * needs an identity even when the thread has no trace span (a pool worker has a scope but no
     * span); this is it, and it dies with the scope.
     */
    final long id = SCOPE_IDS.incrementAndGet();
  }

  private static final java.util.concurrent.atomic.AtomicLong SCOPE_IDS =
      new java.util.concurrent.atomic.AtomicLong();

  /** Deep copy of the scope stack, top scope first. Object keys keep identity. */
  static final class SnapshotData {
    final ArrayList<IdentityHashMap<Object, ArrayList<Range>>> scopes;
    /**
     * The id of the scope each entry was captured from, same order as {@code scopes}. An entry
     * that was itself restored keeps the id it was restored ON (that is the scope it was copied
     * from this time), so a scope's {@link Scope#parentId} always names the immediately previous
     * frame.
     */
    final long[] sourceIds;

    SnapshotData(ArrayList<IdentityHashMap<Object, ArrayList<Range>>> scopes, long[] sourceIds) {
      this.scopes = scopes;
      this.sourceIds = sourceIds;
    }
  }

  /** The ids of {@code stack}'s scopes, top first; the capture's "where this came from" half. */
  private static long[] sourceIdsOf(ArrayDeque<Scope> stack) {
    long[] ids = new long[stack.size()];
    int i = 0;
    for (Scope scope : stack) {
      ids[i++] = scope.id;
    }
    return ids;
  }

  /**
   * The store every call goes through. Defaults to the bridge's own per-thread stack; a plugin
   * replaces it with {@link #installStore}.
   */
  private static volatile TaintStore STORE = null;

  /** The default backend: the bridge's own per-thread scope stack. */
  private static final TaintStore DEFAULT_STORE = new TaintStore() {
    @Override
    public void openScope() {
      TaintBridge.openScope();
    }

    @Override
    public void closeScope() {
      TaintBridge.closeScope();
    }

    @Override
    public boolean hasScope() {
      return TaintBridge.hasScope();
    }

    @Override
    public long currentScopeId() {
      return TaintBridge.currentScopeId();
    }

    @Override
    public void tag(Object value, String source) {
      TaintBridge.tag(value, source);
    }

    @Override
    public boolean isTainted(Object value) {
      return TaintBridge.isTainted(value);
    }

    @Override
    public boolean hasAnyMark(Object value) {
      return TaintBridge.hasAnyMark(value);
    }

    @Override
    public java.util.ArrayList<Range> lookup(Object value) {
      return TaintBridge.lookup(value);
    }

    @Override
    public boolean clear(Object value) {
      return TaintBridge.clear(value);
    }

    @Override
    public Object capture() {
      return TaintBridge.capture();
    }

    @Override
    public void restore(Object snapshot) {
      TaintBridge.restore(snapshot);
    }

    @Override
    public void collectLabels(java.util.Set<String> into) {
      TaintBridge.collectCurrentScopeLabels(into);
    }
  };

  /**
   * Installs a store backend process-wide. A plugin calls this before its first request; the
   * default is restored with {@code installStore(null)}.
   *
   * @param store the backend, or null for the bridge's own per-thread store
   * @since 1.2.0
   */
  public static void installStore(TaintStore store) {
    STORE = store;
  }

  /** The installed backend (never null). */
  public static TaintStore store() {
    TaintStore s = STORE;
    return s == null ? DEFAULT_STORE : s;
  }

  /**
   * The most values one request scope may mark before new marks are refused. 0 = unbounded
   * (the default: a base used without an IAST product keeps its old semantics).
   *
   * <p>A mark is an identity-table entry plus a range list — measured ~400 B per distinct value
   * in a servlet request, so a batch job that tags a million strings costs 400 MB inside the
   * application's heap. A deployment sets this cap (the open-iast product does, from its config)
   * and the bridge enforces a graceful degradation: past the cap a NEW value is not marked (one
   * line on stderr, once per scope), while a value already marked keeps updating. Detection of
   * a value's own flow is the last thing to go, and the process is not failed.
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

  /**
   * The cap. volatile: a plugin sets it once at startup, and the advice reads it on every tag.
   * Read on the hot path only when non-zero (the default is 0, one field read).
   */
  private static volatile int MAX_MARKS_PER_SCOPE = 0;

  /** Whether this scope has already printed its cap notice (one line, not one per value). */
  private static final ThreadLocal<boolean[]> CAP_NOTICE = new ThreadLocal<boolean[]>() {
    @Override
    protected boolean[] initialValue() {
      return new boolean[1];
    }
  };

  /**
   * Whether a NEW value may be added to {@code scope} under the cap. A value already in the table
   * always may (it is an update, not growth).
   *
   * <p>Past the cap the answer is not a flat "no": one <em>reclaim</em> runs first. A deformation
   * chain ({@code acc = acc + "x"} in a loop, {@code sb.append(p)} per iteration) marks one
   * intermediate String per step, all carrying the same source labels; the intermediates are values
   * the application dropped on the next line, and pinning them is what makes a long chain cost
   * hundreds of MB. The reclaim merges the same-source entries, so the chain keeps its coverage
   * while the table stays bounded. Only when nothing can be merged does a new value get refused —
   * and then the value at the end of the chain still reaches a sink through {@link #setRanges}
   * (which is not capped), so the flow is not silently lost.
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

  public static void addObserver(SinkObserver observer) {
    if (observer != null) {
      OBSERVERS.add(observer);
    }
  }

  public static void removeObserver(SinkObserver observer) {
    OBSERVERS.remove(observer);
  }

  /**
   * Registers a propagation-event observer. Startup-only: the array is copied on each call so a
   * thread walking it never sees a concurrent mutation.
   *
   * @param observer the observer, or null (a no-op)
   * @since 1.2.0
   */
  public static void addPropagationObserver(PropagationObserver observer) {
    if (observer == null) {
      return;
    }
    java.util.ArrayList<PropagationObserver> current = PROPS;
    java.util.ArrayList<PropagationObserver> next =
        current == null
            ? new java.util.ArrayList<PropagationObserver>(2)
            : new java.util.ArrayList<PropagationObserver>(current);
    next.add(observer);
    PROPS = next;
  }

  /** Removes a propagation-event observer; unknown observers are ignored. */
  public static void removePropagationObserver(PropagationObserver observer) {
    java.util.ArrayList<PropagationObserver> current = PROPS;
    if (current == null || observer == null) {
      return;
    }
    java.util.ArrayList<PropagationObserver> next =
        new java.util.ArrayList<PropagationObserver>(current.size());
    for (int i = 0; i < current.size(); i++) {
      if (current.get(i) != observer) {
        next.add(current.get(i));
      }
    }
    PROPS = next.isEmpty() ? null : next;
  }

  /** Whether any propagation observer is registered (the guard the advice-free path reads). */
  public static boolean hasPropagationObservers() {
    return PROPS != null;
  }

  /**
   * Reports one propagation step to every registered observer.
   *
   * <p>Called from the propagation helpers, never from woven advice, so an observer that throws
   * must not break the application: the loop stops at the first failure and left the marks already
   * written untouched.
   *
   * @param op the kind of edit
   * @param from the value it derived from, or null
   * @param result the value it produced
   * @param a the first numeric operand, or 0
   * @param b the second numeric operand, or 0
   * @since 1.2.0
   */
  public static void firePropagation(OpKind op, Object from, Object result, int a, int b) {
    java.util.ArrayList<PropagationObserver> observers = PROPS;
    if (observers == null || result == null) {
      return;
    }
    for (int i = 0; i < observers.size(); i++) {
      try {
        observers.get(i).onPropagation(op, from, result, a, b);
      } catch (Throwable ignored) {
        // an observer failure must never change what the application sees
        return;
      }
    }
  }

  /** Re-entrancy guard for advice that runs inside {@code String} / {@code StringBuilder}. */
  public static boolean tryEnter() {
    // `ready` is not checked here: the class cannot be executing a method while its own static
    // initialiser has failed, so the field is necessarily true on every call that reaches this
    // line. Reading a volatile on the hottest path in the engine for a constant was pure cost.
    // DEPTH is never null (see its declaration): the per-thread array is allocated inside
    // ThreadLocal's own initialValue(), on this thread's first call, so there is no nullable
    // return for C2 to fold into a null_check trap on a newly started application thread.
    int[] depth = DEPTH.get();
    if (depth[0] > 0) {
      return false;
    }
    depth[0] = 1;
    return true;
  }

  public static void leave() {
    DEPTH.get()[0] = 0;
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
    // Never null (see EXEC_FRAMES): no nullable read to fold.
    EXEC_FRAMES.get().addFirst(Boolean.valueOf(entered));
    return entered;
  }

  /** Pops the command-sink frame and releases the guard only if this frame acquired it. */
  public static void endExecObservation() {
    ArrayDeque<Boolean> frames = EXEC_FRAMES.get();
    if (frames.isEmpty()) {
      return;
    }
    boolean entered = frames.removeFirst().booleanValue();
    if (entered) {
      leave();
    }
  }

  public static void openScope() {
    if (STORE != null) {
      store().openScope();
      return;
    }
    CAP_NOTICE.get()[0] = false; // a new request gets its own one-line notice budget
    // The deque is never null (see STACK); opening a scope only pushes onto it.
    STACK.get().addFirst(new Scope());
  }

  public static void closeScope() {
    if (STORE != null) {
      store().closeScope();
      return;
    }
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
    if (STORE != null) {
      store().tag(value, source);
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
    if (STORE != null) {
      return store().hasScope();
    }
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
    if (STORE != null) {
      return store().currentScopeId();
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return 0L;
    }
    return stack.peekFirst().id;
  }

  /**
   * The id of the request scope this thread's innermost scope was captured from, or 0.
   *
   * <p>A work item the base carries across a thread boundary ({@code Taint.wrap}) activates a
   * restored scope with an id of its own; {@link #currentScopeId()} answers that id, which is
   * useless to a product asking "which of MY requests is this worker serving". The parent id does:
   * it is the id {@link #currentScopeId()} answered on the submitting thread when the capture was
   * taken (and, through a chain of hand-offs, always the immediate previous frame's).
   *
   * @return the source scope's id, or 0 when this thread opened its scope normally
   * @since 1.2.0
   */
  public static long inheritedScopeId() {
    if (STORE != null) {
      return 0L; // a replaced store owns its own hand-off; the interface has no parent concept
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return 0L;
    }
    return stack.peekFirst().parentId;
  }

  public static boolean isTainted(Object value) {
    if (STORE != null) {
      return store().isTainted(value);
    }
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
    if (STORE != null) {
      return store().hasAnyMark(value);
    }
    if (value == null) {
      return false;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return false;
    }
    if (stack.size() == 1) {
      Scope only = stack.peekFirst();
      if (only != null
          && (hasRange(only.marks.get(value))
              || hasRange(only.interned.get(value))
              || hasTaintedVia(only.vias.get(value)))) {
        return true;
      }
      Object shared = sharedCarrierOf(value);
      return shared != null && hasAnyMark(shared);
    }
    for (Scope scope : stack) {
      if (hasRange(scope.marks.get(value))
          || hasRange(scope.interned.get(value))
          || hasTaintedVia(scope.vias.get(value))) {
        return true;
      }
    }
    // A cross-thread link (a CompletableFuture completion value) counts when it resolves to a
    // real source; this is the cold fallback the per-thread tables do not cover.
    Object shared = sharedCarrierOf(value);
    return shared != null && hasAnyMark(shared);
  }

  /**
   * A {@code vias} entry is a link, not a mark: a reader built over a clean literal is linked to
   * that literal but must not be tainted. The link counts only when it resolves to a real source —
   * a labelled slice or a carrier whose own lookup yields one. A link that resolves to nothing
   * (its carrier carries no interval) is not attacker data.
   */
  private static boolean hasTaintedVia(ArrayList<Range> links) {
    if (links == null || links.isEmpty()) {
      return false;
    }
    for (int i = 0; i < links.size(); i++) {
      Range link = links.get(i);
      if (link.source != null && !link.source.isEmpty()) {
        return true;
      }
      if (link.via == null) {
        continue;
      }
      ArrayList<Range> inner = lookup(link.via);
      if (inner == null) {
        continue;
      }
      for (int j = 0; j < inner.size(); j++) {
        String source = inner.get(j).source;
        if (source != null && !source.isEmpty()) {
          return true;
        }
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
    if (STORE != null) {
      store().collectLabels(into);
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
    if (STORE != null) {
      return store().clear(value);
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
    if (STORE != null) {
      return store().lookup(value);
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    // The overwhelmingly common shape is one scope (a request thread with no nested filter). The
    // walk below performs three IdentityHashMap lookups per scope; two of them (interned, vias)
    // exist only for the rare interning/stream carrier. Answer the one-scope case from `marks`
    // alone first, so a clean value costs one hash lookup and an allocation-free miss.
    if (stack.size() == 1) {
      Scope only = stack.peekFirst();
      ArrayList<Range> found = only.marks.get(value);
      if (found != null && !found.isEmpty()) {
        // One scope and a real mark: there is nothing to merge ACROSS scopes. The full loop below
        // would re-look-up this same `found` and `addAll` it into a fresh list — one redundant
        // identity lookup plus one copy of exactly these ranges (measured: 64.6 -> 18.4 ns on a
        // marked value). Return them directly. The stored list is never mutated by a caller
        // (lookup's contract is read-only), and only the rare interned/vias arms can add anything.
        // Their maps are empty for almost every request, so ONE combined check guards them.
        if (only.interned.isEmpty() && only.vias.isEmpty()) {
          return found;
        }
        ArrayList<Range> interned = only.interned.get(value);
        ArrayList<Range> linked = only.vias.get(value);
        if ((interned == null || interned.isEmpty()) && (linked == null || linked.isEmpty())) {
          return found;
        }
        // A carrier/link exists alongside the mark: fall through so it is merged in.
      } else {
        ArrayList<Range> interned = only.interned.get(value);
        if (interned == null || interned.isEmpty()) {
          ArrayList<Range> linked = only.vias.get(value);
          if (linked == null || linked.isEmpty()) {
            // No per-thread carrier or link. A cross-thread link (a CompletableFuture stage) is
            // the one remaining answer; check it before taking the clean-value fast exit.
            Object shared = sharedCarrierOf(value);
            if (shared != null) {
              ArrayList<Range> fromShared = resolveVia(lookup(shared));
              if (fromShared != null && !fromShared.isEmpty()) {
                return fromShared;
              }
            }
            return null; // no carrier, no link: the clean-value fast answer
          }
        }
      }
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
    ArrayList<Range> resolved = resolveVia(merged);
    if (resolved == null || resolved.isEmpty()) {
      // No per-thread answer: fall back to a cross-thread link (a CompletableFuture completion
      // value produced on a pool thread and read on the request thread). Cold path only.
      Object shared = sharedCarrierOf(value);
      if (shared != null) {
        return resolveVia(lookup(shared));
      }
    }
    return resolved;
  }

  /**
   * The carriers {@code value} was linked to via {@link #setVia}, unresolved. Unlike {@link
   * #lookup}, this does not project the carrier's marks, so a caller can still see the intermediary
   * and record a further link on it (the write half of a buffered stream chain needs the sink, not
   * the sink's current marks). Returns {@code null} when {@code value} is not linked.
   */
  public static ArrayList<Object> linkedCarriers(Object value) {
    if (value == null) {
      return null;
    }
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    ArrayList<Object> out = null;
    for (Scope scope : stack) {
      ArrayList<Range> linked = scope.vias.get(value);
      if (linked == null || linked.isEmpty()) {
        continue;
      }
      if (out == null) {
        out = new ArrayList<Object>(linked.size());
      }
      for (int i = 0; i < linked.size(); i++) {
        Object carrier = linked.get(i).via;
        if (carrier != null && !out.contains(carrier)) {
          out.add(carrier);
        }
      }
    }
    return out;
  }

  /**
   * Resolve depth for this thread: a via cycle (A links to B which links back to A) would recurse
   * forever, so the walk is bounded. Beyond the bound the link is treated as a plain carrier.
   *
   * <p>Initialised like {@link #STACK}, by a named type the bootstrap list can name: an anonymous
   * {@code ThreadLocal} here produces {@code TaintBridge$1}, which the bootstrap list cannot list
   * stably and did not — the first {@code lookup} on a through-a-buffer value then failed with
   * {@code NoClassDefFoundError} inside the woven advice.
   */
  private static final ThreadLocal<int[]> VIA_DEPTH = new PerThreadCounter();

  private static final int MAX_VIA_DEPTH = 16;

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
    int[] depth = VIA_DEPTH.get();
    if (depth[0] >= MAX_VIA_DEPTH) {
      // A cycle (A -> B -> A): stop unwinding and answer with the slices as-is. Their source is
      // already whatever the chain produced up to here.
      return merged;
    }
    depth[0]++;
    try {
      return resolveViaInner(merged);
    } finally {
      depth[0]--;
    }
  }

  private static ArrayList<Range> resolveViaInner(ArrayList<Range> merged) {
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
        // The carrier resolves to nothing: a reader built over a clean literal, or a link whose
        // carrier carries no interval. Only a link that had its own real source survives; an
        // unlabelled placeholder answers nothing, so a clean value linked through it stays clean.
        if (range.source != null && !range.source.isEmpty()) {
          out.add(new Range(range.start, range.end, range.source));
        }
        continue;
      }
      int offset = range.start;
      int span = range.end - range.start;
      for (int j = 0; j < inner.size(); j++) {
        Range child = inner.get(j);
        if (child.source == null || child.source.isEmpty()) {
          // A child that is itself an unresolved link carries no origin of its own. Its marks were
          // projected already by the recursive lookup above, so a source-less child means the
          // carrier chain ended without an author. Skipping it keeps the empty marker out of the
          // answer and leaves only real sources.
          continue;
        }
        if (span == 0) {
          // The link is a whole-object re-export (a serialized stream, a buffer): the derived
          // value is the carrier's whole content, so it inherits the carrier's sources as a
          // whole-object mark regardless of how the carrier recorded them. This is the shape
          // ObjectInputStream -> bytes -> ObjectOutputStream -> value takes; projecting a sliced
          // carrier onto a zero-length link would compute [0,0) and drop the source.
          out.add(new Range(offset, offset, child.source));
        } else if (child.end > child.start) {
          // A sliced intermediary with a positive link: project its window onto the link's own
          // interval.
          int start = offset + Math.max(0, child.start);
          int end = offset + Math.max(child.start, Math.min(child.end, span));
          if (start < end) {
            out.add(new Range(start, end, child.source));
          }
        } else {
          // A whole-object mark on the intermediary covers the whole linked window.
          out.add(new Range(offset, offset + span, child.source));
        }
      }
    }
    return out;
  }

  /**
   * Installs {@code ranges} on {@code value}.
   *
   * <p>A write of a slice set the value already carries exactly is skipped: it would store the
   * same coverage again, and a store keyed on the write would see one logical edit twice —
   * {@code new StringBuilder(sb)} runs the woven {@code append} inside its constructor (writing
   * the slices) and then the container constructor advice describes the same edit from its exit.
   *
   * <p>The comparison is per-slice and stops at the first difference. It only runs when the value
   * already carries marks, which is the case the duplicate comes from; a first write on a value
   * costs the map lookup it always did.
   */
  static void setRanges(Object value, ArrayList<Range> ranges) {
    setRangesChanged(value, ranges);
  }

  /**
   * {@link #setRanges} that also answers whether the stored marks changed.
   *
   * <p>The event-carrying overloads use this to keep a store's flow graph honest: a helper that
   * ends in a plain write still has to report the edit it performed exactly once, while the
   * second description of one edit (the container constructor re-stating what the woven
   * {@code append} in its body already wrote) must not add a second node. See {@link
   * #reportsEdit}.
   *
   * @param value the value whose slices are being installed
   * @param ranges the new slice set, or null/empty to clear
   * @return true when the stored slice set differs from what it was
   */
  static boolean setRangesChanged(Object value, ArrayList<Range> ranges) {
    // The scope is fetched on the call site, not through top(): top() returns null when the stack
    // is empty, and C2 compiles a request-free startup with "the result is always null". The first
    // populated request then hits a null_assert_or_unreached0 trap (measured: this method made
    // not entrant in the same millisecond the first scope opened). isEmpty() + peekFirst() gives
    // the compiler the non-null fact directly instead of a nullable parameter it has to trust.
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null) {
      return false;
    }
    Scope top = stack.peekFirst();
    if (ranges == null || ranges.isEmpty()) {
      return top.marks.remove(value) != null;
    }
    if (rangesSame(top.marks.get(value), ranges)) {
      // The value already carries exactly this slice set: the second description of one edit adds
      // nothing, so no put and no eviction work. Only values that already carry marks reach the
      // comparison (rangesSame answers false on null), so a first write costs what it always did.
      return false;
    }
    // A deformation chain writes one intermediate value per step through here (append/concat/sub
    // advice), and without a cap on this entry the intermediates are exactly what pins hundreds of
    // MB in a long chain (measured: 30k appends retained 446 MB after a full GC). This entry is
    // still not allowed to REJECT the write — the value at the end of a chain must reach a sink —
    // so the cap is enforced by reclaiming (same-source intermediates merge) and, only when
    // reclaim cannot make room, by evicting the least likely-needed mark: one that carries one
    // source whose label another entry still carries.
    int cap = MAX_MARKS_PER_SCOPE;
    if (cap != 0 && top.marks.size() >= cap && !top.marks.containsKey(value)) {
      makeMarkSpace(top, cap);
    }
    top.marks.put(value, ranges);
    rememberEvictable(top, value, ranges);
    return true;
  }

  /**
   * Reclaim past {@code cap} so one more entry fits: merge same-source intermediates first, and
   * only when that cannot make room evict the one mark whose label another entry still carries.
   *
   * <p>Split out of {@link #setRangesChanged} to keep that method's body inlineable; it used to
   * carry this cold branch inline, and the resulting 143-byte body cost every hot append an
   * un-inlined call (see the note there).
   */
  private static void makeMarkSpace(Scope top, int cap) {
    if (!reclaimMarkSpace(top, cap)) {
      evictOneRedundantMark(top);
    }
  }

  /**
   * Whether a write by this advice frame should be reported as one flow step.
   *
   * <p>A reported step is the whole point of the seam: a store builds its flow graph from these
   * events, and a write that is never reported leaves the chain with a missing edge. But an
   * event per <em>write</em> is wrong in two ways, and both are real (measured, see
   * {@code docs/string-reentry-chains.md}):
   *
   * <ul>
   *   <li>Two writers describe the same edit. {@code new StringBuilder(sb).toString()} runs the
   *       woven {@code append} inside the constructor, then the constructor advice describes the
   *       copy from its exit: two operations, three events. The second description changed
   *       nothing ({@code changed == false}) and is on the <em>same</em> value, so it is dropped.
   *   <li>The JDK does not always allocate. {@code String.trim()} with nothing to trim returns
   *       the receiver itself, and "no change" is then a true statement about the slices yet the
   *       call really happened. Those are the {@code value == from} frames, and they are kept.
   * </ul>
   *
   * <p>So the rule is: report when the slices changed, or when the edit happened in place on the
   * same marked value. Neither condition alone is enough — {@code changed} alone loses the JDK's
   * returning-the-receiver paths, {@code value == from} alone re-adds the duplicate
   * constructor node. The in-place arm also requires the value to carry marks, so an untainted
   * builder's {@code delete}/{@code reverse} does not send an empty step to the seam.
   *
   * @param changed what {@link #setRangesChanged} / {@link #addRangesChanged} answered
   * @param from the value the edit derived from, as the event carries it
   * @param result the value the edit produced
   * @return true when this frame owes the seam one event
   */
  static boolean reportsEdit(boolean changed, Object from, Object result) {
    if (changed) {
      return true;
    }
    return result != null && result == from && hasAnyMark(result);
  }

  /**
   * Whether {@code existing} already carries exactly {@code next}: same count and every slice
   * equal in window, source and link. Used by {@link #setRanges} to drop a write that repeats
   * one already installed, and by {@link #addRanges} for a slice the value already covers.
   */
  static boolean rangesSame(ArrayList<Range> existing, ArrayList<Range> next) {
    if (existing == null || next == null || existing.size() != next.size()) {
      return false;
    }
    for (int i = 0; i < next.size(); i++) {
      Range a = existing.get(i);
      Range b = next.get(i);
      if (a.start != b.start || a.end != b.end || a.via != b.via) {
        return false;
      }
      // A null source is a legitimate slice origin (a linked carrier projecting without a label),
      // so it must compare without dereferencing.
      String sa = a.source;
      String sb = b.source;
      if (sa == null ? sb != null : !sa.equals(sb)) {
        return false;
      }
    }
    return true;
  }

  /**
   * {@link #setRanges} plus one propagation event. The extra arguments describe the edit so a
   * {@link PropagationObserver} can record the step; the marks themselves are written exactly as
   * {@code setRanges} writes them.
   *
   * @param value the value the edit produced
   * @param ranges its slices
   * @param op the kind of edit
   * @param from the value it derived from, or null
   * @param a the first numeric operand, or 0
   * @param b the second numeric operand, or 0
   * @since 1.2.0
   */
  static void setRanges(
      Object value, ArrayList<Range> ranges, OpKind op, Object from, int a, int b) {
    // Bounded: a multi-part derivation (concat of a long fragment list) can produce far more spans
    // than any report shows, and this was the path that skipped the cap (measured: 5000 fragments
    // stored 2500 spans, uncapped).
    boolean changed = setRangesBoundedChanged(value, ranges);
    if (PROPS != null && reportsEdit(changed, from, value)) {
      firePropagation(op, from, value, a, b);
    }
  }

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

  /** How many same-source witnesses one label keeps for eviction before it drops the oldest. */
  private static final int EVICTABLE_WITNESSES = 8;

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


  /**
   * Replace the ranges of a mutable value (a {@code StringBuilder} after {@code delete},
   * {@code insert}, {@code replace}, {@code setLength} or {@code reverse}) with a recomputed set.
   * The old entry is dropped from every scope first, so an inherited range cannot survive in an
   * outer scope and reappear with stale offsets.
   */
  static void rewriteRanges(Object value, ArrayList<Range> ranges) {
    rewriteRangesChanged(value, ranges);
  }

  /**
   * {@link #rewriteRanges} that also answers whether the recomputed set differs from the
   * installed one; see {@link #setRangesChanged}. The comparison runs before the entry is
   * dropped, so "changed" here means the edit really rearranged the slices.
   *
   * <p>A rewrite of the <em>same</em> set is not automatically a no-op: {@code append} on an
   * object or a sliced argument goes through {@code addRanges}, whose in-place extension can
   * land on the span it already held, and the edit still happened. The event gate for these is
   * {@link #reportsEdit}, which keeps that frame because it is an in-place edit on the same
   * value.
   *
   * @param value the mutable value being rewritten
   * @param ranges the recomputed slice set
   * @return true when the stored slice set differs from what it was
   */
  static boolean rewriteRangesChanged(Object value, ArrayList<Range> ranges) {
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null) {
      return false;
    }
    ArrayList<Range> existing = stack.peekFirst().marks.get(value);
    // "No entry" and "an empty entry" are the same shadow state: both mean the value carries
    // nothing. Comparing them through rangesSame alone would call null -> empty a change and
    // report a step for a clean builder's delete.
    boolean had = existing != null && !existing.isEmpty();
    boolean now = ranges != null && !ranges.isEmpty();
    boolean changed = had != now || (now && !rangesSame(existing, ranges));
    for (Scope scope : stack) {
      scope.marks.remove(value);
    }
    if (now) {
      stack.peekFirst().marks.put(value, ranges);
    }
    return changed;
  }

  /**
   * {@link #rewriteRanges} plus one propagation event. Report rule: the slices were recomputed
   * differently, or nothing differs because the edit was a same-set transformation on the
   * receiver itself ({@code reverse} of a symmetric value, {@code setLength} to the current
   * length) — see {@link #reportsEdit}.
   *
   * @param value the mutable value the edit rearranged
   * @param ranges the recomputed set
   * @param op the kind of edit
   * @param from the value it derived from, or null
   * @param a the first numeric operand, or 0
   * @param b the second numeric operand, or 0
   * @since 1.2.0
   */
  static void rewriteRanges(
      Object value, ArrayList<Range> ranges, OpKind op, Object from, int a, int b) {
    boolean changed = rewriteRangesChanged(value, ranges);
    if (PROPS != null && reportsEdit(changed, from, value)) {
      firePropagation(op, from, value, a, b);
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
    setRangesBoundedChanged(value, ranges);
  }

  /** {@link #setRangesBounded} that also answers whether the stored marks changed. */
  static boolean setRangesBoundedChanged(Object value, ArrayList<Range> ranges) {
    if (ranges != null && ranges.size() > MAX_RANGES_PER_VALUE) {
      ArrayList<Range> folded = foldSameSource(ranges);
      ranges = folded.size() > MAX_RANGES_PER_VALUE ? coalesce(folded) : folded;
    }
    return setRangesChanged(value, ranges);
  }

  /**
   * {@link #setRangesBounded} plus one propagation event; see {@link #setRanges(Object,
   * ArrayList, OpKind, Object, int, int)}.
   *
   * <p>An event is fired only when this frame needs to report its edit (see {@link
   * #reportsEdit}): a second description of the same edit (the constructor advice re-writing
   * what the woven {@code append} already wrote) must not add a node to a store's chain.
   *
   * @param value the value the edit produced
   * @param ranges its slices
   * @param op the kind of edit
   * @param from the value it derived from, or null
   * @param a the first numeric operand, or 0
   * @param b the second numeric operand, or 0
   * @since 1.2.0
   */
  static void setRangesBounded(
      Object value, ArrayList<Range> ranges, OpKind op, Object from, int a, int b) {
    boolean changed = setRangesBoundedChanged(value, ranges);
    if (PROPS != null && reportsEdit(changed, from, value)) {
      firePropagation(op, from, value, a, b);
    }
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

  /**
   * Adds {@code ranges} to {@code value}.
   *
   * <p>A single slice the value already carries exactly (window, source and link) is a no-op:
   * folding it in would produce the same coverage. The check is limited to the one-slice case,
   * which is every append, so a multi-slice addition keeps the merge path unchanged.
   */
  static void addRanges(Object value, ArrayList<Range> ranges) {
    addRangesChanged(value, ranges);
  }

  /**
   * {@link #addRanges} that also answers whether the stored marks changed; see {@link
   * #setRangesChanged}. The no-op answers false for all three ways an append can add nothing: an
   * empty pending list, a slice the value already covers exactly, and an in-place extension that
   * lands on the span it already holds.
   *
   * @param value the value gaining slices
   * @param ranges the slices it gained
   * @return true when the stored slice set differs from what it was
   */
  static boolean addRangesChanged(Object value, ArrayList<Range> ranges) {
    // Same shape as setRanges: fetch the stack, reject the empty one, then peekFirst(), so the
    // non-null fact reaches the compiler rather than a nullable top() it can speculate against.
    ArrayDeque<Scope> stack = STACK.get();
    if (stack.isEmpty() || value == null || ranges == null || ranges.isEmpty()) {
      return false;
    }
    Scope top = stack.peekFirst();
    ArrayList<Range> existing = top.marks.get(value);
    if (existing == null) {
      top.marks.put(value, ranges);
      return true;
    }
    // A builder appended one source's text repeatedly is the single most common chain. When the
    // only pending range is the same source and starts exactly where the last span ends, extending
    // that span in place answers with the same result foldSameSource would build, without
    // allocating a map and a second list (measured: the fold was most of a builder appends cost).
    if (ranges.size() == 1) {
      Range only = ranges.get(0);
      if (containsExact(existing, only)) {
        return false;
      }
      if (extendInPlace(existing, only)) {
        return true;
      }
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
    return true;
  }

  /** Whether {@code ranges} holds a slice identical to {@code wanted}, link included. */
  private static boolean containsExact(ArrayList<Range> ranges, Range wanted) {
    for (int i = 0; i < ranges.size(); i++) {
      Range range = ranges.get(i);
      if (range.start == wanted.start && range.end == wanted.end && range.via == wanted.via) {
        String a = range.source;
        String b = wanted.source;
        if (a == null ? b == null : a.equals(b)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * {@link #addRanges} plus one propagation event; see {@link #setRanges(Object, ArrayList, OpKind,
   * Object, int, int)}.
   *
   * <p>An event is fired only when the marks changed; a slice the value already covers adds no
   * node.
   *
   * @param value the value the edit produced
   * @param ranges the slices it gained
   * @param op the kind of edit
   * @param from the value it derived from, or null
   * @param a the first numeric operand, or 0
   * @param b the second numeric operand, or 0
   * @since 1.2.0
   */
  static void addRanges(
      Object value, ArrayList<Range> ranges, OpKind op, Object from, int a, int b) {
    boolean changed = addRangesChanged(value, ranges);
    if (PROPS != null && reportsEdit(changed, from, value)) {
      firePropagation(op, from, value, a, b);
    }
  }

  /**
   * Collapse touching or overlapping ranges of one source into one span without sorting the whole
   * list: walk the ranges and merge into a small source-indexed table. Below ~2 ranges there is
   * nothing to do. This is the "fingerprint the source" half of bounded amplification — a long
   * string assembled from one request value keeps one span per source instead of one per append.
   */
  /**
   * Whether {@code next} extends the last span of {@code existing} in place: same source, starts at
   * or before that span's end, and no other range in the list would need the fold's reordering
   * (callers only pass a single pending range). Extending the last span reproduces exactly what
   * {@link #foldSameSource} would compute for that case.
   */
  static boolean extendInPlace(ArrayList<Range> existing, Range next) {
    if (existing.isEmpty() || next == null || next.start >= next.end
        || next.source == null) {
      return false;
    }
    Range last = existing.get(existing.size() - 1);
    if (last.source == null || !last.source.equals(next.source) || last.start >= last.end) {
      return false;
    }
    if (next.start > last.end) {
      return false; // a clean gap separates them: a new run is needed, not an extension
    }
    int end = Math.max(last.end, next.end);
    existing.set(existing.size() - 1, new Range(last.start, end, last.source));
    return true;
  }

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
    // Still over the cap after run-folding. Two things are being balanced, and they pull in
    // opposite directions:
    //
    //  * Coverage and source labels. "Keep the widest runs" was the first policy and lost most of
    //    the coverage on the shape that hits this limit: 300 one-char tainted runs separated by
    //    clean text kept 64 of them, so three quarters of the tainted characters became unmarked.
    //    Per-source spans keep every label but a value made of thousands of distinct sources then
    //    carries thousands of spans, which is the memory growth this cap exists to stop.
    //
    //  * The fix is two steps: merge into one span per source (thousands of runs of one label
    //    collapse to one span), and if there are still more sources than the cap allows, merge
    //    them all into a single whole-value span. That last step drops the per-source attribution
    //    but keeps BOTH the source set (the spans still name their labels on the sink side, which
    //    reads the label list, not the slices) and tainted-ness. Precision is the only cost, and it
    //    is already the documented price of a bounded shadow.
    ArrayList<Range> perSource = spanPerSource(out);
    if (perSource.size() <= MAX_RANGES_PER_VALUE) {
      return perSource;
    }
    // More distinct source labels than the cap allows entries. Keeping one entry per label keeps
    // every label but not the entry count; that is the only way to be both bounded and lossless,
    // and it is not bounded. So the value collapses to ONE span whose label is the joined label
    // set: a sink reading the labels still sees every origin, tainted-ness is unchanged, and the
    // value costs one entry instead of thousands. This is the shape a batch job that concatenates
    // thousands of request fragments gets, and it is exactly the case the cap exists for.
    StringBuilder all = new StringBuilder();
    for (int i = 0; i < perSource.size(); i++) {
      if (i > 0) {
        all.append('|');
      }
      String s = perSource.get(i).source;
      if (s != null) {
        all.append(s);
      }
    }
    ArrayList<Range> one = new ArrayList<Range>(1);
    one.add(new Range(0, valueLengthOf(perSource), all.toString()));
    return one;
  }

  /** The result length a coalesced span should cover: the widest end across the given spans. */
  private static int valueLengthOf(ArrayList<Range> ranges) {
    int max = 0;
    for (int i = 0; i < ranges.size(); i++) {
      if (ranges.get(i).end > max) {
        max = ranges.get(i).end;
      }
    }
    return max;
  }

  /**
   * One span per source, from the first run's start to the last run's end. Used only when a value
   * carries more separated runs than {@link #MAX_RANGES_PER_VALUE}; callers keep at most one entry
   * per source, which is far fewer than the cap in any real value (a request has a handful of
   * sources). The merged span may cover clean text between the runs; that is the documented
   * trade-off (precision for coverage), not an accident.
   */
  static ArrayList<Range> spanPerSource(ArrayList<Range> ranges) {
    ArrayList<Range> sorted = new ArrayList<Range>(ranges);
    java.util.Collections.sort(sorted, BY_SOURCE_THEN_WINDOW);
    ArrayList<Range> out = new ArrayList<Range>();
    String current = null;
    int start = 0;
    int end = 0;
    boolean open = false;
    for (Range range : sorted) {
      if (range.source == null) {
        continue;
      }
      if (open && range.source.equals(current)) {
        // Same source, a later run: extend the span across the gap.
        if (range.start < start) {
          start = range.start;
        }
        if (range.end > end) {
          end = range.end;
        }
        continue;
      }
      if (open) {
        out.add(new Range(start, end, current));
      }
      current = range.source;
      start = range.start;
      end = range.end;
      open = true;
    }
    if (open) {
      out.add(new Range(start, end, current));
    }
    return out;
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
    if (nesting[0] > 0) {
      return;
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
      if (dispatchDepth[0] > 0) {
        continue;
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

  /**
   * Cross-thread links: a {@code CompletableFuture}'s completion value is produced on a pool
   * thread and read back on the request thread, so a per-thread {@code Scope} link cannot carry
   * it. The entry is weak on both sides (a completed future and its value are short-lived), and
   * it is consulted only when the per-thread link resolves to nothing — a cold fallback, not the
   * hot path.
   */
  private static final java.util.Map<Object, Object> SHARED_VIAS =
      new java.util.concurrent.ConcurrentHashMap<Object, Object>();

  /** Record that {@code value} re-exports {@code carrier}'s marks across threads (weak). */
  public static void setViaShared(Object value, Object carrier) {
    if (value == null || carrier == null || value == carrier || !hasScope()) {
      return;
    }
    // A String can be an interned constant shared process-wide ("safe", "true"): linking it here
    // would mark it for every later request. The cross-thread table is for a future/stage object,
    // never for text.
    if (value instanceof CharSequence) {
      return;
    }
    // Drop the stale entries first: their referents are likely collected by now, and the table
    // would otherwise grow for the JVM's lifetime. An explicit loop, not removeIf: a lambda in
    // this bootstrap-injected class would pull in LambdaMetafactory.
    java.util.Iterator<Object> it = SHARED_VIAS.values().iterator();
    while (it.hasNext()) {
      Object entry = it.next();
      if (entry instanceof WeakValue && ((WeakValue) entry).get() == null) {
        it.remove();
      }
    }
    if (SHARED_VIAS.size() > 4096) {
      SHARED_VIAS.clear();
    }
    SHARED_VIAS.put(new WeakKey(value), new WeakValue(carrier));
  }

  /** The cross-thread carrier of {@code value}, or {@code null} when none was recorded. */
  public static Object sharedCarrierOf(Object value) {
    // The table is empty for almost every request (only a CompletableFuture completion fills it),
    // so the empty check keeps the hot path from paying a hash lookup per value.
    if (SHARED_VIAS.isEmpty() || value == null) {
      return null;
    }
    Object found = SHARED_VIAS.get(new WeakKey(value));
    return found instanceof WeakValue ? ((WeakValue) found).get() : null;
  }

  /** A weak identity key: a future must not be pinned alive by the link table. */
  static final class WeakKey extends java.lang.ref.WeakReference<Object> {
    private final int hash;

    WeakKey(Object referent) {
      super(referent);
      this.hash = System.identityHashCode(referent);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof WeakKey)) {
        return false;
      }
      Object mine = get();
      return mine != null && mine == ((WeakKey) other).get();
    }
  }

  /** A weak carrier reference. */
  static final class WeakValue extends java.lang.ref.WeakReference<Object> {
    WeakValue(Object referent) {
      super(referent);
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

  /**
   * The parse source recorded in the current scope, or the last one recorded on this thread.
   * A DOM parse has no per-node window link, so the document's parse source is remembered scope
   * wide and a later {@code getTextContent()} resolves the attacker text through it.
   */
  private static final ThreadLocal<Object> PARSE_SOURCE = new ThreadLocal<Object>();

  /** Remember {@code source} as this thread's parse source (a parser saw attacker bytes). */
  public static void recordParseSource(Object source) {
    if (!hasScope() || source == null || !hasAnyMark(source)) {
      return;
    }
    PARSE_SOURCE.set(source);
  }

  /** The last parse source recorded on this thread, or {@code null}. */
  public static Object recordedParseSource() {
    return hasScope() ? PARSE_SOURCE.get() : null;
  }

  public static Object capture() {
    if (STORE != null) {
      return store().capture();
    }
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
    return new SnapshotData(scopes, sourceIdsOf(stack));
  }

  public static void restore(Object snapshot) {
    if (STORE != null) {
      store().restore(snapshot);
      return;
    }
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
      long sourceId = i < data.sourceIds.length ? data.sourceIds[i] : 0L;
      Scope scope = new Scope(sourceId);
      IdentityHashMap<Object, ArrayList<Range>> saved = data.scopes.get(i);
      for (Map.Entry<Object, ArrayList<Range>> entry : saved.entrySet()) {
        // A {@link Range} is immutable (every field final), and the snapshot's lists are built by
        // capture and never handed back to the thread that owns them, so the restored scope can
        // share them: only the outer map is copied. Deep-copying here measured a second full
        // clone of every mark on every activate, which is half of a hand-off's cost.
        scope.marks.put(entry.getKey(), new ArrayList<Range>(entry.getValue()));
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
   * A one-slot per-thread counter ({@code DEPTH}, {@code RENDER_DEPTH}, {@code DISPATCH_DEPTH}).
   *
   * <p>Named, not anonymous (the bootstrap list names it), and initialised here rather than at the
   * call site. The call-site shape ({@code get(); if (x == null) new int[1]; set(x);}) hands C2 a
   * nullable return whose non-null path had never been taken on a freshly started thread; the
   * first advice call on such a thread then failed that speculation ({@code null_check},
   * {@code make_not_entrant} — measured on the first request after a quiet startup as soon as a
   * pool thread was warm). Allocating inside {@code initialValue()} removes the nullable return.
   */
  static final class PerThreadCounter extends ThreadLocal<int[]> {
    @Override
    protected int[] initialValue() {
      return new int[1];
    }
  }

  /** Both halves use it; see {@link #EXEC_FRAMES}. */
  static final class ExecFrames extends ThreadLocal<ArrayDeque<Boolean>> {
    @Override
    protected ArrayDeque<Boolean> initialValue() {
      return new ArrayDeque<Boolean>();
    }
  }

  /**
   * Whether this thread's stack exists at all. Package-private for the test that pins the invariant
   * every taint helper's compiled profile depends on; a null stack is a bug, not a state.
   *
   * @return true when the thread-local stack is non-null
   */
  /**
   * This thread's scope deque, for helpers in this package that need the innermost scope.
   *
   * @return the deque, never null
   */
  static ArrayDeque<Scope> scopeStack() {
    return STACK.get();
  }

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
