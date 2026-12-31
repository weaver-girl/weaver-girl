package com.github.cc11001100.weavergirl.plugins.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.cc11001100.weavergirl.api.event.InterceptorEvent;
import com.github.cc11001100.weavergirl.plugins.grpc.GrpcPlugin;
import com.github.cc11001100.weavergirl.testkit.PluginTestHarness;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import weaverfixture.HarnessUnaryMethod;

/**
 * The gRPC plugin, exercised on both halves of its pointcut with the real gRPC classes.
 *
 * <p>The client half is {@code ClientCalls} — a class the plugin matches by exact name and whose
 * {@code blockingUnaryCall}/{@code futureUnaryCall} are static. The test calls the real
 * {@code blockingUnaryCall(ClientCall, ReqT)} overload with a hand-written {@link ClientCall} that
 * answers synchronously, so the woven static body really runs and the interceptor really publishes.
 *
 * <p>The server half is the part the plugin got wrong in prose: {@code ServerCalls.UnaryMethod} is
 * an <em>interface</em>, and the plugin selects its implementors with {@code bySuperClass}. A
 * fixture that implements the interface ({@code HarnessUnaryMethod}) is the shape the matcher has
 * to accept; a matcher "simplified" to {@code intercept(UnaryMethod)} would select nothing, and the
 * assertion below would fail on an empty event list.
 *
 * <p>The negative controls repeat both calls above a threshold they cannot reach and require no
 * {@code slow-grpc}.
 */
class GrpcPluginEndToEndTest extends HarnessSupport {

  private static final String CLIENT_CALLS = "io.grpc.stub.ClientCalls";

  @Test
  void aBlockingUnaryCallPublishesSlowGrpc() throws Exception {
    try (PluginTestHarness harness =
        harness().config("grpc", "slowThreshold", "0").install(new GrpcPlugin())) {
      assertTrue(harness.isActive("grpc"), "ClientCalls must activate the plugin");
      harness.weave(Class.forName(CLIENT_CALLS));

      String response = ClientCalls.blockingUnaryCall(new AnsweringClientCall(), "request");
      assertEquals("response:request", response);

      InterceptorEvent call = eventOfMethod("grpc", "slow-grpc", "blockingUnaryCall");
      assertNotNull(call, "a real blockingUnaryCall must publish slow-grpc\n" + record());
      assertEquals("ClientCalls", call.getClassName());
    }
  }

  @Test
  void aUnaryMethodInvocationPublishesSlowGrpc() throws Exception {
    try (PluginTestHarness harness =
        harness().config("grpc", "slowThreshold", "0").install(new GrpcPlugin())) {
      harness.weave(HarnessUnaryMethod.class);

      RecordingObserver observer = new RecordingObserver();
      new HarnessUnaryMethod().invoke("req", observer);
      assertEquals("req", observer.lastValue);

      InterceptorEvent call = eventOfMethod("grpc", "slow-grpc", "invoke");
      assertNotNull(call, "a real UnaryMethod.invoke must publish slow-grpc\n" + record());
      assertEquals("HarnessUnaryMethod", call.getClassName());
    }
  }

  @Test
  void aCallBelowTheThresholdPublishesNothing() throws Exception {
    try (PluginTestHarness harness =
        harness().config("grpc", "slowThreshold", "100000").install(new GrpcPlugin())) {
      harness.weave(Class.forName(CLIENT_CALLS), HarnessUnaryMethod.class);

      assertEquals(
          "response:request", ClientCalls.blockingUnaryCall(new AnsweringClientCall(), "request"));
      new HarnessUnaryMethod().invoke("req", new RecordingObserver());

      assertNull(
          event("grpc", "slow-grpc"),
          "a call under the threshold must not publish slow-grpc\n" + record());
    }
  }

  /**
   * A {@link ClientCall} that answers the unary request synchronously.
   *
   * <p>It is the object the real {@code ClientCalls} body drives, so the test does not assume
   * {@code Channel}/{@code MethodDescriptor} wiring beyond the one overload the plugin intercepts.
   */
  private static final class AnsweringClientCall extends ClientCall<String, String> {

    private Listener<String> listener;

    @Override
    public void start(Listener<String> responseListener, Metadata headers) {
      this.listener = responseListener;
    }

    @Override
    public void request(int count) {
      // blockingUnaryCall asks for the single response here; there is nothing to buffer.
    }

    @Override
    public void cancel(String message, Throwable cause) {
      // Nothing outstanding to cancel: the answer is delivered inside halfClose().
    }

    @Override
    public void sendMessage(String message) {
      // Deliberately discarded: the response is fixed, so the assertion is about the call path.
    }

    @Override
    public void halfClose() {
      listener.onMessage("response:request");
      listener.onClose(Status.OK, new Metadata());
    }
  }

  /** Collects the one value a unary observer receives. */
  private static final class RecordingObserver implements StreamObserver<String> {

    private String lastValue;

    @Override
    public void onNext(String value) {
      lastValue = value;
    }

    @Override
    public void onError(Throwable thrown) {
      throw new IllegalStateException("the fixture must not fail", thrown);
    }

    @Override
    public void onCompleted() {
      // The fixture completes right after onNext; nothing to record.
    }
  }
}
