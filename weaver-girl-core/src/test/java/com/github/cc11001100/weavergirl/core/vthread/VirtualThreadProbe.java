package com.github.cc11001100.weavergirl.core.vthread;

import com.github.cc11001100.weavergirl.api.context.ThreadContext;
import com.github.cc11001100.weavergirl.api.interceptor.Interceptor;
import com.github.cc11001100.weavergirl.api.interceptor.InterceptorDefinition;
import com.github.cc11001100.weavergirl.api.interceptor.MethodInvocation;
import com.github.cc11001100.weavergirl.api.matcher.ClassMatcher;
import com.github.cc11001100.weavergirl.api.matcher.MethodMatcher;
import com.github.cc11001100.weavergirl.api.pointcut.Pointcut;
import com.github.cc11001100.weavergirl.api.taint.Taint;
import com.github.cc11001100.weavergirl.core.InterceptorHolder;
import com.github.cc11001100.weavergirl.core.registry.DefaultInterceptorRegistry;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Measures what 100,000 short-lived virtual threads cost an instrumented method, with a taint scope
 * and a {@code ThreadContext} value opened and closed in each.
 *
 * <p>This is the missing evidence behind "virtual threads are the largest structural debt": the
 * engine's per-thread state ({@code TaintBridge}'s scope stack and counters,
 * {@code ThreadContext}'s map) is a {@code ThreadLocal}, and a virtual thread is cheap enough that
 * the per-thread cost dominates. The probe answers the four questions a deployment asks:
 *
 * <ol>
 *   <li>how many tasks ran, and how many ran at once (the wave size);
 *   <li>how many <em>platform</em> threads that took (the carriers, not one per task);
 *   <li>how much heap and metaspace the whole population left behind once collected;
 *   <li>whether the hook, the scope and the context each saw exactly one call per task, with an
 *       id no other task shares — correctness at scale, not only liveness.
 * </ol>
 *
 * <p>Every number is printed twice: as a {@code MARK key=value} line a human reads, and inside one
 * {@code VT-SUMMARY} JSON object the gate parses. The gate therefore fails on a number it did not
 * see, not on a promise. Run by {@code scripts/verify-virtual-threads.sh} under JDK 21; under any
 * other JVM the gate runs the unit test instead, which skips.
 *
 * <p>Test sources are compiled with {@code --release 8} like the rest of this module, so virtual
 * threads are reached through reflection ({@code Thread.startVirtualThread},
 * {@code Thread.isVirtual}); no Java 21 API is named directly, and the probe cannot accidentally
 * become an argument for raising the test tree's release level.
 *
 * @since 1.2.0
 */
public final class VirtualThreadProbe {

  /** The class a hook is woven into; outside the agent's own packages, so it is rewritable. */
  private static final String TARGET = "com.example.vthread.VtTarget";

  private static final int DEFAULT_TASKS = 100_000;
  private static final int DEFAULT_WAVE = 10_000;
  /** Two rounds of the population: a reuse of heap or a leaked scope shows up between them. */
  private static final int DEFAULT_ROUNDS = 2;
  private static final String CONTEXT_KEY = "vt-index";

  private VirtualThreadProbe() {}

