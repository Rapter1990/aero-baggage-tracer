package com.aerotrace.gateway.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Loopback addresses of downstream instances that fail below HTTP. */
public final class BrokenDownstream {

  /** Keeps unanswered connections referenced, so that they stay open. */
  private static final List<Socket> UNANSWERED = new CopyOnWriteArrayList<>();

  private BrokenDownstream() {}

  /** Nothing listens here: the port was free a moment ago, so connecting is refused. */
  public static String refusing() {
    try (ServerSocket socket = listen()) {
      return uri(socket);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Accepts the connection and never answers. */
  public static String silent() {
    return serve(UNANSWERED::add);
  }

  /** Reads the request headers, then closes the connection without answering. */
  public static String hangingUp() {
    return serve(
        connection -> {
          try (connection) {
            readHeaders(connection.getInputStream());
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  private interface Behavior {
    void handle(Socket connection);
  }

  private static String serve(Behavior behavior) {
    ServerSocket server = listen();
    Thread acceptor =
        new Thread(
            () -> {
              while (!server.isClosed()) {
                try {
                  behavior.handle(server.accept());
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              }
            });
    acceptor.setDaemon(true);
    acceptor.start();
    return uri(server);
  }

  private static void readHeaders(InputStream in) throws IOException {
    StringBuilder read = new StringBuilder();
    byte[] buffer = new byte[1024];
    int count;
    while (!read.toString().contains("\r\n\r\n") && (count = in.read(buffer)) >= 0) {
      read.append(new String(buffer, 0, count, StandardCharsets.ISO_8859_1));
    }
  }

  private static ServerSocket listen() {
    try {
      return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String uri(ServerSocket socket) {
    return "http://localhost:" + socket.getLocalPort();
  }
}
