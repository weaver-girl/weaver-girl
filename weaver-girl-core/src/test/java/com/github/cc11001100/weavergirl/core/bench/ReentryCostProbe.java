package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import com.github.cc11001100.weavergirl.api.taint.TaintRange;
import java.util.ArrayList;
import java.util.List;

/**
 * Counts what one logical string edit costs a product store: the number of
 * {@link TaintBridge.PropagationObserver} events (flow edges), the exact slice list (ranges), and
 * — under {@code cost} mode — the wall time one call pays inside a request scope.
 *
 * <p>It must run on a JVM started with {@code -javaagent:weaver-girl-agent.jar=taint=true}; a
 * plain surefire fork attaches Byte Buddy after the JDK is loaded and the propagation observer
 * pipeline is not reliable there, so its numbers are not evidence. {@code ReentryCostProbeTest}
 * launches this class in a child JVM with the agent for exactly that reason.
 *
 * <p>Discipline that makes the numbers meaningful: the receiver and every argument are built
 * <em>before</em> the observer is attached, so the setup work (which is itself woven) is outside
 * the window. Only the single operation under test runs while the observer listens.
 *
 * <p>Two modes, selected by {@code args[0]}:
 *
 * <ul>
 *   <li>{@code inventory} (default) — one call per case, prints {@code CASE name events=…
 *       ranges=…}. This is the regression-guarded shape.
 *   <li>{@code cost} — one call per case, prints {@code COST name ns=<best-of-batches>} next to
 *       one unmarked reference batch, so the same JVM yields both "woven and marked" and "unmarked"
 *       rows. The gap is the propagation cost the reentry chains pay.
 * </ul>
 *
 * <p>See {@code docs/string-reentry-chains.md} for how to read the output.
 */
public final class ReentryCostProbe {

  interface Step {
    Object run() throws Exception;
  }

  static final class Recorder implements TaintBridge.PropagationObserver {
    /**
     * Raw rows ({op, from, result, a, b}), never rendered inside the observer: building a
     * description concatenates strings, which is itself woven work, and it would run inside the
     * measured window on the very values being measured. The rows are rendered after the observer
     * is detached.
     */
    final List<Object[]> rows = new ArrayList<Object[]>();

    @Override
    public void onPropagation(TaintBridge.OpKind op, Object from, Object result, int a, int b) {
      rows.add(new Object[] {op, from, result, Integer.valueOf(a), Integer.valueOf(b)});
    }

    private static String describe(Object value) {
      return value == null ? "null" : value.getClass().getSimpleName() + "[" + length(value) + "]";
    }

    List<String> rendered() {
      List<String> out = new ArrayList<String>(rows.size());
      for (Object[] row : rows) {
        out.add(row[0] + " " + describe(row[1]) + " -> " + describe(row[2])
            + " a=" + row[3] + " b=" + row[4]);
      }
      return out;
    }
  }

  private ReentryCostProbe() {}

  private static int length(Object value) {
    return value instanceof CharSequence ? ((CharSequence) value).length() : -1;
  }

  static String tagged(String text) {
    String value = new String(text);
    Taint.tag(value, "http.parameter:q");
    return value;
  }

  /** Runs one operation inside an observer window and prints events + slices. */
  private static void caseOf(String name, Step step) throws Exception {
    Recorder recorder = new Recorder();
    TaintBridge.addPropagationObserver(recorder);
    Object result;
    try {
      result = step.run();
    } finally {
      TaintBridge.removePropagationObserver(recorder);
    }
    List<String> events = recorder.rendered();
    StringBuilder slices = new StringBuilder();
    if (result instanceof CharSequence) {
      for (TaintRange range : Taint.ranges(result)) {
        slices.append('[').append(range.getStart()).append(',').append(range.getEnd()).append(')');
      }
    }
    StringBuilder out = new StringBuilder();
    out.append("CASE ").append(name).append(" events=").append(events.size()
        + " ranges=" + (slices.length() == 0 ? "none" : slices.toString())).append('\n');
    for (String event : events) {
      out.append("      ").append(event).append('\n');
    }
    System.out.println(out);
  }