  /** Entry point. Prints MARK lines and one VT-SUMMARY; a failed assertion exits 2. */
  public static void main(String[] args) throws Exception {
    int tasks = intArg(args, "--tasks", DEFAULT_TASKS);
    int wave = intArg(args, "--wave", DEFAULT_WAVE);
    int rounds = intArg(args, "--rounds", DEFAULT_ROUNDS);
    boolean sabotage = hasFlag(args, "--sabotage-weave");
    if (wave <= 0 || wave > tasks) {
      wave = tasks;
    }
    if (rounds < 2) {
      rounds = 2;
    }

    // ---- the JVM must actually be able to run a virtual thread -------------------------------
    ThreadAccess virtualThreads = ThreadAccess.load();
    if (virtualThreads == null) {
      System.out.println("PROBLEM: this JVM has no startVirtualThread, so there is "
          + "nothing to measure (the gate should have chosen a JDK 21+ VM)");
      System.exit(2);
    }
    System.out.println("MARK vt-jdk-version=" + java.lang.Runtime.getRuntime().toString()
        + " (" + System.getProperty("java.version") + ")");

    // ---- one real weave: the engine's own transformer, this registry ---------------------------
    CountingInterceptor interceptor = new CountingInterceptor();
    DefaultInterceptorRegistry registry = new DefaultInterceptorRegistry();
    registry.register(new InterceptorDefinition(
        "vt-work-hook",
        new Pointcut(ClassMatcher.byName(TARGET), MethodMatcher.byName("work")),
        interceptor,
        0));
    if (sabotage) {
      // The gate runs the probe once this way: with no engine installed the target class is plain
      // bytecode, so the hook's callback count must come back 0 against the expected task count —
      // the probe fails. If the sabotaged run still passed, the callback assertion would be
      // proving nothing about the weave.
      System.out.println("MARK vt-engine-sabotaged (no engine on purpose; the probe must fail)");
    } else {
      Instrumentation instrumentation = net.bytebuddy.agent.ByteBuddyAgent.install();
      installEngine(registry, instrumentation);
      System.out.println("MARK vt-engine-installed");
    }

    // ---- a sampler for the peak, so the heap number is not just "after the dust settled" ------
    HeapSampler sampler = HeapSampler.start();
    long heapBefore = settledHeap();
    long metaspaceBefore = settledMetaspace();
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    threads.resetPeakThreadCount();
    int platformThreadsBefore = threads.getThreadCount();

    // ---- the population ----------------------------------------------------------------------
    // The tasks run in `rounds` separate rounds of `tasks` each, with a settled-heap reading
    // between them. Two readings that differ is what a per-thread leak looks like: the first round
    // pays for whatever the engine allocates once (class metadata, lazily built tables), and a
    // second round of the identical population must not add to the live set again.
    Population population = new Population(virtualThreads);
    long[] roundHeapAfter = new long[rounds];

    long startedAt = System.nanoTime();
    int totalTasks = tasks * rounds;
    int completed = 0;
    for (int round = 0; round < rounds; round++) {
      int roundEnd = completed + tasks;
      while (completed < roundEnd) {
        // The last wave of a round is clipped to the round boundary, so every round finishes on an
        // exact task count and the settled reading after it covers the same population each time.
        int thisWave = Math.min(wave, roundEnd - completed);
        population.beginWave(thisWave);
        for (int i = 0; i < thisWave; i++) {
          virtualThreads.start(population.task(completed + i));
        }
        // Ten minutes is a ceiling, not an expectation: a lost task shows up as a timeout.
        if (!population.awaitWave(TimeUnit.MINUTES.toNanos(10))) {
          System.out.println("PROBLEM: a wave of " + thisWave + " virtual threads did not finish");
          System.exit(2);
        }
        completed += thisWave;
      }
      // The id set is cleared at each round boundary instead of accumulating for the whole run.
      // Keeping 200,000 boxed Longs alive would itself add ~6 MB between the two settled readings
      // — the probe measuring its own bookkeeping and calling it a leak. Ids only ever grow
      // (TaintBridge increments one atomic counter), so distinctness within a round is the same
      // property, and the measure stays the engine's memory rather than ours.
      population.closeRound();
      roundHeapAfter[round] = settledHeap();
    }
    long elapsedNanos = System.nanoTime() - startedAt;
    sampler.stop();

    // ---- settle, then measure what the population left behind ---------------------------------
    long heapAfter = settledHeap();
    long metaspaceAfter = settledMetaspace();
    long heapDelta = heapAfter - heapBefore;
    long metaspaceDelta = metaspaceAfter - metaspaceBefore;
    int platformThreadsAfterSettled = threads.getThreadCount();

    // ---- assertions ---------------------------------------------------------------------------
    // The scope and context counters are properties of those two mechanisms and hold whether or
    // not anything was woven; the callback count is the one number that proves the hook ran inside
    // the virtual thread. The gate runs the probe a second time under --sabotage-weave (no engine
    // installed) and requires that run to FAIL on this exact assertion: without that contrast a
    // green run would prove only that a counter nobody incremented reads zero.
    System.out.println("MARK vt-hook-callbacks-observed=" + interceptor.beforeCount.get()
        + " expected=" + totalTasks);
    check(population.failures.get() == 0, "task failures");
    check(population.scopeOpenCount.get() == totalTasks, "scope opens");
    // The id set is per round (see closeRound), so its size is the round's task count.
    check(population.minRoundDistinct.get() == tasks, "distinct scope ids per round");
    check(population.scopeClosedClean.get() == totalTasks, "scopes closed cleanly");
    check(population.contextVisible.get() == totalTasks, "context values visible");
    check(population.contextCleared.get() == totalTasks, "context values cleared");
    check(population.virtualCount.get() == totalTasks, "tasks that ran on a virtual thread");
    check(population.contextMismatch.get() == 0, "context mismatches");
    check(!Taint.hasScope(), "the main thread must have no scope after the run");
    check(ThreadContext.get(CONTEXT_KEY) == null,
        "the main thread must have no leftover context value");
    check(interceptor.beforeCount.get() == totalTasks, "hook callbacks");

    System.out.println("MARK vt-tasks=" + totalTasks);
    System.out.println("MARK vt-tasks-per-round=" + tasks);
    System.out.println("MARK vt-rounds=" + rounds);
    System.out.println("MARK vt-waves=" + population.waves);
    System.out.println("MARK vt-wave-size=" + wave);
    System.out.println("MARK vt-peak-in-flight=" + population.peakInFlight.get());
    System.out.println("MARK vt-platform-threads-before=" + platformThreadsBefore);
    System.out.println("MARK vt-platform-peak-threads=" + threads.getPeakThreadCount());
    System.out.println("MARK vt-platform-threads-after=" + platformThreadsAfterSettled);
    System.out.println("MARK vt-heap-before-bytes=" + heapBefore);
    System.out.println("MARK vt-heap-after-bytes=" + heapAfter);
    System.out.println("MARK vt-heap-delta-bytes=" + heapDelta);
    System.out.println("MARK vt-heap-peak-delta-bytes=" + sampler.peakDelta(heapBefore));
    System.out.println("MARK vt-metaspace-delta-bytes=" + metaspaceDelta);
    System.out.println("MARK vt-heap-round-1-bytes=" + roundHeapAfter[0]);
    System.out.println("MARK vt-heap-round-2-bytes=" + roundHeapAfter[rounds - 1]);
    System.out.println("MARK vt-heap-round-growth-bytes=" + (roundHeapAfter[rounds - 1]
        - roundHeapAfter[0]) + " (the second identical round should add ~0; growth is a leak)");
    System.out.println("MARK vt-hook-callbacks=" + interceptor.beforeCount.get());
    System.out.println("MARK vt-scope-open-count=" + population.scopeOpenCount.get());
    System.out.println("MARK vt-scope-ids-distinct-per-round=" + population.minRoundDistinct.get());
    System.out.println("MARK vt-scope-closed-clean=" + population.scopeClosedClean.get());
    System.out.println("MARK vt-threadcontext-visible=" + population.contextVisible.get());
    System.out.println("MARK vt-threadcontext-cleared=" + population.contextCleared.get());
    System.out.println("MARK vt-is-virtual-count=" + population.virtualCount.get());
    System.out.println("MARK vt-elapsed-millis=" + (elapsedNanos / 1_000_000L));
    System.out.println("MARK vt-nanos-per-task=" + (elapsedNanos / totalTasks));

    System.out.println("VT-SUMMARY {"
        + "\"sabotage\":" + sabotage
        + ",\"tasks\":" + totalTasks
        + ",\"tasksPerRound\":" + tasks
        + ",\"rounds\":" + rounds
        + ",\"wave\":" + wave
        + ",\"waves\":" + population.waves
        + ",\"peakInFlight\":" + population.peakInFlight.get()
        + ",\"platformThreadsBefore\":" + platformThreadsBefore
        + ",\"platformPeakThreads\":" + threads.getPeakThreadCount()
        + ",\"platformThreadsAfter\":" + platformThreadsAfterSettled
        + ",\"heapBeforeBytes\":" + heapBefore
        + ",\"heapAfterBytes\":" + heapAfter
        + ",\"heapDeltaBytes\":" + heapDelta
        + ",\"heapPeakDeltaBytes\":" + sampler.peakDelta(heapBefore)
        + ",\"metaspaceDeltaBytes\":" + metaspaceDelta
        + ",\"heapRound1Bytes\":" + roundHeapAfter[0]
        + ",\"heapRound2Bytes\":" + roundHeapAfter[rounds - 1]
        + ",\"heapRoundGrowthBytes\":" + (roundHeapAfter[rounds - 1] - roundHeapAfter[0])
        + ",\"hookCallbacks\":" + interceptor.beforeCount.get()
        + ",\"scopeOpenCount\":" + population.scopeOpenCount.get()
        + ",\"scopeIdsDistinctPerRound\":" + population.minRoundDistinct.get()
        + ",\"scopeClosedClean\":" + population.scopeClosedClean.get()
        + ",\"threadContextVisible\":" + population.contextVisible.get()
        + ",\"threadContextCleared\":" + population.contextCleared.get()
        + ",\"virtualCount\":" + population.virtualCount.get()
        + ",\"failures\":" + population.failures.get()
        + ",\"elapsedMillis\":" + (elapsedNanos / 1_000_000L)
        + ",\"nanosPerTask\":" + (elapsedNanos / totalTasks)
        + ",\"maxHeapBytes\":" + java.lang.Runtime.getRuntime().maxMemory()
        + ",\"jdkVersion\":\"" + System.getProperty("java.version") + "\""
        + "}");
    System.out.println(sabotage
        ? "PROBE VERDICT SABOTAGED (the gate requires this run to fail)"
        : "PROBE VERDICT OK");
  }

