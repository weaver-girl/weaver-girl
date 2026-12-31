package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Two isolated loaders may each define a class with the same name — the child-first plugin
 * loader exists precisely so they can. The engine's records must then answer for the loader that
 * asked.
 *
 * <p>Before this was keyed by (loader, name), {@code WOVEN_CLASSES} held one entry per name: the
 * second weave replaced the first, and a name-form hook (a constructor, a class initializer, a
 * field accessor) resolving its class from the name got the other loader's class — a matcher
 * decided against the wrong type, or a {@code ClassCastException} if the code cast it.
 */
class SelfTransformerClassIdentityTest {

  private static final String NAME = "appfixture/WovenTarget";

  private static Instrumentation attach() {
    try {
      return ByteBuddyAgent.install();
    } catch (Throwable noAttach) {
      Assumptions.assumeTrue(false, "self-attach unavailable: " + noAttach);
      return null;
    }
  }

  /** Defines the fixture's bytes under {@code NAME} in a loader of its own, parent = bootstrap. */
  private static Class<?> defineInFreshLoader(byte[] bytes) throws Exception {
    return new DefiningLoader().defineFixture(bytes);
  }

  /**
   * A URLClassLoader subclass may call the protected {@code defineClass} — invoking it
   * reflectively on a JDK 17 host is blocked by the module system.
   */
  private static final class DefiningLoader extends URLClassLoader {
    DefiningLoader() {
      super(new URL[0], null);
    }

    Class<?> defineFixture(byte[] bytes) {
      return defineClass(NAME.replace('/', '.'), bytes, 0, bytes.length);
    }
  }

