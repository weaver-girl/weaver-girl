package com.github.cc11001100.weavergirl.core.bench;

import com.github.cc11001100.weavergirl.core.WeaverGirl;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import probefixture.shapes.Shapes;

/**
 * Which language shapes can a pointcut actually reach, and does the hook fire on each?
 *
 * <p>For every shape: register a pointcut, call the method, and report whether the hook fired.
 * A shape that registers but never fires is the silent failure a real framework would hit first.
 */
public final class ShapeMatrixProbe {
  static final AtomicInteger HITS = new AtomicInteger();

  private static final List<String> RESULTS = new ArrayList<>();

  public static void main(String[] args) throws Exception {
    net.bytebuddy.agent.ByteBuddyAgent.install();
    WeaverGirl agent = WeaverGirl.bootstrap(ByteBuddyAgent.install());
    try {
      // 1) bridge method: the subclass only declares convert(String); the bridge convert(Object)
      //    is compiler-generated, and a raw call goes through it.
      shape(agent, "bridge-method", Shapes.StringBase.class, "convert",
          () -> {
            Shapes.Base raw = new Shapes.StringBase();
            return raw.convert((Object) "x");
          });

      // 2) interface default method, called on an implementing class.
      shape(agent, "default-method", Shapes.DefaultImpl.class, "greet",
          () -> new Shapes.DefaultImpl().greet("x"));

      // 3) enum: an ordinary method on the enum class.
      shape(agent, "enum-method", Shapes.Colour.class, "lower",
          () -> Shapes.Colour.RED.lower());

      // 4) enum: the static synthesized valueOf.
      shape(agent, "enum-valueOf", Shapes.Colour.class, "valueOf",
          () -> Shapes.Colour.valueOf("RED"));

      // 5) record accessor.
      shape(agent, "record-accessor", Shapes.Point.class, "x",
          () -> new Shapes.Point(1, 2).x());

      // 6) record generated toString.
      shape(agent, "record-toString", Shapes.Point.class, "toString",
          () -> new Shapes.Point(1, 2).toString());

      // 7) synchronized instance method.
      shape(agent, "synchronized-inst", Shapes.Locked.class, "inst",
          () -> new Shapes.Locked().inst(1));

      // 8) synchronized static method.
      shape(agent, "synchronized-stat", Shapes.Locked.class, "stat",
          () -> Shapes.Locked.stat(1));

      // 9) inner class method.
      shape(agent, "inner-class-method", Shapes.Outer.Inner.class,
          "value", () -> new Shapes.Outer().makeInner().value(), Shapes.Outer.Inner.class);

      // 10) constructor (both overloads).
      shape(agent, "constructor", Shapes.Chain.class, "<init>",
          () -> new Shapes.Chain().hashCode(), null);

      // 11) lambda body (the synthesized method on the lambda's class).
      // The synthesized body is private; the probe calls it reflectively. A pointcut on it
      // answers "can the engine reach a lambda body", separately from "does the SAM dispatch to
      // the woven method" (answer: it does not -- the lambda class is defined before any
      // definition could select it, and the SAM holds a direct reference).
      shape(agent, "lambda-body", Shapes.class, "lambda$lambda$0", () -> {
        java.lang.reflect.Method body = Shapes.class.getDeclaredMethod("lambda$lambda$0", String.class);
        body.setAccessible(true);
        return body.invoke(null, "x");
      });

      // 12) static generic method (normal, not inside a lambda).
      shape(agent, "static-generic", Shapes.class, "echo",
          () -> Shapes.<String>echo("x"));

      // 13) interface static method: no instance, the JVM calls it as an ordinary static.
      shape(agent, "interface-static", Shapes.Helper.class, "help",
          () -> Shapes.Helper.help("x"));

      // 14) the target behind a JDK dynamic proxy: the proxy class forwards to the real impl, so
      //     the hook has to fire on the impl even when the caller holds a Proxy.
      shape(agent, "proxy-behind", Shapes.ServiceImpl.class, "call",
          () -> {
            Shapes.Service proxied =
                (Shapes.Service)
                    java.lang.reflect.Proxy.newProxyInstance(
                        ShapeMatrixProbe.class.getClassLoader(),
                        new Class<?>[] {Shapes.Service.class},
                        (proxy, method, invocationArgs) ->
                        method.invoke(new Shapes.ServiceImpl(), invocationArgs));
            return proxied.call("x");
          });
    } finally {
      agent.shutdown();
    }
    for (String r : RESULTS) {
      System.out.println("SHAPE " + r);
    }
  }

  private static void shape(
      WeaverGirl agent, String label, Class<?> target, String method, ThrowingSupplier call) {
    shape(agent, label, target, method, call, target);
  }

  private static void shape(
      WeaverGirl agent,
      String label,
      Class<?> classMatched,
      String method,
      ThrowingSupplier call,
      Class<?> declaringClass) {
    int before = HITS.get();
    String registered = "ok";
    try {
      agent.interceptClassPattern(classMatched.getName().replace("$", "\\$"))
          .method(method)
          .before(inv -> HITS.incrementAndGet())
          .install();
    } catch (Throwable failure) {
      registered = "register-failed:" + failure.getClass().getSimpleName();
    }
    String called = "ok";
    int calls = 0;
    try {
      // Three calls: a hook that fires once per selection rather than once per invocation shows
      // up as hits != calls, which "hits == 1" on a single call cannot distinguish.
      for (int rep = 0; rep < 3; rep++) {
        call.get();
        calls++;
      }
    } catch (Throwable failure) {
      called = "call-failed:" + failure.getClass().getSimpleName();
    }
    int hits = HITS.get() - before;
    // A constructor chain legitimately fires more than once per new: this(41) runs the other
    // overload, and both overloads are woven by a "<init>" pointcut.
    boolean ok = hits >= calls;
    RESULTS.add(label + " register=" + registered + " call=" + called
        + " calls=" + calls + " hits=" + hits + (ok ? "" : "  <<< MISSING"));
  }

  interface ThrowingSupplier {
    Object get() throws Throwable;
  }
}
