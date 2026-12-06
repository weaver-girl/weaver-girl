package appfixture;

/** Allocates an object in a method that also sizes an array, so a slot is reused as int and ref. */
public class AllocationSlotHost {
  public Object build(int n) {
    Object created = new StringBuilder();
    int[] array = new int[n];
    return array.length == n ? created : null;
  }
}