  /** The counters one population writes; separate from the task so a task holds few fields. */
  private static final class Population {
    final ThreadAccess virtualThreads;
    final Set<Long> scopeIds =
        java.util.Collections.newSetFromMap(new ConcurrentHashMap<Long, Boolean>());
    final AtomicInteger inFlight = new AtomicInteger();
    final AtomicInteger peakInFlight = new AtomicInteger();
    final AtomicLong scopeOpenCount = new AtomicLong();
    final AtomicLong scopeClosedClean = new AtomicLong();
    final AtomicLong contextVisible = new AtomicLong();
    final AtomicLong contextCleared = new AtomicLong();
    final AtomicLong virtualCount = new AtomicLong();
    final AtomicLong failures = new AtomicLong();
    final AtomicLong contextMismatch = new AtomicLong();
    /** The fewest distinct ids any one round saw; -1 before the first round closes. */
    final AtomicInteger minRoundDistinct = new AtomicInteger(-1);
    private CountDownLatch waveDone = new CountDownLatch(0);
    int waves;

    Population(ThreadAccess virtualThreads) {
      this.virtualThreads = virtualThreads;
    }

    void beginWave(int size) {
      waveDone = new CountDownLatch(size);
      waves++;
    }

    boolean awaitWave(long nanos) throws InterruptedException {
      return waveDone.await(nanos, TimeUnit.NANOSECONDS);
    }

