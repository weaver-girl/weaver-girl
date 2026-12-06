package appfixture;

import java.util.ArrayList;
import java.util.List;

/** A class that reaches several JDK types through every reference form. */
public class DependencyHost extends RuntimeException {
  private List<String> names = new ArrayList<>();

  public int size() {
    return names.size();
  }

  public String join(String a, String b) {
    return a + b;
  }

  public Object create() throws java.io.IOException {
    return new StringBuffer(a()).append(b());
  }

  public String a() throws java.io.IOException {
    throw new java.io.IOException("a");
  }

  public String b() {
    return "b";
  }

  public boolean isList(Object value) {
    return value instanceof List;
  }
}
