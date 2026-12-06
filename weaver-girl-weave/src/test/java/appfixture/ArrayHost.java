package appfixture;

/** A target whose methods read, write, and measure arrays. */
public class ArrayHost {
  public int read(int[] values, int index) {
    return values[index];
  }

  public void write(int[] values, int index, int value) {
    values[index] = value;
  }

  public int length(Object[] values) {
    return values.length;
  }

  public long readLong(long[] values, int index) {
    return values[index];
  }

  public String readObject(String[] values, int index) {
    return values[index];
  }

  /** A live local at the first slot past the parameters, read after an array access. */
  public int markerSurvivesRead(int[] values) {
    int marker = 7;
    int element = values[0];
    return marker + element;
  }
}
