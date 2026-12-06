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

  /** A live local at the first slot past the parameters, read after the switch. */
  public int markerSurvivesSwitch(int key) {
    int marker = 7;
    int chosen;
    switch (key) {
      case 1:
        chosen = 1;
        break;
      default:
        chosen = 0;
    }
    return marker + chosen;
  }
}
