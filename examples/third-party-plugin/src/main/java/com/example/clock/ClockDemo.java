package com.example.clock;

/**
 * The demo the agent runs: calls {@link Clock#now()} three times.
 *
 * <p>Every call prints one line per tick the plugin recorded, so the output alone proves the hook
 * fired — no need to read the agent's log to believe it.
 */
public final class ClockDemo {

  private ClockDemo() {}

  public static void main(String[] args) {
    Clock clock = new Clock();
    for (int i = 0; i < 3; i++) {
      System.out.println("ClockDemo: now() = " + clock.now());
    }
    System.out.println("ClockDemo: done");
  }
}