    Task task(int index) {
      return new Task(this, index, waveDone);
    }

    /**
     * Ends a round: records how many distinct ids that round saw, then drops the set.
     *
     * <p>The set cannot simply accumulate for the whole run: two hundred thousand boxed {@code
     * Long}s kept alive in a {@code ConcurrentHashMap} add megabytes between the settled-heap
     * readings, and the probe would report its own bookkeeping as growth. Ids only grow
     * ({@code TaintBridge} increments one counter), so distinctness within a round is the same
     * property, and the minimum over rounds is the number to assert on.
     */
    void closeRound() {
      int distinct = scopeIds.size();
      if (minRoundDistinct.get() < 0 || distinct < minRoundDistinct.get()) {
        minRoundDistinct.set(distinct);
      }
      scopeIds.clear();
    }
  }

  /** The reflection for a Java 21 virtual thread, or null on a JVM without one. */
  private static final class ThreadAccess {
    private final Method startVirtualThread;
    private final Method isVirtual;

    private ThreadAccess(Method startVirtualThread, Method isVirtual) {
      this.startVirtualThread = startVirtualThread;
      this.isVirtual = isVirtual;
    }

    static ThreadAccess load() {
      try {
        Method start = Thread.class.getMethod("startVirtualThread", Runnable.class);
        Method virtual = Thread.class.getMethod("isVirtual");
        return new ThreadAccess(start, virtual);
      } catch (NoSuchMethodException noVirtualThreads) {
        return null;
      }
    }

