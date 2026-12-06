package appfixture;

import java.util.ArrayList;
import java.util.List;

/** Records allocation events. */
public final class AllocationHooks {
  public static final StringBuilder events = new StringBuilder();
  public static final List<Object> created = new ArrayList<>();

  public static void allocated(Object object, String type, int length) {
    events.append(type.replace('/', '.')).append(':').append(length).append(',');
  }

  public static void constructed(String method, String type, Object instance) {
    created.add(instance);
    events.append("constructed:").append(type.replace('/', '.')).append(',');
  }

  private AllocationHooks() {}
}
