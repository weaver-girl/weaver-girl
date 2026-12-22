import java.util.ArrayDeque;

/**
 * The residual JIT speculation a warm-up has to retire: an empty {@code ArrayDeque} read whose
 * answer is the same on every startup call, flipped by the first request.
 *
 * <p>Two candidate structural fixes for the shape {@code docs/examples/DequeFlip.java} describes,
 * with the warm-up from {@code TaintWarmup} as the control:
 *
 * <ul>
 *   <li>{@code plain}: {@code if (stack.isEmpty()) return;} — today's bridge shape.
 *   <li>{@code sentinel}: keep one sentinel object at the bottom and test {@code size() <= 1}
 *       ("was this a structural fix keeping the deque non-empty?" — the answer is no: the trap
 *       moves into the bridge's own method, it is not removed).
 * </ul>
 *
 * <p>Run all four combinations:
 *
 * <pre>
 *   javac -d . SentinelStack.java
 *   for m in plain sentinel; do for w in false true; do
 *     java -Xlog:deoptimization=debug -Dmode=$m -Dwarm=$w -cp . SentinelStack
 *   done; done
 * </pre>
 *
 * <p>Measured on Corretto 21 (2026-12-16): without the warm-up, {@code plain} deoptimizes
 * {@code ArrayDeque.isEmpty} and {@code sentinel} deoptimizes its own {@code sentinel()} method —
 * the flip is only moved, never removed. With the interleaved warm-up neither deoptimizes on the
 * first request. That is why the engine's answer is the warm-up, and why a sentinel-based stack
 * must not replace it (a sentinel that exists with no request open also makes "is there a scope"
 * permanently true, changing every {@code hasScope()} decision).
 */
public final class SentinelStack {

  private static volatile long sink;

  private static final Object SENTINEL = new Object();

  private static final ThreadLocal<ArrayDeque<Object>> PLAIN =
      new ThreadLocal<ArrayDeque<Object>>() {
        @Override
        protected ArrayDeque<Object> initialValue() {
          return new ArrayDeque<Object>();
        }
      };

  private static final ThreadLocal<ArrayDeque<Object>> SENTINELED =
      new ThreadLocal<ArrayDeque<Object>>() {
        @Override
        protected ArrayDeque<Object> initialValue() {
          ArrayDeque<Object> deque = new ArrayDeque<Object>();
          deque.addFirst(SENTINEL);
          return deque;
        }
      };

  private SentinelStack() {}

  /** Today's bridge shape: reject the empty stack, then read the top. */
  private static long plain() {
    ArrayDeque<Object> stack = PLAIN.get();
    if (stack.isEmpty()) {
      return 0L;
    }
    return stack.peekFirst().hashCode();
  }

  /** The proposed sentinel shape: one reserved slot means "no scope". */
  private static long sentinel() {
    ArrayDeque<Object> stack = SENTINELED.get();
    if (stack.size() <= 1) {
      return 0L;
    }
    return stack.peekFirst().hashCode();
  }

  /**
   * The TaintWarmup shape: both answers in one loop, ending on the state a request arrives in.
   * Without this, whichever answer the quiet phase sees becomes the only one on record.
   */
  private static void warm() {
    for (int i = 0; i < 800; i++) {
      PLAIN.get().addFirst(new Object());
      sink += plain();
      PLAIN.get().removeFirst();
      SENTINELED.get().addFirst(new Object());
      sink += sentinel();
      SENTINELED.get().removeFirst();
      sink += plain();
      sink += sentinel();
    }
    // Last observed shape = a populated stack.
    PLAIN.get().addFirst(new Object());
    SENTINELED.get().addFirst(new Object());
    sink += plain();
    sink += sentinel();
    PLAIN.get().removeFirst();
    SENTINELED.get().removeFirst();
  }

  public static void main(String[] args) throws Exception {
    String mode = System.getProperty("mode", "plain");
    if (Boolean.getBoolean("warm")) {
      warm();
    }
    boolean useSentinel = "sentinel".equals(mode);
    // Three seconds of startup work: every read sees "no scope".
    long end = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < end) {
      sink += useSentinel ? sentinel() : plain();
    }
    // The first request opens a scope on this thread.
    if (useSentinel) {
      SENTINELED.get().addFirst(new Object());
    } else {
      PLAIN.get().addFirst(new Object());
    }
    for (int i = 0; i < 200_000; i++) {
      sink += useSentinel ? sentinel() : plain();
    }
    System.out.println("done " + (sink & 1L));
  }
}