  // ---- inventory mode --------------------------------------------------------------------

  /** One call per case: what the regression guard asserts (see ReentryCostProbeTest). */
  private static void inventory() throws Exception {
    System.out.println(
        "PROBE loader=" + (TaintBridge.class.getClassLoader() == null ? "bootstrap" : "application"));
    Taint.openScope();
    String p8 = tagged("<script>");
    String pw = tagged("w");

    // Receiver pre-built: "keep:" is a clean 5-char prefix.
    final StringBuilder exact = new StringBuilder("keep:").append(pw);
    final StringBuilder prefixed = new StringBuilder("keep:").append(p8);
    final StringBuffer buffer = new StringBuffer("keep:").append(pw);

    caseOf("builder.toString('keep:'+w)", exact::toString);
    caseOf("new String(builder)", () -> new String(exact));
    caseOf("String.valueOf(builder)", () -> String.valueOf((Object) exact));
    caseOf("StringBuffer.toString()", buffer::toString);
    caseOf("new StringBuffer(builder).toString()", () -> new StringBuffer(exact).toString());
    caseOf("new StringBuilder(builder).toString()", () -> new StringBuilder(exact).toString());

    final StringBuilder appendStringTarget = new StringBuilder("keep:");
    caseOf("sb.append(String)", () -> appendStringTarget.append(pw));
    final StringBuilder appendObjectTarget = new StringBuilder("keep:");
    caseOf("sb.append(Object<String>)", () -> appendObjectTarget.append((Object) pw));
    final StringBuilder appendCharTarget = new StringBuilder().append(pw);
    caseOf("sb.append(char)", () -> appendCharTarget.append('c'));
    final StringBuffer appendBufferTarget = new StringBuffer("keep:");
    caseOf("buffer.append(Object<String>)", () -> appendBufferTarget.append((Object) pw));

    caseOf("String.format(id=%s,w)", () -> String.format("id=%s", pw));
    caseOf("String.join(',',w,w)", () -> String.join(",", pw, pw));
    caseOf("String.concat", () -> pw.concat("r"));
    caseOf("String.trim", pw::trim);
    caseOf("String.toUpperCase", pw::toUpperCase);
    caseOf("String.substring(1)", () -> p8.substring(1));
    caseOf("String.replace(CS,CS)", () -> pw.replace("w", "W"));
    // The other end of the same advice: the literal being replaced *is* the whole payload, so no
    // span survives the walk and the helper declines; the caller's fallback is what lands.
    caseOf("String.replace(drop-payload)", () -> pw.replace("w", ""));

    final StringBuilder insertTarget = new StringBuilder("keep:").append(p8);
    caseOf("sb.insert(0,p)", () -> insertTarget.insert(0, p8));
    final StringBuilder deleteTarget = new StringBuilder("keep:").append(p8);
    caseOf("sb.delete(0,5)", () -> deleteTarget.delete(0, 5));
    caseOf("new String(byte[])", () -> new String(p8.getBytes()));
    final StringBuilder prefixed2 = prefixed;
    caseOf("prefixed builder still exact", () -> prefixed2);

    Taint.closeScope();
  }

  // ---- cost mode -------------------------------------------------------------------------

  /**
   * How many calls one timed batch contains, and how many batches a case runs. Best-of-N over
   * batches (not over individual calls) keeps a single safepoint pause from deciding the number
   * while still dropping the warm-up noise.
   */
  private static final int BATCH = 2000;

  private static final int ROUNDS = 7;

  /** Keeps the results alive: the JIT cannot prove the call dead. */
  private static final long[] SINK = new long[1];

  private static final String LABEL = "http.parameter:q";

  interface Reset {
    void run();
  }

