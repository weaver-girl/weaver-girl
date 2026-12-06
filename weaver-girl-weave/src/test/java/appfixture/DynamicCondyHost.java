package appfixture;

import java.lang.invoke.MethodHandles;

/** The bootstrap method of the generated {@code ConstantDynamic} fixture. */
public final class DynamicCondyHost {
  public static Object bootstrap(MethodHandles.Lookup lookup, String name, Class<?> type) {
    return "condy-value";
  }

  private DynamicCondyHost() {}
}
