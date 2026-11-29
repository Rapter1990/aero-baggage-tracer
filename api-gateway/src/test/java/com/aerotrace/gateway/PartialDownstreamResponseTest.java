package com.aerotrace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.gateway.support.BrokenDownstream;
import com.aerotrace.gateway.support.GatewayTestBase;
import com.aerotrace.gateway.support.TestTokens;
import com.nimbusds.jose.jwk.RSAKey;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * A service that starts to answer and then fails. While the gateway has sent nothing yet, it can
 * still answer for the service, with a 502 or 504 of its own. Once part of the service's answer is
 * on its way to the client, the only honest thing left is to break the connection: the client must
 * not be able to take what it got for the whole answer.
 */
class PartialDownstreamResponseTest extends GatewayTestBase {

  /** More than the servlet container buffers, so the gateway has to start sending. */
  private static final int SENT = 40_000;

  private static final String PART = "x".repeat(SENT);

  private static final String SHORT_HEAD =
      "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 500\r\n"
          + "X-Downstream-Only: from-the-service\r\n\r\n";

  private static final String CHUNKED =
      "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n"
          + Integer.toHexString(SENT)
          + "\r\n"
          + PART
          + "\r\n";

  private static final String WITH_LENGTH =
      "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100000\r\n\r\n" + PART;

  private static RSAKey key;

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  @DynamicPropertySource
  static void failingInstances(DynamicPropertyRegistry registry) {
    registry.add("spring.cloud.discovery.enabled", () -> "true");
    registry.add("spring.http.clients.read-timeout", () -> "1s");
    // Nothing reaches the client: the head and a few bytes of a short body.
    instance(
        registry,
        "journey-service",
        BrokenDownstream.failingMidAnswer(SHORT_HEAD + "{\"a\":", true));
    instance(
        registry,
        "recovery-service",
        BrokenDownstream.failingMidAnswer(SHORT_HEAD + "{\"a\":", false));
    // Part of the answer reaches the client.
    instance(registry, "capacity-service", BrokenDownstream.failingMidAnswer(CHUNKED, false));
    instance(registry, "search-service", BrokenDownstream.failingMidAnswer(CHUNKED, true));
    instance(
        registry, "notification-service", BrokenDownstream.failingMidAnswer(WITH_LENGTH, false));
    instance(
        registry, "identity-service", BrokenDownstream.failingMidAnswer(cutShortGzip(), false));
  }

  /**
   * A complete HTTP response whose gzip content is cut short. The gateway's HTTP client unpacks it
   * and fails with an {@link java.io.EOFException}, which Spring would otherwise take for a client
   * that went away, and so end the response properly.
   */
  private static String cutShortGzip() {
    byte[] plain = new byte[80_000];
    new Random(1).nextBytes(plain); // does not compress, so what is left stays large
    ByteArrayOutputStream packed = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
      gzip.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    String part = new String(packed.toByteArray(), 0, SENT, StandardCharsets.ISO_8859_1);
    return "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\n"
        + "Transfer-Encoding: chunked\r\n\r\n"
        + Integer.toHexString(SENT)
        + "\r\n"
        + part
        + "\r\n0\r\n\r\n";
  }

  private static void instance(DynamicPropertyRegistry registry, String service, String uri) {
    registry.add(
        "spring.cloud.discovery.client.simple.instances." + service + "[0].uri", () -> uri);
  }

  private static String adminToken() {
    return TestTokens.sign(
        key, TestTokens.claims(UUID.randomUUID().toString(), List.of("ADMIN")).build());
  }

