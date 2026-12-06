package appfixture;

/** A target with a dense switch (tableswitch) and a sparse one (lookupswitch). */
public class SwitchHost {
  public int table(int value) {
    switch (value) {
      case 1:
        return 10;
      case 2:
        return 20;
      default:
        return 0;
    }
  }

  public int lookup(int value) {
    switch (value) {
      case 100:
        return 1;
      case 200:
        return 2;
      default:
        return -1;
    }
  }

  public int noSwitch(int value) {
    return value + 1;
  }
}
