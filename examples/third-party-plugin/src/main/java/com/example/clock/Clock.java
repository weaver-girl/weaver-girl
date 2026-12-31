package com.example.clock;

/**
 * The application class a third-party plugin instrumented.
 *
 * <p>It has no idea the plugin exists: no annotation, no interface, no import. That is the point of
 * this example — one jar's matcher names this class, and the hook fires anyway.
 */
public class Clock {

  /** Ticks the clock. The plugin's {@code after} callback runs on this method's exit path. */
  public long now() {
    return System.currentTimeMillis();
  }
}
