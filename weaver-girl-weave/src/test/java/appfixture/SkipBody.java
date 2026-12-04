package appfixture;

/** A target with an observable body, so a skip is distinguishable from running it. */
public class SkipBody {
  public static java.util.concurrent.atomic.AtomicInteger runs =
      new java.util.concurrent.atomic.AtomicInteger();

  public String work(String input) {
    runs.incrementAndGet();
    return "real:" + input;
  }
}