  @ParameterizedTest(name = "{0} -> {1} {2}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          /api/v1/bags/AB123456  | 504 | GATEWAY_TIMEOUT
          /api/v1/recovery-cases | 502 | BAD_GATEWAY
          """)
  void aFailureBeforeAnythingIsSentIsAnsweredByTheGateway(String path, int status, String code) {
    HttpResponse<String> response =
        send("GET", path, adminToken(), "X-Correlation-Id", "partial-1");

    assertThat(response.statusCode()).isEqualTo(status);
    JsonNode error = json(response);
    assertThat(error.get("code").asString()).isEqualTo(code);
    assertThat(error.get("path").asString()).isEqualTo(path);
    assertThat(error.get("correlationId").asString()).isEqualTo("partial-1");
    assertThat(error.get("message").asString()).endsWith("may still have been processed.");
    // Nothing of the unfinished answer is left over, above all not its length.
    assertThat(response.headers().firstValue("X-Downstream-Only")).isEmpty();
    response
        .headers()
        .firstValueAsLong("Content-Length")
        .ifPresent(
            length ->
                assertThat(length)
                    .isEqualTo(response.body().getBytes(StandardCharsets.UTF_8).length));
    assertThat(response.headers().allValues("X-Correlation-Id")).containsExactly("partial-1");
    assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "/api/v1/capacity/holds",
    "/api/v1/search/bags",
    "/api/v1/notifications/mine",
    "/service-docs/capacity-service",
    "/service-docs/search-service",
    "/service-docs/notification-service",
  })
  void aFailureAfterTheAnswerStartedBreaksTheConnection(String path) throws IOException {
    RawAnswer answer =
        readUntilClosed(path, path.startsWith("/service-docs/") ? null : adminToken());

    assertThat(answer.text()).startsWith("HTTP/1.1 200").contains("xxxxxxxx");
    assertThat(answer.closedByGateway()).as("the gateway closed the connection").isTrue();
    // Exactly what the service sent: nothing of the gateway's or the container's is added.
    assertThat(answer.content()).matches("x+").hasSizeLessThanOrEqualTo(SENT);
    assertUnfinished(answer);
  }

  @Test
  @DisplayName("a failure Spring reads as a client that left still breaks the connection")
  void aCutShortCompressedAnswerBreaksTheConnection() throws IOException {
    RawAnswer answer = readUntilClosed("/service-docs/identity-service", null);

    assertThat(answer.text()).startsWith("HTTP/1.1 200");
    assertThat(answer.closedByGateway()).as("the gateway closed the connection").isTrue();
    assertThat(answer.text()).doesNotContain("\"status\":", "\"timestamp\":");
    assertUnfinished(answer);
  }

  private static void assertUnfinished(RawAnswer answer) {
    if (answer.chunked()) {
      assertThat(answer.text()).as("no final chunk").doesNotEndWith("\r\n0\r\n\r\n");
    } else {
      assertThat(answer.content().length()).as("shorter than announced").isLessThan(100_000);
    }
  }

  private record RawAnswer(String text, boolean closedByGateway) {

    boolean chunked() {
      return text.substring(0, text.indexOf("\r\n\r\n"))
          .toLowerCase()
          .contains("transfer-encoding: chunked");
    }

    /** The body without the chunk framing, as far as it arrived. */
    String content() {
      String body = text.substring(text.indexOf("\r\n\r\n") + 4);
      if (!chunked()) {
        return body;
      }
      StringBuilder content = new StringBuilder();
      int at = 0;
      while (body.indexOf("\r\n", at) >= 0) {
        int end = body.indexOf("\r\n", at);
        int size = Integer.parseInt(body.substring(at, end), 16);
        if (size == 0) {
          break;
        }
        int from = end + 2;
        content.append(body, from, Math.min(from + size, body.length()));
        at = Math.min(from + size + 2, body.length());
      }
      return content.toString();
    }
  }

  /** The bytes on a kept-alive connection, until the gateway closes it or goes quiet. */
  private RawAnswer readUntilClosed(String path, String token) throws IOException {
    try (Socket socket = new Socket("localhost", gatewayPort())) {
      socket.setSoTimeout(8_000);
      String authorization = token == null ? "" : "Authorization: Bearer " + token + "\r\n";
      socket
          .getOutputStream()
          .write(
              ("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n" + authorization + "\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      ByteArrayOutputStream received = new ByteArrayOutputStream();
      boolean closed = true;
      try {
        InputStream in = socket.getInputStream();
        in.transferTo(received);
      } catch (SocketTimeoutException stillOpen) {
        closed = false;
      } catch (SocketException reset) {
        // A reset is a broken connection too.
      }
      return new RawAnswer(received.toString(StandardCharsets.ISO_8859_1), closed);
    }
  }
}
