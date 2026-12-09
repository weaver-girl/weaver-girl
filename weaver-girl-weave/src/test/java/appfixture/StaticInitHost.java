package appfixture;

/**
 * A class whose static initializer contains a call whose argument is a primitive and whose caller
 * frame the verifier cares about: the shape that broke when a call-site check parked arguments with
 * the wrong load opcode, or rebuilt a frame from a type the verifier could not see.
 */
public class StaticInitHost {
  public static final String INITIALISED;

  static {
    // Three invokestatic sites. Each leaves a value whose verifier-visible type is a definite
    // supertype but whose declared type is the argument the callee expects: String.valueOf(Object)
    // yields a String, checkcast confirms it, and String.format(String, Object[]) is the same shape
    // that broke DbException.<clinit> (an argument whose type the frame did not narrow enough).
    String a = String.valueOf(41L + 1L);
    String b = ((String) String.valueOf((Object) 196883));
    INITIALISED = a + (b == null ? "" : "") + String.format("%s", (Object) "x");
  }

  public static String initialised() {
    return INITIALISED;
  }

  /** Calls a JDK method in an expression that sits inside a branch, so the frame is not trivial. */
  public int callInBranch(String value) {
    int length;
    if (value != null) {
      length = String.valueOf(value).length();
    } else {
      length = String.valueOf(value).length();
    }
    return length;
  }

  /** A call site inside a catch handler, where the local types come from the handler frame. */
  public String callInCatch(String value) {
    try {
      return String.valueOf(value);
    } catch (RuntimeException failed) {
      return String.valueOf(failed.getMessage());
    }
  }
}
