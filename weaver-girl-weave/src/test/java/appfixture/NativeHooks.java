package appfixture;

/** The hook methods a native-method rewrite emits. */
public final class NativeHooks {
  public static Object enter(
      String owner, String name, String descriptor, Object target, Object[] args) {
    return null;
  }

  public static void exit() {}

  private NativeHooks() {}
}
