package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;

/**
 * The duplicate write, priced at depth. One container copy costs a handful of events and a few
 * hundred bytes, which is below the noise of a ~150 ns call on this shared box; a chain of {@code
 * k} nested copies pays the same duplicate k times, so the absolute difference between the two
 * builds grows with k while the noise does not.
 *
 * <p>Measured in the deployment shape: a {@link TaintBridge.PropagationObserver} is attached, as
 * the collector attaches one, and the observer only counts (allocating nothing), so the numbers
 * are the engine's own work per call: allocated bytes, propagation events delivered, and
 * per-thread CPU time (best of several batches).
 *
 * <p>Each row is run on a marked payload (propagation actually runs) next to the same chain on a
 * clean one (nothing to propagate: the woven floor), so the gap is what the reentry chain costs a
 * request.
 */
public final class DeepCopyProbe {

  interface Step {
    Object run();
  }

  private static final int BATCH = 1000;
  private static final int ROUNDS = 9;
  private static final long[] SINK = new long[1];
  private static long events;

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean)
          java.lang.management.ManagementFactory.getThreadMXBean();

  private static String marked;
  private static String clean;

  static final class Counter implements TaintBridge.PropagationObserver {
    @Override
    public void onPropagation(TaintBridge.OpKind op, Object from, Object result, int a, int b) {
      events++;
    }
  }

  private static int len(Object v) {
    return v instanceof CharSequence ? ((CharSequence) v).length() : -1;
  }

  private static void reset() {
    Taint.closeScope();
    Taint.openScope();
    Taint.tag(marked, "http.parameter:q");
  }

  /**
   * Bytes this thread has allocated so far. Resolved reflectively: the benchmark module compiles
   * at {@code --release 8}, and {@code getCurrentThreadAllocatedBytes} does not exist in the Java 8
   * API, though it is present in every VM the benchmark runs on.
   */
  private static long allocated() {
    try {
      return ((Number) ALLOCATED.invoke(THREADS)).longValue();
    } catch (Exception e) {
      return 0L;
    }
  }

  private static final java.lang.reflect.Method ALLOCATED;

  static {
    java.lang.reflect.Method m = null;
    try {
      m = com.sun.management.ThreadMXBean.class.getMethod("getCurrentThreadAllocatedBytes");
    } catch (Exception ignored) {
      // 0L from allocated() then: the byte column is informational in that case.
    }
    ALLOCATED = m;
  }

  private static long bytesPerCall(Step step) {
    reset();
    for (int i = 0; i < BATCH; i++) {
      SINK[0] += len(step.run());
    }
    long best = Long.MAX_VALUE;
    for (int r = 0; r < ROUNDS; r++) {
      reset();
      long before = allocated();
      for (int i = 0; i < BATCH; i++) {
        SINK[0] += len(step.run());
      }
      long after = allocated();
      if (after - before < best) {
        best = after - before;
      }
    }
    return best / BATCH;
  }

  private static long nanosPerCall(Step step) {
    reset();
    for (int i = 0; i < BATCH; i++) {
      SINK[0] += len(step.run());
    }
    long best = Long.MAX_VALUE;
    for (int r = 0; r < ROUNDS; r++) {
      reset();
      long before = THREADS.getCurrentThreadCpuTime();
      for (int i = 0; i < BATCH; i++) {
        SINK[0] += len(step.run());
      }
      long after = THREADS.getCurrentThreadCpuTime();
      if (after - before < best) {
        best = after - before;
      }
    }
    return best / BATCH;
  }

  /** A chain of {@code k} nested copies of a builder that already carries the payload. */
  private static Step copies(final String payload, final int k) {
    return () -> {
      StringBuilder sb = new StringBuilder("select * from t where id = ").append(payload);
      for (int i = 0; i < k; i++) {
        sb = new StringBuilder(sb);
      }
      return sb.toString();
    };
  }

  private static void report(String name, Step step) {
    reset();
    long before = events;
    step.run();
    long ev = events - before;
    System.out.println("DEEP " + name + " events=" + ev + " bytes=" + bytesPerCall(step)
        + " ns=" + nanosPerCall(step));
  }

  public static void main(String[] args) {
    System.out.println("PROBE loader="
        + (TaintBridge.class.getClassLoader() == null ? "bootstrap" : "application"));
    TaintBridge.addPropagationObserver(new Counter());
    Taint.openScope();
    marked = new String("abcdefghijklmnopqrstuvwxyz0123456789");
    Taint.tag(marked, "http.parameter:q");
    clean = new String("abcdefghijklmnopqrstuvwxyz0123456789");

    for (int k : new int[] {1, 5, 20}) {
      report("k" + k + "-marked", copies(marked, k));
      report("k" + k + "-clean", copies(clean, k));
    }

    Taint.closeScope();
    System.out.println("SINK " + SINK[0]);
  }
}
