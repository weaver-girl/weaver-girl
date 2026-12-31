package com.github.cc11001100.weavergirl.core.ai;

/**
 * The slot an optional governance plugin fills to review a model-proposed hook before it is
 * registered.
 *
 * <p>The runtime-ai plugin is the only place a natural-language instruction becomes a registry
 * entry. An agent deployed with {@code aiEnabled} must not register a hook that would weave the
 * agent into its own advice or blanket the whole JDK, so the applier asks this slot — if a plugin
 * installed one — and refuses a proposal the reviewer declined. When no reviewer is installed the
 * slot answers null and the applier keeps the base's own validation (the pointcut parser and the
 * matchers), which is what it did before the reviewer existed.
 *
 * <p>The slot lives in {@code core} because both ends are parent-first: the runtime-ai plugin
 * writes through the isolated loader's copy of the applier, while a governance plugin's reviewer
 * must be the <em>same</em> interface instance the applier checks. Keeping it in core, on the
 * parent-first list, makes that one instance.
 *
 * <p>Not part of the public plugin contract: a plugin installs a reviewer through this class only
 * when it ships inside the agent (the runtime-ai applier is the only caller).
 *
 * @since 1.2.0
 */
public final class AiHookReviewerHolder {

  /** Reviews a proposed interceptor before the AI layer registers it. */
  public interface AiHookReviewer {

    /**
     * Decides about a proposal.
     *
     * @param hookName the name the proposal would register under
     * @param pointcut the pointcut text, or null when the proposal selects a field
     * @param className the class selector for a field proposal, or null
     * @param fieldName the field selector for a field proposal, or null
     * @param adviceMode the advice mode name ({@code STANDARD}, {@code FIELD}, {@code CATCH}, ...)
     * @return a refusal reason, or null when the proposal may be registered
     */
    String review(
        String hookName, String pointcut, String className, String fieldName, String adviceMode);
  }

  private static volatile AiHookReviewer reviewer;

  private AiHookReviewerHolder() {}

  /**
   * Installs a reviewer, replacing none of another plugin's reviewer only when the slot is empty.
   *
   * <p>First installer wins: a second governance plugin does not silently take over the policy of
   * the first. Uninstalling the current reviewer leaves the slot empty.
   *
   * @param candidate the reviewer to install
   * @return true when this reviewer is now the active one
   */
  public static boolean install(AiHookReviewer candidate) {
    if (candidate == null) {
      return false;
    }
    synchronized (AiHookReviewerHolder.class) {
      if (reviewer != null && reviewer != candidate) {
        return false;
      }
      reviewer = candidate;
      return true;
    }
  }

  /**
   * Withdraws a reviewer, but only when it is still the installed one, so an unload of the old
   * plugin does not remove a replacement.
   *
   * @param candidate the reviewer to withdraw
   * @return true when this reviewer was the installed one
   */
  public static boolean uninstall(AiHookReviewer candidate) {
    if (candidate == null) {
      return false;
    }
    synchronized (AiHookReviewerHolder.class) {
      if (reviewer != candidate) {
        return false;
      }
      reviewer = null;
      return true;
    }
  }

  /**
   * The installed reviewer, or null when no governance plugin is on.
   *
   * @return the reviewer, or null
   */
  public static AiHookReviewer get() {
    return reviewer;
  }

  /** Drops the installed reviewer. For tests and for a full detach. */
  public static void clear() {
    synchronized (AiHookReviewerHolder.class) {
      reviewer = null;
    }
  }
}
