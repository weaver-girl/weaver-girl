package com.example.vthread;

/**
 * The class the virtual-thread probe really weaves.
 *
 * <p>It lives outside the agent's own packages on purpose: the engine never rewrites a class under
 * {@code com.github.cc11001100.weavergirl.core.*}, so a fixture there would prove the hook could not
 * fire rather than that it did. The probe loads it for the first time after the transformer is
 * installed, so the woven bytecode is what a virtual thread runs.
 *
 * <p>{@code work()} is deliberately not {@code final}: a hook on a non-final public method is the
 * ordinary shape a product weaves.
 */
public class VtTarget {

  /** The method the probe's definition selects; one call per virtual thread. */
  public String work(String input) {
    return "worked:" + input;
  }
}
