package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import com.github.cc11001100.weavergirl.core.transformer.SelfWeaveHooks;
import com.github.cc11001100.weavergirl.weave.MethodWeaver;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;

/**
 * Per-call cost of one hooked method on the production byte shape, by hook shape.
 *
 * <p>The target is woven with {@link MethodWeaver} (the same weaver the agent installs) and defined
 * into a child-first loader, so the call is a direct interface call. Every row runs the same class
 * body; only the weave and the registered definition differ.
 *
 * <ul>
 *   <li>{@code plain} — the same bytes, unwoven: the floor.
 *   <li>{@code woven-none} — woven, no definition: the guard and an empty dispatch.
 *   <li>{@code before-only} — one definition with only {@code before}.
 *   <li>{@code before-after} — the same plus {@code after}.
 *   <li>{@code before-miss} — a definition whose matcher cannot match this call.
 * </ul>
 *
 * <p>Each loop writes the call's result to a {@code volatile} field, so the JIT cannot fold the
 * loop into a constant. Without that, a hook whose only effect is a compile-time constant makes the
 * whole loop disappear and every row reports ~0 ns.
 *
 * <pre>
 *   java -cp &lt;core test classpath&gt; com.github.cc11001100.weavergirl.core.bench.HookOverheadProbe
 * </pre>
 */
public final class HookOverheadProbe {

  /** The calling shape every scenario uses, so the dispatch cost is identical. */
  public interface Workload {
    long work(long value);
  }

  /** The class body every scenario defines. */
  public static class Target implements Workload {
    @Override
    public long work(long value) {
      return value + 1L;
    }
  }

  private static final long CALLS = 2_000_000L;

  /** Observed by every hook and every loop; volatile so neither can be folded away. */
  public static volatile long sink;

  /** A hook with only a before callback. */
  public static class BeforeOnly implements Interceptor {
    @Override
    public void before(MethodInvocation invocation) {
      sink += 1L;
    }
  }

  /** The same plus after. */
  public static class BeforeAfter implements Interceptor {
    @Override
    public void before(MethodInvocation invocation) {
      sink += 1L;
    }

    @Override
    public void after(MethodInvocation invocation) {
      sink += 2L;
    }
  }

  private static Workload plain;
  private static Workload wovenNone;
  private static Workload beforeOnly;
  private static Workload beforeAfter;
  private static Workload beforeMiss;
  private static Workload nameBeforeOnly;
  private static Workload nameBeforeAfter;

  public static void main(String[] args) throws Exception {
    byte[] original = bytesOf(Target.class);

    plain = define(original);
    wovenNone = define(woven(original));

    beforeOnly = define(woven(original));
    beforeAfter = define(woven(original));
    beforeMiss = define(woven(original));
    nameBeforeOnly = define(wovenByName(original));
    nameBeforeAfter = define(wovenByName(original));

    print("plain", measure(plain, null));
    print("woven-none", measure(wovenNone, null));
    print("before-only", measure(beforeOnly, registry("work", new BeforeOnly(), "before-only")));
    print("before-after", measure(beforeAfter, registry("work", new BeforeAfter(), "before-after")));
    print("before-miss",
        measure(beforeMiss, registry("neverMatches.*", new BeforeOnly(), "before-miss")));
    print("name-before-only",
        measure(nameBeforeOnly, registry("work", new BeforeOnly(), "name-before-only")));
    print("name-before-after",
        measure(nameBeforeAfter, registry("work", new BeforeAfter(), "name-before-after")));

    if (sink == -1L) {
      System.out.println("impossible");
    }
  }

  private static void print(String name, long nsPerCall) {
    System.out.println(String.format("%-14s ns/call = %d", name, nsPerCall));
  }

  /** Direct interface calls; best of several segments after enough warm-up for C2. */
  private static long measure(Workload workload, DefaultInterceptorRegistry registry) {
    InterceptorHolder.setRegistry(registry);
    for (int i = 0; i < 12; i++) {
      segment(workload);
    }
    long best = Long.MAX_VALUE;
    for (int i = 0; i < 7; i++) {
      long ns = segment(workload);
      if (ns < best) {
        best = ns;
      }
    }
    return best / CALLS;
  }

  private static long segment(Workload workload) {
    long start = System.nanoTime();
    for (long i = 0; i < CALLS; i++) {
      sink = workload.work(i);
    }
    return System.nanoTime() - start;
  }

  private static DefaultInterceptorRegistry registry(
      String methodPattern, Interceptor interceptor, String name) {
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    MethodMatcher matcher =
        methodPattern.endsWith("*")
            ? MethodMatcher.byNamePattern(methodPattern)
            : MethodMatcher.byName(methodPattern);
    registry.register(
        new InterceptorDefinition(
            name,
            new Pointcut(ClassMatcher.byName(Target.class.getName()), matcher),
            interceptor,
            0));
    return registry;
  }

  /** The woven bytes: the CARRY protocol, class identity, exactly as the planner now emits. */
  private static byte[] woven(byte[] original) {
    List<MethodWeaver.Plan> plans =
        Collections.singletonList(
            new MethodWeaver.Plan(
                "work",
                "(J)J",
                SelfWeaveHooks.class.getName().replace('.', '/'),
                MethodWeaver.Mode.CARRY,
                new MethodWeaver.HookNames(
                    "methodEnter", "methodExit", "methodThrowable",
                    MethodWeaver.SKIP_CHECK, MethodWeaver.IDENTITY_CLASS)));
    return MethodWeaver.weave(original, plans);
  }

  /** The same protocol under the name identity, the shape this change replaced. */
  private static byte[] wovenByName(byte[] original) {
    List<MethodWeaver.Plan> plans =
        Collections.singletonList(
            new MethodWeaver.Plan(
                "work",
                "(J)J",
                SelfWeaveHooks.class.getName().replace('.', '/'),
                MethodWeaver.Mode.CARRY,
                new MethodWeaver.HookNames("methodEnter", "methodExit", "methodThrowable")));
    return MethodWeaver.weave(original, plans);
  }

  /** Defines the bytes into a child-first loader so it shadows the parent's copy for this name. */
  private static Workload define(byte[] bytes) throws Exception {
    ClassLoader parent = HookOverheadProbe.class.getClassLoader();
    ClassLoader loader =
        new ClassLoader(parent) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(Target.class.getName())) {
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
    return (Workload) loader.loadClass(Target.class.getName()).getDeclaredConstructor().newInstance();
  }

  private static byte[] bytesOf(Class<?> type) throws Exception {
    String resource = type.getName().replace('.', '/') + ".class";
    try (InputStream in = HookOverheadProbe.class.getClassLoader().getResourceAsStream(resource)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    }
  }
}
