package appfixture;

/** Records the outcome of each conditional branch. */
public final class BranchHooks {
  public static final StringBuilder events = new StringBuilder();

  public static void branch(String method, int site, int opcode, int taken) {
    events
        .append(method)
        .append('#')
        .append(site)
        .append(':')
        .append(opcode)
        .append('=')
        .append(taken)
        .append(',');
  }

  private BranchHooks() {}
}
