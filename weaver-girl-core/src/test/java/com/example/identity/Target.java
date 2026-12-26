package com.example.identity;

/**
 * A class outside the agent's own packages, so the transformer's ignore rules let it be woven.
 *
 * <p>Deliberately not under {@code com.github.cc11001100.weavergirl.*}: the engine never rewrites
 * its own packages, so a weaving test needs a class that looks like an application class.
 */
public class Target {
  public long work(long seed) {
    return seed * 31 + 7;
  }

  public void other() {}
}