  /**
   * Times {@code step} over {@link #ROUNDS} batches, calling {@code reset} before each batch.
   *
   * <p>{@code reset} reopens the request scope (and re-tags the payload). The scope's mark map is
   * keyed by identity and grows by one entry per result, so without a reset the later batches would
   * measure a hash map several times larger than a real request's — the row would drift upward
   * with the run order instead of measuring the propagation. One scope per request is also the shape
   * a real deployment has.
   *
   * @return the best batch's nanoseconds per call
   */
  /**
   * The clock the batches are timed with. The machine these runs share has a load average well
   * above its core count (other sessions build and benchmark on it), so wall time includes the
   * milliseconds this thread spent descheduled — measured on one run, the same code timed 510 and
   * 1619 ns/call in two adjacent batches, a spread wider than anything the change under test
   * could produce. {@code ThreadMXBean#getCurrentThreadCpuTime} counts only the time this thread
   * was on a CPU, so the descheduling noise is gone; cache and frequency still interfere, but at
   * a magnitude the alternating-pair median can carry.
   *
   * <p>{@code -Dcost.clock=wall} falls back to {@code System.nanoTime} for a quiet machine.
   */
  private static final java.lang.management.ThreadMXBean THREADS =
      java.lang.management.ManagementFactory.getThreadMXBean();

  private static boolean wallClock() {
    return "wall".equals(System.getProperty("cost.clock"));
  }

  private static long now() {
    return wallClock() ? System.nanoTime() : THREADS.getCurrentThreadCpuTime();
  }

  private static long timed(Reset reset, Step step) throws Exception {
    // Warm-up: the first rounds run interpreted and pay the weaving boundary, so they are thrown
    // away before anything is timed.
    reset.run();
    for (int i = 0; i < BATCH; i++) {
      SINK[0] += length(step.run());
    }
    long best = Long.MAX_VALUE;
    boolean resetEachRound = !"false".equals(System.getProperty("cost.reset"));
    for (int round = 0; round < ROUNDS; round++) {
      if (resetEachRound) {
        reset.run();
      }
      long started = now();
      for (int i = 0; i < BATCH; i++) {
        SINK[0] += length(step.run());
      }
      long elapsed = now() - started;
      if (elapsed < best) {
        best = elapsed;
      }
    }
    return best / BATCH;
  }

