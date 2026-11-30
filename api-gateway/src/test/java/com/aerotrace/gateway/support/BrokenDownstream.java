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

  /**
   * Takes one request, stops listening, then closes the connection without answering: a request
   * sent again finds nothing to connect to.
   */
  public static String goneAfterOneRequest(List<String> received) {
    ServerSocket server = listen();
    Thread acceptor =
        new Thread(
            () -> {
              try (Socket connection = server.accept()) {
                String request = readHeaders(connection.getInputStream());
                received.add(request.substring(0, request.indexOf(' ')));
                server.close();
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            });
    acceptor.setDaemon(true);
    acceptor.start();
    return uri(server);
  }

  /**
   * Starts to answer and then fails: writes {@code response} (a head and part of a body) exactly as
   * given, then closes the connection, or with {@code thenSilent} leaves it open and sends no more.
   */
  public static String failingMidAnswer(String response, boolean thenSilent) {
    return serve(
        connection -> {
          try {
            readHeaders(connection.getInputStream());
            connection.getOutputStream().write(response.getBytes(StandardCharsets.ISO_8859_1));
            connection.getOutputStream().flush();
            if (thenSilent) {
              UNANSWERED.add(connection);
            } else {
              connection.close();
            }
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

  private static String readHeaders(InputStream in) throws IOException {
    StringBuilder read = new StringBuilder();
    byte[] buffer = new byte[1024];
    int count;
    while (!read.toString().contains("\r\n\r\n") && (count = in.read(buffer)) >= 0) {
      read.append(new String(buffer, 0, count, StandardCharsets.ISO_8859_1));
    }
    return read.toString();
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
