package probefixture;

/** A target a probe declines; separate from {@link ProbeTarget} so weaving one cannot affect it. */
public class DeclinedTarget {
  public int add(int a, int b) {
    return a + b;
  }
}
