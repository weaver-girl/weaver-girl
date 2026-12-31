package com.example.clock;

import com.github.cc11001100.weavergirl.api.plugin.AbstractPlugin;
import com.github.cc11001100.weavergirl.api.plugin.PluginContext;
import com.github.cc11001100.weavergirl.api.plugin.PluginLogger;
import com.github.cc11001100.weavergirl.api.registry.InterceptorRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A third-party plugin: it watches {@link Clock#now()} and writes one line per call.
 *
 * <p>Everything a plugin needs is here — a {@link #name()}, an {@code init} that keeps the logger,
 * and a {@code registerInterceptors} method that names the class it cares about. The class it
 * watches is an application class, not a library, so {@link #instrumentedLibrary()} is left unset:
 * the loader has nothing to check and always activates this plugin.
 *
 * <p>The callback both logs through the agent's logger and records the value it saw. The log line is
 * what a deployment proves the hook fired with; the recording is what the in-process test asserts on
 * without having to parse log output.
 */
public class ClockPlugin extends AbstractPlugin {

  /** The label every line carries. A log reader can grep for it. */
  public static final String LABEL = "[clock-plugin]";

  /** The values the hook has seen, oldest first. Read by the test; a deployment ignores it. */
  private static final List<Long> TICKS = Collections.synchronizedList(new ArrayList<Long>());

  private PluginLogger log;

  /** The values observed so far, as a snapshot. */
  public static List<Long> ticks() {
    synchronized (TICKS) {
      return new ArrayList<Long>(TICKS);
    }
  }

  /** Forgets the values observed so far. Called by the test before it instantiates the plugin. */
  public static void reset() {
    TICKS.clear();
  }

  @Override
  public String name() {
    return "clock-plugin";
  }

  @Override
  public void init(PluginContext context) {
    this.log = context.getLogger();
  }

  @Override
  public void registerInterceptors(InterceptorRegistry registry) {
    registry.register(
        intercept(Clock.class.getName())
            .method("now")
            .name("clock-plugin.now")
            .after(
                invocation -> {
                  Object value = invocation.getReturnValue();
                  TICKS.add(value instanceof Long ? (Long) value : -1L);
                  // The line goes through the agent's logger, which is what a plugin loaded in its
                  // own class loader needs: a logger built here would bind to the application's
                  // logging, and can end up silent.
                  log.info(LABEL + " now() returned " + value);
                })
            .build());
  }
}
