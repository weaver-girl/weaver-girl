package com.github.cc11001100.weavergirl.api.util;

import java.lang.StackWalker.StackFrame;

/**
 * The Java 9 capture backend: an early-terminated {@code StackWalker} walk instead of a full {@code
 * Throwable} trace. Compiled for Java 9 and shipped under {@code META-INF/versions/9}, so a Java 8
 * runtime never loads it and {@link ThreadStacks} keeps its {@code Throwable} implementation.
 *
 * <p>Why it is worth a whole extra class: {@code Throwable} always walks to the bottom of the stack
 * before the caller can look at the first frame, and a product asks for the caller on the hot path
 * (every finding, every intercepted call a hook inspects). Measured on Corretto 21, ns per read at
 * real stack depth (a chain of distinct classes, so the JIT cannot fold it; forked JMH):
 *
 * <pre>
 *   depth   new Throwable()   capture(5)   firstExternal
 *     8         ~4750            ~1900         ~1390
 *   200        ~28200            ~2050         ~1430
 *   600        ~79300            ~1930         ~1490
 * </pre>
 *
 * <p>A full walk is <em>not</em> this class's job: measured at every depth it is 1.8–2× slower than
 * a {@code Throwable}, because it builds each frame through a stream. {@code ThreadStacks} therefore
 * routes full reads to the {@code Throwable} and only bounded reads here.
 *
 * <p>The bound does not make a walk free — entering the walker costs ~650–700 ns before a single
 * frame is read, and that floor applies to every variant. What the bound buys is that the floor
 * stays a floor: {@code Throwable} grows linearly with depth, a bounded walk grows only by the
 * frames it actually visits. At 600 frames the bounded walk is ~16–30x cheaper; on a shallow stack
 * the {@code Throwable} is competitive, which is why a ten-frame stack needs no help.
 *
 * <p>{@code limit} is the lever. A previous note recorded "early termination buys nothing" from a
 * {@code skip(5).limit(5)} run over a shallow stack; that measured the walker's setup, not the
 * walk. A plain {@code limit} before any {@code map} bounds the frames read, and the cost stops
 * tracking depth — with one caveat this class cannot fix by itself: a search whose answer is at
 * the bottom of the stack still visits every frame. {@code ThreadStacks}' default budget caps that.
 *
 * <p><b>Frame alignment.</b> A {@code Throwable} does not record the frame that constructs it, and
 * the walker's first recorded frame is the method that called {@link StackWalker#walk} — this class.
 * Without a correction the Java 9 path would present one extra frame at the head, so {@code
 * ThreadStacks} would read a different frame 0 than the Java 8 path (and the caller search would
 * answer with this class). Every walk here therefore skips exactly one frame, which makes the two
 * runtimes hand {@code ThreadStacks} the same sequence: frame 0 is the {@code ThreadStacks} entry
 * point, frame 1 its caller.
 *
 * <p>The skip rules themselves stay in {@link ThreadStacks} — this class only says <em>how</em> to
 * walk, never <em>which</em> frames count, so the two runtimes cannot drift on what "the
 * application's frame" means.
 */
final class ThreadStacksWalkerStrategy implements ThreadStacks.CaptureStrategy {

  /**
   * One walker per strategy instance. {@code RETAIN_CLASS_REFERENCE} is not requested: every
   * answer here is a {@code StackTraceElement}, and retaining class references is what lets the
   * walker pin class loaders a product may be trying to unload.
   */
  private static final StackWalker WALKER = StackWalker.getInstance();

  /**
   * The frames to skip so the first record is the {@code ThreadStacks} entry point.
   *
   * <p>A {@code Throwable} omits the frame that constructs it, so {@code capture()}'s own array
   * starts at {@code capture} itself. A walker's first record is the method that called {@code
   * walk} — this strategy's {@code capture}, not {@code ThreadStacks.capture}. Skipping that one
   * strategy frame puts the walker's frame 0 at {@code ThreadStacks.capture}, the same place a
   * Throwable puts it; the two runtimes then hand back the identical sequence.
   */
  private static final int OWN_FRAMES = 1;

  @Override
  public StackTraceElement[] capture(int maxDepth) {
    // The skip happens first so a positive maxDepth means "maxDepth frames counted from the
    // ThreadStacks entry point" on both runtimes, not "maxDepth minus the strategy frame".
    long limit = maxDepth > 0 ? maxDepth : Long.MAX_VALUE;
    return WALKER.walk(
        stream ->
            stream
                .skip(OWN_FRAMES)
                .limit(limit)
                .map(StackFrame::toStackTraceElement)
                .toArray(StackTraceElement[]::new));
  }

  @Override
  public int depth() {
    return Math.toIntExact(WALKER.walk(stream -> stream.skip(OWN_FRAMES).count()));
  }

  @Override
  public StackTraceElement firstMatching(ThreadStacks.FrameFilter filter, int budget) {
    long limit = budget > 0 ? budget : Long.MAX_VALUE;
    return WALKER.walk(
        stream ->
            stream
                .skip(OWN_FRAMES)
                .limit(limit)
                // The filter reads the frame's names, so a skipped frame costs no element.
                .filter(frame -> filter.accept(frame.getClassName(), frame.getMethodName()))
                .findFirst()
                .map(StackFrame::toStackTraceElement)
                .orElse(null));
  }

  @Override
  public StackTraceElement firstExternal(String targetClassName, int budget) {
    long limit = budget > 0 ? budget : Long.MAX_VALUE;
    return WALKER.walk(
        stream ->
            stream
                .skip(OWN_FRAMES)
                .limit(limit)
                // The filter runs before the element is built: a frame that is skipped never costs
                // a StackTraceElement allocation, which is half the work on the deep stacks this
                // exists for. The class name is read ONCE per frame into a local: a prior version
                // called frame.getClassName() twice per frame (the target comparison and the skip
                // rule), and each call resolves the class name against the frame's declaring
                // class — not free.
                .filter(
                    frame -> {
                      String className = frame.getClassName();
                      return (targetClassName == null || !targetClassName.equals(className))
                          && !ThreadStacks.isInfrastructure(className);
                    })
                .findFirst()
                .map(StackFrame::toStackTraceElement)
                .orElse(null));
  }
}
