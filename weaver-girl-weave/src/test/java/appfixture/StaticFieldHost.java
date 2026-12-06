package appfixture;

/** Touches a static field directly inside method bodies, so both static forms are observable. */
public class StaticFieldHost {
  public static int counter;

  public int readStatic() {
    return counter;
  }

  public void writeStatic(int next) {
    counter = next;
  }

  public int bumpStatic() {
    return counter + 1;
  }
}
