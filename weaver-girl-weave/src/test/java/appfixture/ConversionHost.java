package appfixture;

/** Numeric conversions, including two that lose information. */
public class ConversionHost {
  public long widen(int value) {
    return value;
  }

  public int narrow(long value) {
    return (int) value;
  }

  public int truncate(double value) {
    return (int) value;
  }

  public byte toByte(int value) {
    return (byte) value;
  }

  public int noConversion(int value) {
    return value;
  }
}
