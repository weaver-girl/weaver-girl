package appfixture;

/** The hook that rewrites string constants; masks anything after "=". */
public final class ConstantHooks {
  public static String rewrite(String owner, String method, String descriptor, String literal) {
    int eq = literal.indexOf('=');
    return eq < 0 ? literal : literal.substring(0, eq) + "=***";
  }

  private ConstantHooks() {}
}
