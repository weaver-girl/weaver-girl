package com.example.weavergirl.zerohit;

/**
 * The class the zero-hit probe really weaves.
 *
 * <p>It lives outside the agent's own packages on purpose: {@code TransformIgnorePolicy} and
 * {@code PROTECTED_AGENT_PACKAGES} exclude every {@code com.github.cc11001100.weavergirl.core.*}
 * class from weaving, so a fixture under the test tree would never be transformed and the probe
 * would be asserting against a hook that could not have fired. It is loaded for the first time
 * after the probe installs the transformer, so the woven bytecode — not an install-time
 * re-visit — is what runs.
 *
 * <p>{@code business()} is deliberately not {@code final} and is called through reflection, which
 * is the ordinary shape of a woven library method.
 */
public class ZeroHitProbeTarget {

  /** The only method the probe's definition selects. */
  public void business() {
    // nothing to do: the probe asserts that a hook ran, not what the body did.
  }
}
