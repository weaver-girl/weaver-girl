package appfixture;

import java.util.concurrent.atomic.AtomicInteger;

/** The delegate a {@link Greeter} introduction forwards to, counting its calls. */
public class GreeterDelegate implements Greeter {
  public static final AtomicInteger calls = new AtomicInteger();

  @Override
  public String greet(String name) {
    calls.incrementAndGet();
    return "hello " + name;
  }

  @Override
  public int count() {
    return calls.get();
  }
}
