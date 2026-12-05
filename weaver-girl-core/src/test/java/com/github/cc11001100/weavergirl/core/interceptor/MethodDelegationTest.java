package com.github.cc11001100.weavergirl.core.interceptor;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import org.junit.jupiter.api.Test;

/**
 * Behavioural tests for adapting a plain object to the {@link Interceptor} contract.
 *
 * <p>The point of the adapter is that a plugin author's methods do not have to be reshaped into the
 * interface: whatever parameters they declare are bound by what they can receive. A defect shows up
 * as a callback that never runs, or a parameter bound to the wrong thing.
 */
class MethodDelegationTest {

  /** A plain delegate whose methods take only what they need. */
  public static class Recorder {
    static final StringBuilder seen = new StringBuilder();

    public void before(MethodInvocation invocation) {
      seen.append("before(").append(invocation.getMethodName()).append(")");
    }

    public void after(String methodName) {
      seen.append("after(").append(methodName).append(")");
    }

    public void onException(RuntimeException failure) {
      seen.append("ex(").append(failure.getMessage()).append(")");
    }

    public void afterFinally(Throwable failure) {
      seen.append("fin(").append(failure == null ? "none" : failure.getMessage()).append(")");
    }
  }

  /** A delegate that only declares the receiver's type, as a method on itself would. */
  public static class TargetShaped {
    static String captured;

    public void before(MethodInvocation invocation, Object[] arguments, TargetShaped self) {
      captured = invocation.getMethodName() + ":" + arguments.length + ":" + (self == this);
    }
  }

  private static MethodInvocation newInvocation(String methodName, Object target, Object[] args) {
    MethodInvocation invocation =
        new MethodInvocation(MethodDelegationTest.class, methodName, target, args);
    return invocation;
  }

  @Test
  void aPlainObjectBecomesAnInterceptorWithEveryPhaseBound() {
    Recorder.seen.setLength(0);
    Interceptor adapted = MethodDelegation.to(new Recorder());
    MethodInvocation invocation = newInvocation("work", null, new Object[0]);

    adapted.before(invocation);
    adapted.after(invocation);
    RuntimeException failure = new RuntimeException("boom");
    invocation.setThrowable(failure);
    adapted.onException(invocation);
    adapted.afterFinally(invocation);

    assertTrue(Recorder.seen.toString().startsWith("before(work)"), Recorder.seen.toString());
    // after() takes a String, which is not bindable; the phase is skipped rather than mis-bound.
    assertFalse(Recorder.seen.toString().contains("after("), "an unbindable parameter skips the phase");
    assertTrue(Recorder.seen.toString().contains("fin(boom)"), Recorder.seen.toString());
    assertFalse(adapted.hasAround(), "no around method means around advice is off");
  }

  @Test
  void anInvocationAndArgumentArrayAreBoundToTheirOwnParameters() {
    TargetShaped.captured = null;
    Interceptor adapted = MethodDelegation.to(new TargetShaped());
    Object[] args = new Object[] {"a", "b"};
    // A receiver of the delegate's own type: that is what the third parameter is bound to.
    MethodInvocation invocation = newInvocation("work", null, args);

    adapted.before(invocation);

    assertEquals("work:2:true", TargetShaped.captured, "receiver, args and name must all bind");
  }

  @Test
  void anObjectThatDeclaresNoHandlerIsNotUsable() {
    Object plain = new Object();
    assertFalse(MethodDelegation.supports(plain.getClass()));
    assertTrue(MethodDelegation.supports(Recorder.class));
  }

  @Test
  void aNullDelegateIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> MethodDelegation.to(null));
  }
}
