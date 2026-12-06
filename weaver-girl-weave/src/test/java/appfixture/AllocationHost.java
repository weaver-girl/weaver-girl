package appfixture;

/** A target that allocates an instance and an array, so allocation events are observable. */
public class AllocationHost {
  public Object newInstance() {
    return new StringBuilder("x");
  }

  /** Two nested allocations: the inner String is constructed before the outer builder. */
  public Object nestedInstance() {
    return new StringBuilder(new String("x"));
  }

  public int[] newArray(int n) {
    return new int[n];
  }

  /** A live local at the first slot past the parameters, then an array allocation. */
  public int[] markerSurvivesAllocation(int n) {
    int marker = 7;
    int[] array = new int[n];
    return new int[] {marker, array.length};
  }
}
