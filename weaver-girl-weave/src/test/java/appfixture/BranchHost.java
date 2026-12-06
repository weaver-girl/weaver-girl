package appfixture;

/** Branches to observe: two sequential ifs, a loop, a null check, and a straight line. */
public class BranchHost {
  public int sign(int value) {
    if (value > 0) {
      return 1;
    }
    if (value < 0) {
      return -1;
    }
    return 0;
  }

  public int sum(int n) {
    int total = 0;
    for (int i = 0; i < n; i++) {
      total += i;
    }
    return total;
  }

  public boolean isNull(Object value) {
    return value == null;
  }

  public int noBranch(int a, int b) {
    return a + b;
  }
}
