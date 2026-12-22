import java.util.ArrayDeque;

/**
 * The remaining JIT speculation a warm-up cannot fully retire: an empty {@code ArrayDeque} read
 * with a single observed answer, then flipped by the first request.
 *
 * <p>{@code TaintBridge.lookup} and its siblings open with "is the scope stack empty". During
 * startup that answer is <em>always</em> true, so C2 compiles {@code ArrayDeque.isEmpty()}
 * ({@code head == tail}) against that single value; the first scope that opens flips it and the
 * method is made not entrant. A non-null deque does not help, and neither does a bounded one — the
 * never-taken branch is inside the JDK method, not in the bridge's own code.
 *
 * <p>Run it and read the deopt log:
 *
 * <pre>
 *   javac -d . DequeFlip.java
 *   java -Xlog:deoptimization=debug -cp . DequeFlip
 * </pre>
 *
 * <p>Expected (3.0x s is the moment the scope opens):
 *
 * <pre>
 *   [3.02s] java.util.ArrayDeque.isEmpty()Z trap_bci=8 unstable_if reinterpret
 * </pre>
 *
 * <p>The engine's answer is the install-time warm-up, not a structural change: TaintWarmup calls
 * the helpers alternating "no scope" and "one scope" inside one loop, so neither answer is ever the
 * only one on record when C2 compiles. This example exists so a future edit cannot quietly drop
 * that interleaving on the theory that "the deque is never null, so there is nothing to fold".
 */
public final class DequeFlip {

  static volatile long sink;

  /** Unbounded, like a plain per-thread stack. */
  static final ArrayDeque<Object> UNBOUNDED = new ArrayDeque<Object>();

  /** Bounded-at-1, the shape {@code EmptyScopeStack} considered; it does not avoid the flip. */
  static final ArrayDeque<Object> BOUNDED = new ArrayDeque<Object>(1);

  /** The lookup shape: reject the empty stack, then read the top scope. */
  static long lookup(ArrayDeque<Object> stack) {
    if (stack.isEmpty()) {
      return 0;
    }
    return stack.peekFirst().hashCode();
  }

  public static void main(String[] args) throws Exception {
    ArrayDeque<Object> stack = Boolean.getBoolean("bounded") ? BOUNDED : UNBOUNDED;
    // Startup: no scope, so every read sees the stack empty.
    long end = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < end) {
      sink += lookup(stack);
    }
    // The first request opens a scope on the main thread.
    stack.addFirst(new Object());
    sink += lookup(stack);
    stack.removeFirst();
    // (A new application thread produces the same shape through its ThreadLocal initial value:
    // the deque exists, starts empty, and is populated by that thread's first request.)
    Thread worker = new Thread(() -> sink += lookup(stack));
    worker.start();
    worker.join();
    System.out.println("done " + (sink & 1));
  }
}
