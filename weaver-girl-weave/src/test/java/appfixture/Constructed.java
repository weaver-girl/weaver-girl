package appfixture;

/** A class whose constructor is woven, to prove the constructor body still runs. */
public class Constructed {
  public int value;

  public Constructed(int initialized) {
    this.value = initialized;
  }
}
