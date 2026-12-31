package appfixture;

/** A small hierarchy so the class-file reader can be asked about fields and supertypes. */
public class HierarchyHost extends java.util.ArrayList<String> implements Runnable {

  @FieldMarker
  public String annotated;

  public int plain;

  @Override
  public void run() {
    // A runnable host: the reader only inspects the header, never defines the class.
  }
}