  /**
   * The reentry chains, built the way an application builds them, timed inside an open scope.
   *
   * <p>Each chain runs twice: once on an unmarked payload (nothing to propagate — the floor a woven
   * JDK call pays) and once on a marked one (the propagation path actually runs). The pair is the
   * number this task is about: the gap is what the reentry chain costs a request, and a change in
   * the gap between runs is what a regression would look like.
   */
  private static void costs() throws Exception {
    System.out.println(
        "PROBE loader=" + (TaintBridge.class.getClassLoader() == null ? "bootstrap" : "application"));
    Taint.openScope();

    final String clean = new String("abcdefghijklmnopqrstuvwxyz0123456789");
    final String marked = tagged("abcdefghijklmnopqrstuvwxyz0123456789");

    Reset cleanReset =
        () -> {
          Taint.closeScope();
          Taint.openScope();
        };
    Reset markedReset =
        () -> {
          Taint.closeScope();
          Taint.openScope();
          // The mark lives in the scope, so reopening it drops the mark: re-tag for the batch.
          Taint.tag(marked, LABEL);
        };

    // The copy chain is the one the duplicate-write suppression removes work from: the container
    // constructor's woven append writes the slices, and before the suppression the exit advice
    // described the same slice set again (second put, second event). This row is the measurement
    // of that suppression, so it is timed next to the chains that pay the new event instead.
    chainOf(
        "container-copy",
        cleanReset,
        () -> new StringBuilder(new StringBuilder("select * from t where id = ").append(clean))
            .toString(),
        markedReset,
        () -> new StringBuilder(new StringBuilder("select * from t where id = ").append(marked))
            .toString());

    chainOf(
        "append-object",
        cleanReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append((Object) clean);
          return sb.toString();
        },
        markedReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append((Object) marked);
          return sb.toString();
        });

    chainOf(
        "builder-insert",
        cleanReset,
        () -> {
          StringBuilder sb = new StringBuilder("/*audit*/select * from t where id = ");
          sb.append(clean);
          sb.insert(0, "/*x*/");
          return sb.toString();
        },
        markedReset,
        () -> {
          StringBuilder sb = new StringBuilder("/*audit*/select * from t where id = ");
          sb.append(marked);
          sb.insert(0, "/*x*/");
          return sb.toString();
        });

    chainOf(
        "builder-delete",
        cleanReset,
        () -> {
          StringBuilder sb = new StringBuilder("/*audit*/select * from t where id = ");
          sb.append(clean);
          sb.delete(0, 9);
          return sb.toString();
        },
        markedReset,
        () -> {
          StringBuilder sb = new StringBuilder("/*audit*/select * from t where id = ");
          sb.append(marked);
          sb.delete(0, 9);
          return sb.toString();
        });

    chainOf(
        "new-string-from-builder",
        cleanReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append(clean);
          return new String(sb);
        },
        markedReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append(marked);
          return new String(sb);
        });

    chainOf(
        "join",
        cleanReset,
        () -> String.join(",", clean, "x"),
        markedReset,
        () -> String.join(",", marked, "x"));

    chainOf(
        "valueof-builder",
        cleanReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append(clean);
          return String.valueOf((Object) sb);
        },
        markedReset,
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ");
          sb.append(marked);
          return String.valueOf((Object) sb);
        });

    Taint.closeScope();
  }

  /**
   * How many times {@link #chainOf} times the pair. On the shared 32-core machine this benchmark
   * runs on, the load average swings between 15 and 40 and a single interleaved pair has a
   * spread of several hundred nanoseconds per call — wider than the change being measured. The
   * median of {@link #CHAIN_PAIRS} interleaved pairs is stable enough to compare builds.
   */
  private static final int CHAIN_PAIRS = 5;

  /**
   * Times one chain {@link #CHAIN_PAIRS} times and prints the median pair.
   *
   * <p>The two payloads are timed alternately inside each pair, so a load spike lands on whichever
   * half it lands on and the median pair is the one least distorted — a build whose gap really
   * moved shows it in four of the five pairs, not in one.
   */
  private static void chainOf(
      String name, Reset cleanReset, Step cleanStep, Reset markedReset, Step markedStep)
      throws Exception {
    long[] unmarkedRuns = new long[CHAIN_PAIRS];
    long[] markedRuns = new long[CHAIN_PAIRS];
    for (int pair = 0; pair < CHAIN_PAIRS; pair++) {
      // Alternate which half goes first so a monotone drift (warming, a scheduler shift) does not
      // favour one payload over the other.
      if ((pair & 1) == 0) {
        unmarkedRuns[pair] = timed(cleanReset, cleanStep);
        markedRuns[pair] = timed(markedReset, markedStep);
      } else {
        markedRuns[pair] = timed(markedReset, markedStep);
        unmarkedRuns[pair] = timed(cleanReset, cleanStep);
      }
    }
    long unmarked = median(unmarkedRuns);
    long marked = median(markedRuns);
    System.out.println(
        "COST " + name + " unmarked=" + unmarked + " marked=" + marked + " gap=" + (marked - unmarked));
  }

  private static long median(long[] values) {
    long[] sorted = values.clone();
    java.util.Arrays.sort(sorted);
    return sorted[sorted.length / 2];
  }

  public static void main(String[] args) throws Exception {
    String mode = args.length == 0 ? "inventory" : args[0];
    if ("cost".equals(mode)) {
      costs();
    } else {
      inventory();
    }
  }
}
