package com.github.cc11001100.weavergirl.core.transformer;

import java.util.List;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Which classes the transformer never rewrites, and the Byte Buddy matcher that applies it.
 *
 * <p>Split out of {@code WeaverTransformer} so the screening policy lives in one place, used by both
 * the installed matcher and the retransform path. The methods are package-private static and
 * {@link WeaverTransformer} keeps same-name delegates, so nothing that referenced them changes.
 *
 * @since 1.0.0
 */
final class TransformIgnorePolicy {

  /** The framework's own namespace. Application classes may share it; see {@link #isNeverRewritten}. */
  static final String AGENT_PACKAGE_PREFIX = "com.github.cc11001100.weavergirl.";

  private TransformIgnorePolicy() {}

  /**
   * Prefixes are concatenated so the shade relocation of {@code net.bytebuddy} cannot rewrite the
   * host-class check into the agent's shaded package.
   */
  static String byteBuddyPrefix() {
    // Not a compile-time constant, so shade cannot rewrite the host package name.
    return new StringBuilder("net.").append("bytebuddy.").toString();
  }

  static String shadedByteBuddyPrefix() {
    return new StringBuilder("shaded.").append(byteBuddyPrefix()).toString();
  }

  static String asmPrefix() {
    return new StringBuilder("org.").append("objectweb.").append("asm.").toString();
  }

  /**
   * Byte Buddy, ASM, the agent entry, and the shade prefix are never rewritten. Classes under
   * {@code weavergirl.core} stay eligible when {@code ignoreAgentClasses} is false, because tests
   * and application types live in that tree.
   *
   * <p>This is the unconditional part of the exclusion. The package-by-package framework list lives
   * in {@link #ignoredTypes}, so the two paths that screen classes — the installed matcher and
   * the transform path — cannot drift apart.
   */
  static boolean isNeverRewritten(String className) {
    if (className == null) {
      return false;
    }
    return className.startsWith(byteBuddyPrefix())
        || className.startsWith(shadedByteBuddyPrefix())
        || className.startsWith(asmPrefix())
        || className.startsWith("com.github.cc11001100.weavergirl.shade.")
        || className.startsWith("com.github.cc11001100.weavergirl.agent.")
        // JDK core packages: no plugin targets a class here, and weaving a JDK core class (e.g.
        // a Throwable or regex internal reached by an interface matcher's reflection fallback) can
        // trigger a ClassCircularityError while java.lang.invoke is still initialising. Skipped
        // unconditionally, on both the install matcher and the retransform path.
        || className.startsWith("java.lang.")
        || className.startsWith("java.util.regex.")
        // Test/build infrastructure that instruments itself (Mockito's inline advice, the jacoco
        // runtime). A wildcard pointcut running a full retransform would weave one of them, and
        // the instrumented class then recurses through the other's probe callback (Mockito's
        // isMock -> Object.equals -> jacoco $jacocoInit -> Mockito again) until the stack dies.
        // A released agent never sees these on an application JVM; only a build/test harness does.
        || className.startsWith("org.mockito.")
        || className.startsWith("org.jacoco.");
  }

  /** Matcher installed by {@link WeaverTransformer#install}. */
  static ElementMatcher.Junction<TypeDescription> ignoredTypes(
      boolean ignoreAgentClasses, List<String> excludedClassPatterns) {
    ElementMatcher.Junction<TypeDescription> excludeMatcher =
        net.bytebuddy.matcher.ElementMatchers.nameStartsWith("sun.")
            .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith("jdk.internal."))
            .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith("com.sun."))
            .or(
                new ElementMatcher.Junction.AbstractBase<TypeDescription>() {
                  @Override
                  public boolean matches(TypeDescription target) {
                    return isNeverRewritten(target == null ? null : target.getName());
                  }
                });
    if (ignoreAgentClasses) {
      excludeMatcher =
          excludeMatcher
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "core."))
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "agent."))
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "plugins."))
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "runtime."))
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "api."))
              .or(net.bytebuddy.matcher.ElementMatchers.nameStartsWith(AGENT_PACKAGE_PREFIX + "annotation."));
    }
    if (excludedClassPatterns != null) {
      for (String pattern : excludedClassPatterns) {
        excludeMatcher = excludeMatcher.or(net.bytebuddy.matcher.ElementMatchers.nameMatches(pattern));
      }
    }
    return excludeMatcher;
  }
}
