package appfixture;

/** Declares a native method and an ordinary one, so the rewrite's selectivity is observable. */
public class NativeHost {
  public native long nativeAdd(long a, long b);

  public int ordinary(int v) {
    return v + 1;
  }
}
