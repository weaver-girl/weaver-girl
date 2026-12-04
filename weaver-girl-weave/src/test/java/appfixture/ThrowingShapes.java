package appfixture;

/** Methods with different return shapes that throw, for the catch protocol's default values. */
public class ThrowingShapes {
  public String boomString() {
    throw new IllegalStateException("boom");
  }

  public long boomLong() {
    throw new IllegalStateException("boom");
  }

  public void boomVoid() {
    throw new IllegalStateException("boom");
  }
}
