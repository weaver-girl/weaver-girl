package com.github.cc11001100.weavergirl.plugins.kotlin;

import com.github.cc11001100.weavergirl.api.context.ContextPropagators;
import com.github.cc11001100.weavergirl.api.context.ContextRunnable;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;

/**
 * {@link Interceptor} that replaces the {@code Runnable} of {@code
 * CoroutineDispatcher.dispatch(CoroutineContext, Runnable)} with a context-carrying wrapper.
 *
 * <p>This method is where a coroutine hands control to a thread: a {@code launch}/{@code async}
 * body starting, a {@code flow.collect} running on a worker, a suspension resuming. The capture
 * happens here, on the thread that dispatches the continuation — inside a coroutine that is still
 * on it, with the caller's {@code ThreadContext} installed — and the wrapper restores that snapshot
 * in the runner thread before the continuation executes.
 *
 * <p>Two dispatchers must not be wrapped, because their {@code dispatch} throws for a runnable it
 * did not produce itself:
 *
 * <ul>
 *   <li>{@code kotlinx.coroutines.Unconfined} — {@code dispatch} only accepts the runnable {@code
 *       yield} produced and throws {@code UnsupportedOperationException} otherwise.
 *   <li>{@code kotlinx.coroutines.internal.MissingMainCoroutineDispatcher} — throws {@code
 *       IllegalStateException} instead of dispatching anything.
 * </ul>
 *
 * <p>Exclusion walks the superclass chain and compares names, so a subclass of an excluded
 * dispatcher is excluded as well, the walk stops at {@code CoroutineDispatcher} (an unrelated class
 * that merely shares a name cannot trigger it), and the plugin keeps no compile dependency on
 * kotlinx-coroutines.
 *
 * <p>Idempotency: a {@link ContextRunnable} is already wrapped, so a task passing through more than
 * one dispatcher keeps a single snapshot.
 */
final class CoroutineContextPropagationInterceptor implements Interceptor {

  static final String DISPATCHER = "kotlinx.coroutines.CoroutineDispatcher";
  static final String UNCONFINED = "kotlinx.coroutines.Unconfined";
  static final String MISSING_MAIN =
      "kotlinx.coroutines.internal.MissingMainCoroutineDispatcher";

  private final boolean enabled;

  CoroutineContextPropagationInterceptor(boolean enabled) {
    this.enabled = enabled;
  }

  @Override
  public void before(MethodInvocation invocation) {
    if (!enabled || invocation == null || invocation.getArgumentCount() < 2) {
      return;
    }
    Object runnable = invocation.getArgument(1);
    if (!(runnable instanceof Runnable) || runnable instanceof ContextRunnable) {
      return;
    }
    if (isExcludedTarget(invocation.getTargetClass())) {
      return;
    }
    invocation.setArgument(1, ContextPropagators.wrap((Runnable) runnable));
  }

  /** Whether {@code target} is, or extends, a dispatcher whose {@code dispatch} rejects a wrap. */
  static boolean isExcludedTarget(Class<?> target) {
    for (Class<?> c = target; c != null; c = c.getSuperclass()) {
      String name = c.getName();
      if (UNCONFINED.equals(name) || MISSING_MAIN.equals(name)) {
        return true;
      }
      if (DISPATCHER.equals(name)) {
        return false;
      }
    }
    return false;
  }

  /** Whether a single class name is one of the excluded dispatchers. */
  static boolean isExcludedName(String className) {
    return UNCONFINED.equals(className) || MISSING_MAIN.equals(className);
  }
}
