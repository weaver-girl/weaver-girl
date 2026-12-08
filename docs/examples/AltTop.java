import java.util.ArrayDeque;

/**
 * A/B reproduction for the {@code top()==null} speculation described in
 * {@code docs/jit-deopt-explained.md} section 4.5.
 *
 * <p>Two methods do the same work; they differ only in <em>where</em> the "no scope" check happens:
 *
 * <ul>
 *   <li>{@code useA()}: calls a helper that returns null for the empty stack. C2 compiles the
 *       helper with "always null" and folds the caller's null check, so the first populated call
 *       deoptimizes it ({@code null_assert_or_unreached0}).
 *   <li>{@code useB()}: rejects the empty stack and calls {@code peekFirst()} in the same frame.
 *       There is no nullable value to fold, so the flip does not deoptimize.
 * </ul>
 *
 * <p>Run both and diff the deoptimization logs:
 *
 * <pre>
 *   javac -d . AltTop.java
 *   java -Xlog:deoptimization=debug -Dwhich=A -cp . AltTop   # useA made not entrant
 *   java -Xlog:deoptimization=debug -Dwhich=B -cp . AltTop   # no useB deopt
 * </pre>
 *
 * <p>No agent is needed: this isolates the JIT behaviour from the rest of the engine.
 */
public final class AltTop {

  static final ThreadLocal<ArrayDeque<Object>> STACK =
      new ThreadLocal<ArrayDeque<Object>>() {
        @Override
        protected ArrayDeque<Object> initialValue() {
          return new ArrayDeque<Object>();
        }
      };

  static final class Scope {
    final Object marks = new Object();
  }

  // (A) helper returning null, the shape TaintBridge.top() used to have.
  static Scope top() {
    ArrayDeque<Object> stack = STACK.get();
    if (stack.isEmpty()) {
      return null;
    }
    return (Scope) stack.peekFirst();
  }

  static void useA() {
    Scope t = top();
    if (t == null) {
      return;
    }
    mark(t);
  }

  static void mark(Scope t) {
    hot(t);
  }

  // Kept opaque enough that the JIT cannot delete the call.
  static void hot(Scope t) {
    long v = System.nanoTime();
    if ((v & 0xffff) == 0x1234) {
      System.out.print(t);
    }
  }

  // (B) the check and the value fetch happen in the caller's frame.
  static void useB() {
    ArrayDeque<Object> stack = STACK.get();
    if (stack.isEmpty()) {
      return;
    }
    mark((Scope) stack.peekFirst());
  }

  public static void main(String[] args) {
    String which = System.getProperty("which", "A");
    // Phase 1: no scope. The profile C2 sees is a single answer, "the stack is empty".
    long end = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < end) {
      if (which.equals("A")) {
        useA();
      } else {
        useB();
      }
    }
    // Phase 2: the first request opens a scope. The answer flips, once.
    STACK.get().addFirst(new Scope());
    if (which.equals("A")) {
      useA();
    } else {
      useB();
    }
    System.out.println("done " + which);
  }

  private AltTop() {}
}
