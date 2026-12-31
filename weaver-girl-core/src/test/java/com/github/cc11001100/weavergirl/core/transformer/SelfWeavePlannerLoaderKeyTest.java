package com.github.cc11001100.weavergirl.core.transformer;

import static org.junit.jupiter.api.Assertions.*;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.weave.ClassIdentity;
import com.github.cc11001100.weavergirl.weave.MethodWeaver;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The planner's per-class plan cache was keyed by the class name alone, and its loaded path by
 * the dotted name while its definition path used the internal name. Two products under one agent
 * may each define the class from different bytes: the method table read from the class file is
 * the loader's class path, so the plans genuinely differ, and a name-only key answers one
 * product's class with the other's plan. The cache is now one (loader, name) key space.
 */
class SelfWeavePlannerLoaderKeyTest {

  private static final String FIXTURE = "com/example/identity/Target";
  private static final String BINARY = "com.example.identity.Target";

  /** A loader of its own that answers class-file reads from the bytes it was given. */
  private static final class ByteLoader extends URLClassLoader {
    private final java.util.Map<String, byte[]> resources = new java.util.HashMap<>();

    ByteLoader(byte[] bytes) {
      super(new URL[0], null);
      resources.put(FIXTURE + ".class", bytes);
    }

    @Override
    public java.io.InputStream getResourceAsStream(String name) {
      byte[] bytes = resources.get(name);
      return bytes == null ? null : new java.io.ByteArrayInputStream(bytes);
    }
  }

  private static byte[] fixtureBytes() throws Exception {
    try (InputStream in =
        com.example.identity.Target.class.getClassLoader().getResourceAsStream(FIXTURE + ".class")) {
      assertNotNull(in);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  /** The fixture plus a method of its own, so the two versions' method tables differ. */
  private static byte[] fixturePlusExtra() throws Exception {
    byte[] original = fixtureBytes();
    ClassReader reader = new ClassReader(original);
    ClassWriter writer = new ClassWriter(reader, 0);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          @Override
          public void visitEnd() {
            MethodVisitor extra =
                super.visitMethod(Opcodes.ACC_PUBLIC, "extra", "()V", null, null);
            extra.visitCode();
            extra.visitInsn(Opcodes.RETURN);
            extra.visitMaxs(0, 1);
            extra.visitEnd();
            super.visitEnd();
          }
        },
        0);
    return writer.toByteArray();
  }

  private static InterceptorDefinition definition(String name, MethodMatcher methods) {
    return new InterceptorDefinition(
        name,
        new Pointcut(ClassMatcher.byName(BINARY), methods),
        new Interceptor() {},
        0,
        InterceptorDefinition.AdviceMode.STANDARD);
  }

  @Test
  void twoLoadersWithDifferentClassFilesGetTheirOwnPlans() throws Exception {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    registry.register(definition("work-or-extra", MethodMatcher.byNamePattern("work|extra")));

    SelfWeavePlanner planner = new SelfWeavePlanner(registry, java.util.Collections.emptyList());
    ClassLoader plain = new ByteLoader(fixtureBytes());
    ClassLoader richer = new ByteLoader(fixturePlusExtra());

    List<MethodWeaver.Plan> plainPlans =
        planner.plansForBeingDefined(FIXTURE, plain, "java/lang/Object", null);
    assertNotNull(plainPlans);
    assertEquals(
        1,
        countPlans(plainPlans, "work"),
        "the plain version has one matching method: " + signatures(plainPlans));

    // Under a name-only key this answer would be the plain version's cached plan, and the
    // richer loader's class — which does declare `extra` — would silently miss its hook.
    List<MethodWeaver.Plan> richerPlans =
        planner.plansForBeingDefined(FIXTURE, richer, "java/lang/Object", null);
    assertNotNull(richerPlans);
    assertTrue(
        countPlans(richerPlans, "extra") > 0,
        "the richer loader's class declares `extra` and must be planned for it: "
            + signatures(richerPlans));
    assertEquals(
        1,
        countPlans(plainPlans, "work"),
        "asking for the second loader must not have rewritten the first answer");

    planner.forgetLoader(richer);
    List<MethodWeaver.Plan> cachedAgain =
        planner.plansForBeingDefined(FIXTURE, plain, "java/lang/Object", null);
    assertTrue(
        countPlans(cachedAgain, "extra") == 0,
        "forgetting one loader must not disturb the other loader's cached plan");
  }

  static final class LoadedPlannerProbe {
    static java.util.List<MethodWeaver.Plan> plansForLoaded(
        SelfWeavePlanner planner, Class<?> loaded) {
      return planner.plansForLoaded(loaded);
    }

    static java.util.List<MethodWeaver.Plan> plansForBeingDefined(
        SelfWeavePlanner planner, String internalName, ClassLoader loader) {
      return planner.plansForBeingDefined(internalName, loader, "java/lang/Object", null);
    }
  }

  @Test
  void theLoadedPathAndTheDefinitionPathShareOneKeySpace() throws Exception {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    registry.register(definition("work-or-extra", MethodMatcher.byNamePattern("work|extra")));
    SelfWeavePlanner planner = new SelfWeavePlanner(registry, java.util.Collections.emptyList());

    // The loaded path used the dotted name while the definition path used the internal one, so
    // an entry written by one was never found by the other and both paid for their own scan.
    // One key space means the second path finds the first answer — which is what makes "the
    // class is defined, then reloaded" settle instead of re-planning.
    //
    // The fixture's own loader is the context loader of this test JVM, so the definition path
    // reads the same class file the loaded path reflected over.
    ClassLoader loader = com.example.identity.Target.class.getClassLoader();
    List<MethodWeaver.Plan> loaded =
        LoadedPlannerProbe.plansForLoaded(planner, com.example.identity.Target.class);
    assertNotNull(loaded);
    assertTrue(countPlans(loaded, "work") > 0, "the loaded choice of the same class");

    List<MethodWeaver.Plan> definedAgain =
        LoadedPlannerProbe.plansForBeingDefined(planner, FIXTURE, loader);
    assertEquals(
        signatures(loaded),
        signatures(definedAgain),
        "one class, one loader, one answer — whichever path asked first");
  }

  /** How many plans name {@code method}. */
  private static int countPlans(List<MethodWeaver.Plan> plans, String method) {
    int count = 0;
    for (MethodWeaver.Plan plan : plans) {
      if (method.equals(plan.methodName())) {
        count++;
      }
    }
    return count;
  }

  private static String signatures(List<MethodWeaver.Plan> plans) {
    StringBuilder out = new StringBuilder();
    for (MethodWeaver.Plan plan : plans) {
      out.append(plan.signature()).append(';');
    }
    return out.toString();
  }

  @SuppressWarnings("unused")
  private static final ClassIdentity IDENTITY = ClassIdentity.of(null, FIXTURE);
}
