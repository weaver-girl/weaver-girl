package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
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

/**
 * What a woven method costs when its call reaches the hook but matches no definition — a pointcut
 * registered for another method of the same class, or one whose runtime matcher rejects this call.
 *
 * <p>This is the floor a deployment pays for every woven method that carries a plan it does not
 * use on a given call. It is measured against the same bytes unwoven, so the difference is exactly
 * the scaffold plus an empty dispatch.
 *
 * <pre>
 *   java -cp &lt;core test classpath&gt; com.github.cc11001100.weavergirl.core.bench.EmptyDispatchProbe
 * </pre>
 */
public final class EmptyDispatchProbe {

  public interface Workload {
    long work(long value);
  }

  public static class Target implements Workload {
    @Override
    public long work(long value) {
      return value + 1L;
    }
  }

  private static final long CALLS = 2_000_000L;
  public static volatile long sink;

  public static class Noop implements Interceptor {}

  private static Workload plain;
  private static Workload today;
  private static DefaultInterceptorRegistry registry;

  public static void main(String[] args) throws Exception {
    // The hooks live on SelfWeaveHooks in production; this probe uses an empty-dispatch twin so
    // "no definition matches" is measured without a real EnterState allocation.
    byte[] original = bytesOf(Target.class);
    registry = new DefaultInterceptorRegistry();
    registry.register(
        new InterceptorDefinition(
            "noop",
            new Pointcut(
                ClassMatcher.byName(Target.class.getName()),
                MethodMatcher.byNamePattern("neverMatchesThisName")),
            new Noop(),
            0));

    plain = define(original, false);
    today = define(original, true);

    print("plain", measure(plain));
    print("woven-empty-dispatch", measure(today));

    if (sink == -1L) {
      System.out.println("impossible");
    }
  }

  private static void print(String name, long nsPerCall) {
    System.out.println(String.format("%-22s ns/call = %d", name, nsPerCall));
  }

  private static long measure(Workload workload) {
    InterceptorHolder.setRegistry(registry);
    for (int i = 0; i < 12; i++) {
      segment(workload);
    }
    long best = Long.MAX_VALUE;
    for (int i = 0; i < 7; i++) {
      best = Math.min(best, segment(workload));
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

  /** The production byte shape: the CARRY protocol under the class identity. */
  private static byte[] woven(byte[] original) {
    return MethodWeaver.weave(
        original,
        Collections.singletonList(
            new MethodWeaver.Plan(
                "work",
                "(J)J",
                SelfWeaveHooks.class.getName().replace('.', '/'),
                MethodWeaver.Mode.CARRY,
                new MethodWeaver.HookNames(
                    "methodEnter", "methodExit", "methodThrowable",
                    MethodWeaver.SKIP_CHECK, MethodWeaver.IDENTITY_CLASS))));
  }

  private static Workload define(byte[] classBytes, boolean weave) throws Exception {
    byte[] body = weave ? woven(classBytes) : classBytes;
    ClassLoader parent = EmptyDispatchProbe.class.getClassLoader();
    ClassLoader loader =
        new ClassLoader(parent) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(Target.class.getName())) {
              Class<?> loaded = findLoadedClass(name);
              if (loaded == null) {
                loaded = defineClass(name, body, 0, body.length);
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
    try (InputStream in = EmptyDispatchProbe.class.getClassLoader().getResourceAsStream(resource)) {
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
