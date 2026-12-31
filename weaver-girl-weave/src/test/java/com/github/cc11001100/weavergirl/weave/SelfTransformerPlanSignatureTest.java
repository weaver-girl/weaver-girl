package com.github.cc11001100.weavergirl.weave;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Test;

/**
 * Pins the rule that lets a runtime pointcut edit skip the retransform: a definition change that
 * leaves the emitted method plans unchanged must not make the JVM throw away compiled code.
 *
 * <p>The plans carry no interceptor identity. The hooks read the registry at call time, so adding a
 * second interceptor to a method already woven with the same advice, or replacing that interceptor's
 * body, produces byte-identical output. Answering {@code null} to the JVM in that case is the
 * difference between a quiet edit and one that deoptimizes a hot method mid-traffic.
 *
 * <p>The tests below change what the planner returns and assert the engine's own verdict, not a
 * byte diff of the emitted class. The end-to-end consequence (no {@code make not entrant}) is
 * measured by {@code AttachAfterC2Probe}.
 */
class SelfTransformerPlanSignatureTest {

  private static final String TARGET = "appfixture/WovenTarget";

  /** Each test gets its own record, so "nothing woven yet" is the real starting state. */
  private static final java.util.Map<ClassIdentity, String> freshRecord() {
    return new java.util.concurrent.ConcurrentHashMap<>();
  }

  /** A planner whose answer this test can change between calls, standing in for the registry. */
  private static final class ScriptedPlanner implements SelfTransformer.Planner {
    final AtomicReference<List<MethodWeaver.Plan>> plans = new AtomicReference<>();

    @Override
    public List<MethodWeaver.Plan> plansFor(String internalName, ClassLoader classLoader) {
      return TARGET.equals(internalName) ? plans.get() : null;
    }
  }

  private static MethodWeaver.Plan businessPlan() {
    return MethodWeaver.Plan.forMethod("work", Hooks.class.getName().replace('.', '/'));
  }

  /** A hook holder the woven calls can resolve. */
  public static final class Hooks {
    public static void hookEnter() {}

    public static void hookExit() {}

    public static void hookThrowable(Throwable thrown) {}
  }

  @Test
  void aReweaveWithTheSamePlansIsNotSubmitted() {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    ScriptedPlanner planner = new ScriptedPlanner();
    List<MethodWeaver.Plan> plans = new ArrayList<>();
    plans.add(businessPlan());
    planner.plans.set(plans);

    SelfTransformer transformer = new SelfTransformer(planner, instrumentation, freshRecord());
    transformer.install();
    try {
      Class<?> target = appfixture.WovenTarget.class;
      // Before any weave this transformer has no record, so the class must be visited.
      assertFalse(
          transformer.plansUnchangedFor(target),
          "a class with no recorded weave must be submitted");
      // The first weave records the fingerprint.
      transformer.retransform(new Class<?>[] {target});

      // A second retransform of the same plan set must not be submitted: the bytes would be equal,
      // so the only effect would be discarding the method's compiled code.
      assertTrue(
          transformer.plansUnchangedFor(target),
          "re-weaving the same plan set must be reported as unchanged");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aNewMethodInThePlanIsSubmitted() {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    ScriptedPlanner planner = new ScriptedPlanner();
    List<MethodWeaver.Plan> before = new ArrayList<>();
    before.add(businessPlan());
    planner.plans.set(before);

    SelfTransformer transformer = new SelfTransformer(planner, instrumentation, freshRecord());
    transformer.install();
    try {
      Class<?> target = appfixture.WovenTarget.class;
      transformer.retransform(new Class<?>[] {target});

      // The plan gains a second method: new bytecode is needed, so it must not be skipped.
      List<MethodWeaver.Plan> grown = new ArrayList<>();
      grown.add(businessPlan());
      grown.add(MethodWeaver.Plan.forMethod("other", Hooks.class.getName().replace('.', '/')));
      planner.plans.set(grown);
      assertFalse(
          transformer.plansUnchangedFor(target),
          "a plan that gains a method must be retransformed");
    } finally {
      transformer.uninstall();
    }
  }

  @Test
  void aClassThisTransformerNeverSawIsSubmitted() {
    Instrumentation instrumentation = ByteBuddyAgent.install();
    ScriptedPlanner planner = new ScriptedPlanner();
    planner.plans.set(Collections.<MethodWeaver.Plan>emptyList());

    SelfTransformer transformer = new SelfTransformer(planner, instrumentation, freshRecord());
    transformer.install();
    try {
      Class<?> target = appfixture.WovenTarget.class;
      // Nothing this transformer has woven yet: the class has no entry, so it must be visited.
      assertFalse(
          transformer.plansUnchangedFor(target),
          "a class with no recorded weave must be visited");
      // A retransform of a class the planner selects nothing in records the empty plan; the
      // class's bytes are unchanged, so a later retransform of the same answer is skipped.
      transformer.retransform(new Class<?>[] {target});
      assertTrue(
          transformer.plansUnchangedFor(target),
          "the same (empty) plan twice is still the same bytes");
    } finally {
      transformer.uninstall();
    }
  }
}
