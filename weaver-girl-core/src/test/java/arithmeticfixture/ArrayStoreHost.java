package arithmeticfixture;

/** A host that writes primitive array elements, which the array-store transformer rewrites. */
public class ArrayStoreHost {

  public char[] copyFirst(char[] source) {
    char[] out = new char[source.length];
    out[0] = source[0];
    return out;
  }

  public byte[] bytes(byte b) {
    byte[] out = new byte[2];
    out[0] = b;
    return out;
  }

  public Object[] objects(Object value) {
    Object[] out = new Object[1];
    out[0] = value;
    return out;
  }

  public int[] plain(int v) {
    int[] out = new int[1];
    out[0] = v;
    return out;
  }
}
