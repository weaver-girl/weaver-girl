package appfixture;

import java.util.function.Supplier;

/** A target with a lambda and a concatenation, both compiled to invokedynamic. */
public class IndyHost {
  public String concat(String name) {
    return "hello " + name;
  }

  public Supplier<String> lambda(String value) {
    // A capturing lambda compiles to invokedynamic over LambdaMetafactory.
    return () -> "lambda:" + value;
  }
}
