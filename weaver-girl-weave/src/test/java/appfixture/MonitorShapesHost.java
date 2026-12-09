package appfixture;

/** Every return shape a synchronized method can have, so the unwrap keeps each result intact. */
public class MonitorShapesHost {
  public synchronized long longValue(long v) {
    return v + 1;
  }

  public synchronized float floatValue(float v) {
    return v + 1.0f;
  }

  public synchronized double doubleValue(double v) {
    return v + 1.0;
  }

  public synchronized void voidValue() {
  }

  public synchronized Object objectValue(Object v) {
    return v;
  }

  public static synchronized long staticLong(long v) {
    return v * 2;
  }
}
