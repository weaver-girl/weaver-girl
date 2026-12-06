package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

/** Behavioural tests for local-slot reporting. */
class LocalWeaverTest {

  private static byte[] classBytes(Class<?> type) throws IOException {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = LocalWeaverTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, "test class bytes must be on the classpath: " + resource);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static Class<?> load(String className, byte[] bytes) throws Exception {
    ClassLoader parent = LocalWeaverTest.class.getClassLoader();
    ClassLoader loader =
        new ClassLoader(parent) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(className)) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, bytes, 0, bytes.length);
              }
              if (resolve) {
                resolveClass(loaded);
              }
              return loaded;
            }
            return super.loadClass(name, resolve);
          }
        };
    return loader.loadClass(className);
  }

  private static Class<?> weave(String method) throws Exception {
    return load(
        "appfixture.LocalHost",
        LocalWeaver.weave(
            classBytes(appfixture.LocalHost.class),
            Collections.singletonList(
                new LocalWeaver.Plan(
                    method,
                    null,
                    appfixture.LocalHooks.class.getName().replace('.', '/'),
                    "local"))));
  }

  private static String events() {
    return appfixture.LocalHooks.events.toString();
  }

  @Test
  void anIntCopyIsReadAndWrittenWithItsValue() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("copyAndAdd");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // iload_1; istore_2; iload_2; iconst_1; iadd; ireturn
    assertEquals(8, (int) hostType.getMethod("copyAndAdd", int.class).invoke(instance, 7));
    assertEquals(
        "copyAndAdd#1:" + Opcodes.ILOAD + "=7,"
            + "copyAndAdd#2:" + Opcodes.ISTORE + "=7,"
            + "copyAndAdd#2:" + Opcodes.ILOAD + "=7,",
        events());
  }

  @Test
  void aLongIsBoxedAndReportedAcrossItsTwoSlots() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("doubleIt");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(10L, (long) hostType.getMethod("doubleIt", long.class).invoke(instance, 5L));
    assertEquals(
        "doubleIt#1:" + Opcodes.LLOAD + "=5,"
            + "doubleIt#3:" + Opcodes.LSTORE + "=10,"
            + "doubleIt#3:" + Opcodes.LLOAD + "=10,",
        events());
  }

  @Test
  void floatsAndDoublesAreBoxedByTheirOpcode() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> floatHost = weave("halve");
    Object floatInstance = floatHost.getDeclaredConstructor().newInstance();
    assertEquals(4.5f, (float) floatHost.getMethod("halve", float.class).invoke(floatInstance, 9f));
    assertEquals(
        "halve#1:" + Opcodes.FLOAD + "=9.0,"
            + "halve#2:" + Opcodes.FSTORE + "=4.5,"
            + "halve#2:" + Opcodes.FLOAD + "=4.5,",
        events());

    appfixture.LocalHooks.events.setLength(0);
    Class<?> doubleHost = weave("quarter");
    Object doubleInstance = doubleHost.getDeclaredConstructor().newInstance();
    assertEquals(
        2.5,
        (double) doubleHost.getMethod("quarter", double.class).invoke(doubleInstance, 10.0));
    assertEquals(
        "quarter#1:" + Opcodes.DLOAD + "=10.0,"
            + "quarter#3:" + Opcodes.DSTORE + "=2.5,"
            + "quarter#3:" + Opcodes.DLOAD + "=2.5,",
        events());
  }

  @Test
  void anIincReportsTheIncrementedValue() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("increment");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    assertEquals(8, (int) hostType.getMethod("increment", int.class).invoke(instance, 7));
    assertEquals(
        "increment#1:" + Opcodes.IINC + "=8," + "increment#1:" + Opcodes.ILOAD + "=8,",
        events());
  }

  @Test
  void aReferenceLoadIsReportedWhenTheMethodCannotHoldAnUninitializedOne() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("identity");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // aload_1; areturn — no NEW, so the reference is provably initialized.
    assertEquals("x", hostType.getMethod("identity", String.class).invoke(instance, "x"));
    assertEquals("identity#1:" + Opcodes.ALOAD + "=x,", events());
  }

  @Test
  void aReferenceStoreIsParkedAndReportedThenReplayed() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("storeAndReturn");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // aload_1; astore_2; aload_2; areturn
    assertEquals("v", hostType.getMethod("storeAndReturn", String.class).invoke(instance, "v"));
    assertEquals(
        "storeAndReturn#1:" + Opcodes.ALOAD + "=v,"
            + "storeAndReturn#2:" + Opcodes.ASTORE + "=v,"
            + "storeAndReturn#2:" + Opcodes.ALOAD + "=v,",
        events());
  }

  @Test
  void aMethodThatAllocatesReportsNumericLocalsButNotReferences() throws Exception {
    appfixture.LocalHooks.events.setLength(0);
    Class<?> hostType = weave("createsAnObject");
    Object instance = hostType.getDeclaredConstructor().newInstance();

    // A NEW in the body means a slot could hold an uninitialized reference: aload_3/astore_3 stay
    // untouched, while the numeric locals are still reported.
    assertEquals(14, (int) hostType.getMethod("createsAnObject", int.class).invoke(instance, 7));
    assertEquals(
        "createsAnObject#1:" + Opcodes.ILOAD + "=7,"
            + "createsAnObject#2:" + Opcodes.ISTORE + "=14,"
            + "createsAnObject#2:" + Opcodes.ILOAD + "=14,",
        events());
  }

  @Test
  void anUnplannedOrEmptyPlanLeavesTheClassAlone() throws IOException {
    byte[] original = classBytes(appfixture.LocalHost.class);
    assertArrayEquals(original, LocalWeaver.weave(original, Collections.emptyList()));
    assertArrayEquals(original, LocalWeaver.weave(original, null));
    assertArrayEquals(
        original,
        LocalWeaver.weave(
            original,
            Collections.singletonList(
                new LocalWeaver.Plan(
                    "doesNotExist",
                    null,
                    appfixture.LocalHooks.class.getName().replace('.', '/'),
                    "local"))));
  }
}
