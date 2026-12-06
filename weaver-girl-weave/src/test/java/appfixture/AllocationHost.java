package appfixture;

/** A target that allocates an instance and an array, so allocation events are observable. */
public class AllocationHost {
  public Object newInstance() {
    return new StringBuilder("x");
  }

  public int[] newArray(int n) {
    return new int[n];
  }
}