  private static byte[] fixtureBytes() throws Exception {
    String resource = "appfixture/WovenTarget.class";
    try (InputStream in = appfixture.WovenTarget.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "fixture class file must be on the test class path");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static SelfTransformer weavingTransformer(Instrumentation instrumentation) {
    return new SelfTransformer(
        (name, loader) ->
            NAME.equals(name)
                ? Collections.singletonList(
                    MethodWeaver.Plan.forCarry(
                        "work", SelfTransformerTest.Hooks.class.getName().replace('.', '/')))
                : null,
        instrumentation);
  }

  @Test
  void twoLoadersDefiningOneNameEachGetTheirOwnClass() throws Exception {
    Instrumentation instrumentation = attach();
    byte[] bytes = fixtureBytes();
    Class<?> first = defineInFreshLoader(bytes);
    Class<?> second = defineInFreshLoader(bytes);
    assertNotSame(
        first, second, "the fixture must be two distinct classes for this test to mean anything");

    SelfTransformer transformer = weavingTransformer(instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {first});
      transformer.retransform(new Class<?>[] {second});

      assertSame(
          first,
          SelfTransformer.wovenClass(first.getClassLoader(), NAME),
          "the loader-aware lookup must answer the class this loader defined");
      assertSame(
          second,
          SelfTransformer.wovenClass(second.getClassLoader(), NAME),
          "the loader-aware lookup must answer the class this loader defined");
      assertTrue(SelfTransformer.isWoven(first));
      assertTrue(SelfTransformer.isWoven(second));
      assertTrue(
          transformer.wovenClasses().contains(NAME),
          "the name set is a names-only view; the class exists under two loaders");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aLoaderAwareLookupNeverCrossesLoaders() throws Exception {
    Instrumentation instrumentation = attach();
    byte[] bytes = fixtureBytes();
    Class<?> first = defineInFreshLoader(bytes);
    Class<?> second = defineInFreshLoader(bytes);

    SelfTransformer transformer = weavingTransformer(instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {first});
      // Only the first loader has been woven: the second must not borrow its answer. Both
      // classes exist from the start (the loader defined them), so the record cannot go stale
      // through garbage collection here.
      assertNull(
          SelfTransformer.wovenClass(second.getClassLoader(), NAME),
          "a loader that defined the class but was never woven must not see another loader's record");
      assertFalse(SelfTransformer.isWoven(second));

      transformer.retransform(new Class<?>[] {second});
      assertSame(second, SelfTransformer.wovenClass(second.getClassLoader(), NAME));
      assertSame(
          first,
          SelfTransformer.wovenClass(first.getClassLoader(), NAME),
          "weaving the second loader must not overwrite the first loader's record");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void theNameOnlyLookupStillAnswersForAContractThatOnlyHasTheName() throws Exception {
    Instrumentation instrumentation = attach();
    Class<?> only = defineInFreshLoader(fixtureBytes());

    SelfTransformer transformer = weavingTransformer(instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {only});
      assertSame(
          only,
          SelfTransformer.wovenClass(NAME),
          "a caller that only holds the name constant keeps getting the woven class");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void theBootstrapLoaderIsItsOwnIdentity() throws Exception {
    // A bootstrap class (null loader) must not be confused with an application class of the same
    // name, and the bootstrap key must survive the purge of reclaimed loaders.
    ClassIdentity bootstrap = ClassIdentity.of(null, NAME);
    assertEquals(bootstrap, ClassIdentity.of(null, NAME));
    assertTrue(bootstrap.isDead() == false, "the bootstrap loader can never be reclaimed");
    assertNull(bootstrap.loader());
  }

  @Test
  void forgetLoaderDropsEveryRecordOfThatLoaderAndKeepsTheOthers() throws Exception {
    Instrumentation instrumentation = attach();
    byte[] bytes = fixtureBytes();
    Class<?> first = defineInFreshLoader(bytes);
    Class<?> second = defineInFreshLoader(bytes);

    SelfTransformer transformer = weavingTransformer(instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {first});
      transformer.retransform(new Class<?>[] {second});
      int before = SelfTransformer.wovenClassCount();

      int dropped = SelfTransformer.forgetLoader(first.getClassLoader());
      assertTrue(dropped >= 1, "forgetLoader must report what it dropped, got " + dropped);
      assertNull(SelfTransformer.wovenClass(first.getClassLoader(), NAME));
      assertFalse(SelfTransformer.isWoven(first));
      assertSame(
          second,
          SelfTransformer.wovenClass(second.getClassLoader(), NAME),
          "forgetting one loader must not touch another loader's records");
      assertTrue(
          SelfTransformer.wovenClassCount() < before,
          "the record must shrink when a loader is forgotten");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aRedefinitionOfOneLoaderKeepsTheOtherLoadersNameIndex() throws Exception {
    // The plan cache is invalidated on every registry edit, so two products sharing a registry
    // re-weave the same name in turn. The second weave must not leave the first product's class
    // stranded in the name-only index, or a name-form hook resolves the wrong product's class.
    Instrumentation instrumentation = attach();
    byte[] bytes = fixtureBytes();
    Class<?> first = defineInFreshLoader(bytes);
    Class<?> second = defineInFreshLoader(bytes);

    SelfTransformer transformer = weavingTransformer(instrumentation);
    transformer.install();
    try {
      transformer.retransform(new Class<?>[] {first});
      assertSame(first, SelfTransformer.wovenClass(NAME));

      transformer.retransform(new Class<?>[] {second});
      assertSame(
          second,
          SelfTransformer.wovenClass(NAME),
          "the later weave is the name index's answer");

      // Back to the first: the plan now differs, so the engine re-emits. Recording the second
      // loader's class is what the name index does; what must not happen is the second loader's
      // class being named while the first loader's record was the one written.
      transformer.retransform(new Class<?>[] {first});
      assertSame(
          first,
          SelfTransformer.wovenClass(NAME),
          "re-weaving the first loader's class must put it back in the name index");
      assertSame(first, SelfTransformer.wovenClass(first.getClassLoader(), NAME));
      assertSame(second, SelfTransformer.wovenClass(second.getClassLoader(), NAME));
    } finally {
      transformer.uninstall();
    }
  }
}
