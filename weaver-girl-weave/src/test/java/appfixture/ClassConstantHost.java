package appfixture;

/** Class-literal shapes: an object class, an array class, and a plain string. */
public class ClassConstantHost {
  public Class<?> stringClass() {
    return String.class;
  }

  public Class<?> intArrayClass() {
    return int[].class;
  }

  public String text() {
    return "hello";
  }

  public int noConstant(int value) {
    return value + 1;
  }
}
