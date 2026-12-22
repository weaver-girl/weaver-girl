package probefixture.bulk;

/** One of 20 same-shaped hot classes, used to measure a bulk pointcut attach. */
public final class Bulk16 {
  public static volatile long sink;
  private static final String[] S = {"abcdefghijklmnopqrstuvwxyz"};

  public static long work(int n) {
    String v = S[0];
    long sum = 0;
    for (int k = 0; k < 10; k++) sum += v.substring(2, 10).length();
    return sum;
  }
}
