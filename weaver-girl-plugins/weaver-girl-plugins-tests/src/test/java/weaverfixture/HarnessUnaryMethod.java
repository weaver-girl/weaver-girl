package weaverfixture;

import io.grpc.stub.ServerCalls.UnaryMethod;
import io.grpc.stub.StreamObserver;

/**
 * A server-side gRPC unary handler an application would really write.
 *
 * <p>{@code io.grpc.stub.ServerCalls.UnaryMethod} is an interface, and the plugin selects its
 * implementors with {@code bySuperClass}. A fixture that implements the interface is exactly the
 * shape the matcher has to accept — a class named here in the test source, not one of the
 * {@code ServerCalls} adapters generated at run time — so the weave is decided on a class the test
 * can name.
 *
 * <p>Lives outside {@code com.github.cc11001100.weavergirl.*} on purpose: the default
 * {@code ignoreAgentClasses} filter excludes that namespace, so a fixture there would never be
 * woven.
 */
public class HarnessUnaryMethod implements UnaryMethod<String, String> {

  /** Set by the method body, so a test can prove the original body really ran. */
  public static volatile String lastRequest;

  @Override
  public void invoke(String request, StreamObserver<String> observer) {
    lastRequest = request;
    observer.onNext(request);
    observer.onCompleted();
  }
}
