package probefixture.shapes;

import java.util.function.Function;

/**
 * The language shapes a real framework hands an agent, none of which existing fixtures covered:
 * bridge methods, interface defaults, enums, records, lambda bodies, synchronized methods, inner
 * classes and constructor chains.
 */
public final class Shapes {
  public static volatile long sink;

  private Shapes() {}

  /** A generic base whose concrete subclass gets a compiler-generated bridge method. */
  public abstract static class Base<T> {
    public abstract T convert(T in);
  }

  public static final class StringBase extends Base<String> {
    @Override
    public String convert(String in) {
      return in + "!";
    }
  }

  /** A generic method: calling it with Object from a raw context goes through the bridge. */
  public static <T> T echo(T value) {
    return value;
  }

  /** An interface with a default method (Java 8+), called through the interface. */
  public interface Greeter {
    default String greet(String who) {
      return "hi " + who;
    }
  }

  public static final class DefaultImpl implements Greeter {
    @Override
    public String greet(String who) {
      return Greeter.super.greet(who);
    }
  }

  /** An enum: values(), valueOf(), and the synthesized <clinit> all run early. */
  public enum Colour {
    RED, GREEN, BLUE;

    public String lower() {
      return name().toLowerCase();
    }
  }

  /**
   * A record-shaped class: written as an ordinary class because this module's tests compile at
   * Java 8 source level. The shape the engine cares about (a generated accessor plus a generated
   * toString reaching a real method) is the same; the fixture name says "record-like" so nobody
   * reads it as a JDK 16 record.
   */
  public static final class Point {
    private final int x;
    private final int y;

    public Point(int x, int y) {
      this.x = x;
      this.y = y;
    }

    public int x() {
      return x;
    }

    public int y() {
      return y;
    }

    @Override
    public String toString() {
      return "Point[x=" + x + ", y=" + y + "]";
    }
  }

  /** A synchronized instance method and a synchronized static method. */
  public static final class Locked {
    public synchronized long inst(int n) {
      return n + 1L;
    }

    public static synchronized long stat(int n) {
      return n + 2L;
    }
  }

  /** An inner (non-static) class: its constructor takes the outer instance implicitly. */
  public static final class Outer {
    public final class Inner {
      public long value() {
        return 7L;
      }
    }

    public Inner makeInner() {
      return new Inner();
    }
  }

  /** A constructor chain: the delegating this(...) constructor and the main one. */
  public static final class Chain {
    public final long v;

    public Chain() {
      this(41L);
    }

    public Chain(long v) {
      this.v = v + 1L;
    }
  }

  /** A lambda body: the synthesized method, reached through the SAM's interface call. */
  public static Function<String, String> lambda() {
    return s -> s + "?";
  }

  /** An interface with a static method (Java 8+): called as Greeter2.help(), not via an instance. */
  public interface Helper {
    static String help(String who) {
      return "help " + who;
    }
  }

  /** What a JDK dynamic proxy wraps: the interface method a framework proxy forwards to. */
  public interface Service {
    String call(String in);
  }

  public static final class ServiceImpl implements Service {
    @Override
    public String call(String in) {
      return in + "!";
    }
  }
}
