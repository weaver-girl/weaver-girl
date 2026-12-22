package argsfixture;

/** A class the runtime-only pointcut test defines by a fresh loader after install. */
public class RuntimeOnlyTarget {

  /** Takes a string: an {@code args(java.lang.String)} watch matches this call. */
  public String echo(String value) {
    return "echo:" + value;
  }

  /** Takes an int: an {@code args(int)} watch matches this call, a String one does not. */
  public int add(int value) {
    return value + 1;
  }
}
