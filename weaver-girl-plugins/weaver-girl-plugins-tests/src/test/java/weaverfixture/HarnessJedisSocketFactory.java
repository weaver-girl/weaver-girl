package weaverfixture;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisSocketFactory;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * A {@link JedisSocketFactory} that hands Jedis a socket to a loopback sink instead of a Redis
 * server.
 *
 * <p>{@code Connection.sendCommand} writes a RESP command into the socket's output stream and
 * returns; it does not wait for a reply (the reply is read by the command's own {@code getReply}
 * path). A server that accepts the connection and drains it is therefore enough to drive the
 * real {@code sendCommand} — which is what the Jedis plugin's join point sits on — without
 * requiring a Redis installation. Nothing here speaks RESP or answers anything.
 *
 * <p>Both sockets are bound to {@code 127.0.0.1} on kernel-assigned ports; see {@code
 * HarnessOkHttpLoopback} for why no fixed port or wildcard address is used.
 */
public final class HarnessJedisSocketFactory implements JedisSocketFactory, AutoCloseable {

  private final ServerSocket server;
  private final Thread drainer;
  private volatile Socket accepted;
  private volatile boolean closed;

  private HarnessJedisSocketFactory(ServerSocket server) {
    this.server = server;
    this.drainer = new Thread(this::drain, "harness-jedis-sink");
    this.drainer.setDaemon(true);
    this.drainer.start();
  }

  /** Starts the sink; the caller owns it and must close it. */
  public static HarnessJedisSocketFactory start() {
    try {
      ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
      return new HarnessJedisSocketFactory(server);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot start the Jedis sink", failure);
    }
  }

  /** The host Jedis should connect to. */
  public String getHostAddress() {
    return "127.0.0.1";
  }

  /** The port the sink listens on. */
  public int getListeningPort() {
    return server.getLocalPort();
  }

  @Override
  public Socket createSocket() {
    try {
      Socket socket = new Socket(server.getInetAddress(), server.getLocalPort());
      accepted = socket;
      return socket;
    } catch (IOException failure) {
      throw new JedisConnectionException(failure);
    }
  }

  @Override
  public void updateHostAndPort(HostAndPort hostAndPort) {
    // The sink has one address; the connection is never redirected.
  }

  @Override
  public String getDescription() {
    return "harness-jedis-sink:" + server.getLocalPort();
  }

  @Override
  public String getHost() {
    return getHostAddress();
  }

  @Override
  public void setHost(String host) {
    // Fixed loopback target.
  }

  @Override
  public int getPort() {
    return getListeningPort();
  }

  @Override
  public void setPort(int port) {
    // Fixed port assigned by the kernel.
  }

  @Override
  public int getConnectionTimeout() {
    return 2000;
  }

  @Override
  public void setConnectionTimeout(int connectionTimeout) {
    // Fixed.
  }

  @Override
  public int getSoTimeout() {
    return 2000;
  }

  @Override
  public void setSoTimeout(int soTimeout) {
    // Fixed.
  }

  /** Stops the sink and the accepted connection. Safe to call twice. */
  @Override
  public void close() {
    closed = true;
    Socket socket = accepted;
    if (socket != null) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // Closing the sink's own socket is best effort.
      }
    }
    try {
      server.close();
    } catch (IOException ignored) {
      // Closing the sink's own socket is best effort.
    }
  }

  private void drain() {
    byte[] buffer = new byte[256];
    while (!closed) {
      try (Socket socket = server.accept();
          InputStream input = socket.getInputStream();
          OutputStream output = socket.getOutputStream()) {
        while (input.read(buffer) >= 0) {
          // Discard: the sink never answers.
        }
        output.flush();
      } catch (IOException stop) {
        return;
      }
    }
  }
}
