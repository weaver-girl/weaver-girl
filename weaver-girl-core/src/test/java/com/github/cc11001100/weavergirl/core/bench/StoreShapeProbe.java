package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.api.taint.TaintBridge;
import java.util.ArrayList;
import java.util.List;

/**
 * The same deep-copy chain, measured with an observer that does what a collector does with each
 * event: takes the description (<code>op, from, result, a, b</code>) and buffers a row for the
 * report. No observer at all leaves the second write of one edit as dead code — the JVM eliminates
 * it, and an earlier JMH run could not tell the two builds apart for exactly that reason. An
 * observer that only counts still allocates nothing per event, so the duplicate shows up in the
 * event count but not in the time. This probe prices what a deployment pays: one row per event,
 * held until the request ends.
 *
 * <p>Print: events per call, allocated bytes per call (deterministic), and per-thread CPU time
 * (noisy on this shared box; reported, not gated).
 */
public final class StoreShapeProbe {

  interface Step {
    Object run();
  }

  /** One buffered flow row, the shape a collector holds until the request's report. */
  static final class Row {
    final TaintBridge.OpKind op;
    final Object from;
    final Object result;
    final int a;
    final int b;

    Row(TaintBridge.OpKind op, Object from, Object result, int a, int b) {
      this.op = op;
      this.from = from;
      this.result = result;
      this.a = a;
      this.b = b;
    }
  }

  static final class Buffering implements TaintBridge.PropagationObserver {
    final List<Row> rows = new ArrayList<Row>();

    @Override
    public void onPropagation(TaintBridge.OpKind op, Object from, Object result, int a, int b) {
      rows.add(new Row(op, from, result, a, b));
    }
  }

  private static final int BATCH = 1000;
  private static final int ROUNDS = 7;
  private static final long[] SINK = new long[1];

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean)
          java.lang.management.ManagementFactory.getThreadMXBean();

  private static final java.lang.reflect.Method ALLOCATED;

  private static String marked;
  private static Buffering observer;

  static {
    java.lang.reflect.Method m = null;
    try {
      m = com.sun.management.ThreadMXBean.class.getMethod("getCurrentThreadAllocatedBytes");
    } catch (Exception ignored) {
      // keep null: the byte column reports 0 then
    }
    ALLOCATED = m;
  }

  private static long allocated() {
    try {
      return ((Number) ALLOCATED.invoke(THREADS)).longValue();
    } catch (Exception e) {
      return 0L;
    }
  }

  private static int len(Object v) {
    return v instanceof CharSequence ? ((CharSequence) v).length() : -1;
  }

  private static void reset() {
    Taint.closeScope();
    Taint.openScope();
    Taint.tag(marked, "http.parameter:q");
    // The previous request's rows are released here, outside the window, exactly as a request
    // end would drop them.
    observer.rows.clear();
  }

  private static void measure(String name, final int k) {
    Step step =
        () -> {
          StringBuilder sb = new StringBuilder("select * from t where id = ").append(marked);
          for (int i = 0; i < k; i++) {
            sb = new StringBuilder(sb);
          }
          return sb.toString();
        };
    reset();
    for (int i = 0; i < BATCH; i++) {
      SINK[0] += len(step.run());
    }
    reset();
    long evBefore = observer.rows.size();
    step.run();
    long events = observer.rows.size() - evBefore;

    long bestBytes = Long.MAX_VALUE;
    long bestNanos = Long.MAX_VALUE;
    for (int r = 0; r < ROUNDS; r++) {
      reset();
      long b0 = allocated();
      long t0 = THREADS.getCurrentThreadCpuTime();
      for (int i = 0; i < BATCH; i++) {
        SINK[0] += len(step.run());
      }
      long d = allocated() - b0;
      long t = THREADS.getCurrentThreadCpuTime() - t0;
      if (d < bestBytes) {
        bestBytes = d;
      }
      if (t < bestNanos) {
        bestNanos = t;
      }
    }
    System.out.println("STORE k" + k + " events=" + events + " bytes=" + bestBytes / BATCH
        + " ns=" + bestNanos / BATCH + " rowsPerCall=" + observer.rows.size());
  }

  public static void main(String[] args) {
    TaintBridge.addPropagationObserver(observer = new Buffering());
    Taint.openScope();
    marked = new String("abcdefghijklmnopqrstuvwxyz0123456789");
    Taint.tag(marked, "http.parameter:q");

    measure("k1", 1);
    measure("k5", 5);
    measure("k20", 20);

    Taint.closeScope();
    System.out.println("SINK " + SINK[0]);
  }
}