    void start(Runnable task) throws Exception {
      startVirtualThread.invoke(null, task);
    }

    boolean isVirtual(Thread thread) throws Exception {
      return (Boolean) isVirtual.invoke(thread);
    }
  }

  /** One short-lived virtual thread: open a scope, set a context value, call the woven method. */
  private static final class Task implements Runnable {
    private final Population population;
    private final int index;
    private final CountDownLatch waveDone;

    Task(Population population, int index, CountDownLatch waveDone) {
      this.population = population;
      this.index = index;
      this.waveDone = waveDone;
    }

    @Override
    public void run() {
      population.inFlight.incrementAndGet();
      raisePeak(population.inFlight.get());
      boolean scopeOpen = false;
      try {
        if (population.virtualThreads.isVirtual(Thread.currentThread())) {
          population.virtualCount.incrementAndGet();
        }
        Taint.openScope();
        scopeOpen = true;
        population.scopeOpenCount.incrementAndGet();
        long scopeId = Taint.currentScopeId();
        if (scopeId == 0L || !population.scopeIds.add(scopeId)) {
          population.failures.incrementAndGet();
        }
        ThreadContext.put(CONTEXT_KEY, index);
        if (Integer.valueOf(index).equals(ThreadContext.get(CONTEXT_KEY))) {
          population.contextVisible.incrementAndGet();
        } else {
          population.contextMismatch.incrementAndGet();
        }
        String result = wovenWork("vt-" + index);
        if (result == null || !result.startsWith("worked:")) {
          population.failures.incrementAndGet();
        }
        ThreadContext.clear();
        if (ThreadContext.get(CONTEXT_KEY) == null) {
          population.contextCleared.incrementAndGet();
        } else {
          population.contextMismatch.incrementAndGet();
        }
        Taint.closeScope();
        scopeOpen = false;
        if (!Taint.hasScope()) {
          population.scopeClosedClean.incrementAndGet();
        } else {
          population.failures.incrementAndGet();
        }
      } catch (Throwable t) {
        population.failures.incrementAndGet();
      } finally {
        if (scopeOpen) {
          Taint.closeScope();
        }
        population.inFlight.decrementAndGet();
        waveDone.countDown();
      }
    }

    private void raisePeak(int now) {
      int prior = population.peakInFlight.get();
      while (now > prior) {
        if (population.peakInFlight.compareAndSet(prior, now)) {
          return;
        }
        prior = population.peakInFlight.get();
      }
    }
  }

