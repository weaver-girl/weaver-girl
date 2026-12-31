package com.example.identity;

import java.lang.reflect.InvocationTargetException;

/**
 * The two isolated loaders' class file for the end-to-end probe: same name, two loaders, and
 * whichever one the probe calls must dispatch with its own {@code Class}.
 *
 * <p>Deliberately outside the agent's own packages (see {@link Target}). It reads the
 * <em>delegating</em> class loader's copy of {@link Target} only through names, so the probe can
 * verify the woven call hands the hook the class of the loader that is actually running.
 */
public final class ThrowingTarget {

  /** Throws, so the catch hook runs on the exceptional exit. */
  public void boom() {
    throw new IllegalStateException("boom");
  }

  /** Declares the class it was invoked on, through the woven call's own class. */
  public ClassLoader loaderOfThisClass() {
    return getClass().getClassLoader();
  }

  /** Calls a woven method the way an application would, so any thrown error is visible. */
  public static Throwable callBoom(Object instance) {
    try {
      instance.getClass().getMethod("boom").invoke(instance);
      return null;
    } catch (InvocationTargetException wrapped) {
      return wrapped.getCause();
    } catch (ReflectiveOperationException failed) {
      return failed;
    }
  }
}
