package com.github.cc11001100.weavergirl.api.taint;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The propagation helpers must survive a container that yields itself.
 *
 * <p>Found through the product's shutdown spill: {@code "prefix" + path} ran
 * {@code collectSources} over a JDK {@code Path}, whose single-name iteration returns the path
 * itself on every {@code next()}. The helper expanded that "one level", then recursed into the
 * same object until the application's thread stack died — a {@link StackOverflowError} caused
 * by a taint helper, in a method that had nothing to do with attacker input.
 */
class SelfYieldingIterableTest {

  @BeforeEach
  void open() {
    Taint.openScope();
  }

  @AfterEach
  void close() {
    Taint.closeScope();
  }

  @Test
  void aSingleNamePathConcatenatedWithTextDoesNotOverflow() {
    Path single = Paths.get("/orders");
    assertDoesNotThrow(
        () -> TaintPropagation.propagateRendered("GET " + single, single),
        "a path is a legal value to render; it must not recurse forever");
  }

  @Test
  void aTaintedPathStillReachesTheRenderedText() {
    Path single = Paths.get("/orders");
    Taint.tag(single, "http.uri");
    String rendered = "GET " + single;
    TaintPropagation.propagateRendered(rendered, single);
    assertEquals(1, Taint.ranges(rendered).size(), "the path's own mark is copied whole");
    assertEquals("http.uri", Taint.ranges(rendered).get(0).getSource());
  }

  @Test
  void anIterableThatReturnsItselfIsBounded() {
    assertDoesNotThrow(
        () -> TaintPropagation.propagateRendered("x" + new SelfCollection(), new SelfCollection()));
  }

  @Test
  void aDeeplyNestedIterableIsStillRead() {
    List<Object> nested =
        java.util.Arrays.<Object>asList(
            java.util.Arrays.<Object>asList(java.util.Arrays.<Object>asList("a"), "b"),
            java.util.Arrays.<Object>asList("c"));
    Taint.tag("a", "src-a");
    Taint.tag("c", "src-c");
    String joined = "a b c";
    TaintPropagation.propagateRendered(joined, nested);
    assertEquals(2, Taint.ranges(joined).size(), "leaves at a few levels deep are found");
  }

  /** An iterable whose only element is itself: the shape a JDK Path has for one name. */
  private static final class SelfCollection extends AbstractCollection<Object> {
    @Override
    public Iterator<Object> iterator() {
      return new Iterator<Object>() {
        private boolean done;

        @Override
        public boolean hasNext() {
          return !done;
        }

        @Override
        public Object next() {
          done = true;
          return SelfCollection.this;
        }
      };
    }

    @Override
    public int size() {
      return 1;
    }
  }
}