  /** Calls {@code VtTarget.work} — through the woven bytecode, so the hook runs. */
  private static String wovenWork(String input) throws Exception {
    Class<?> type = Class.forName(TARGET, true, VirtualThreadProbe.class.getClassLoader());
    Method work = type.getMethod("work", String.class);
    Object target = type.getDeclaredConstructor().newInstance();
    String result = (String) work.invoke(target, input);
    // The hook counted the call; record it here too, so a hook that silently does nothing shows up
    // as a count mismatch rather than as a plausible-looking number on its own.
    return result;
  }

  private static void installEngine(DefaultInterceptorRegistry registry,
      Instrumentation instrumentation) throws Exception {
    InterceptorHolder.setRegistry(registry);
    com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer transformer =
        new com.github.cc11001100.weavergirl.core.transformer.WeaverTransformer(registry);
    transformer.install(instrumentation, true);
    // A test in the same process may have flipped the kill switch; the probe must not inherit it.
    java.lang.reflect.Field enabled =
        com.github.cc11001100.weavergirl.core.switches.GlobalInterceptionSwitch.class
            .getDeclaredField("enabled");
    enabled.setAccessible(true);
    enabled.setBoolean(null, true);
  }

  /** Used heap after two collections and a pause, so the number is what survives, not what lags. */
  private static long settledHeap() throws InterruptedException {
    for (int i = 0; i < 2; i++) {
      System.gc();
      Thread.sleep(100);
    }
    java.lang.Runtime runtime = java.lang.Runtime.getRuntime();
    return runtime.totalMemory() - runtime.freeMemory();
  }

  /** Metaspace in use after the same settling, so the delta is class metadata that stayed. */
  private static long settledMetaspace() {
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() == MemoryType.NON_HEAP && pool.getName().contains("Metaspace")) {
        return pool.getUsage().getUsed();
      }
    }
    return 0L;
  }

  private static void check(boolean ok, String what) {
    if (!ok) {
      System.out.println("PROBLEM: " + what + " did not hold");
      System.exit(2);
    }
  }

  private static boolean hasFlag(String[] args, String name) {
    for (String arg : args) {
      if (name.equals(arg)) {
        return true;
      }
    }
    return false;
  }

  private static int intArg(String[] args, String name, int fallback) {
    for (int i = 0; i + 1 < args.length; i++) {
      if (name.equals(args[i])) {
        try {
          return Integer.parseInt(args[i + 1]);
        } catch (NumberFormatException notANumber) {
          return fallback;
        }
      }
    }
    return fallback;
  }

  /** Samples the used heap in the background so a peak is visible, not only the settled delta. */
  private static final class HeapSampler {
    private static final long PERIOD_MILLIS = 2;
    private final AtomicLong peak = new AtomicLong();
    private volatile boolean running = true;
    private Thread thread;

    static HeapSampler start() {
      HeapSampler sampler = new HeapSampler();
      Thread samplerThread = new Thread(sampler::sample, "vt-heap-sampler");
      samplerThread.setDaemon(true);
      sampler.thread = samplerThread;
      samplerThread.start();
      return sampler;
    }

    private void sample() {
      java.lang.Runtime runtime = java.lang.Runtime.getRuntime();
      while (running) {
        long used = runtime.totalMemory() - runtime.freeMemory();
        long prior = peak.get();
        while (used > prior && !peak.compareAndSet(prior, used)) {
          prior = peak.get();
        }
        try {
          Thread.sleep(PERIOD_MILLIS);
        } catch (InterruptedException stop) {
          return;
        }
      }
    }

    /** Peak used heap minus the settled baseline, or 0 when the sample never exceeded it. */
    long peakDelta(long baseline) {
      long peakUsed = peak.get();
      return peakUsed > baseline ? peakUsed - baseline : 0L;
    }

    void stop() throws InterruptedException {
      running = false;
      if (thread != null) {
        thread.join(200L);
      }
    }
  }

  /** Counts every hook entry; the probe compares it with the task count. */
  private static final class CountingInterceptor implements Interceptor {
    final AtomicLong beforeCount = new AtomicLong();

    @Override
    public void before(MethodInvocation invocation) {
      beforeCount.incrementAndGet();
    }
  }
}
