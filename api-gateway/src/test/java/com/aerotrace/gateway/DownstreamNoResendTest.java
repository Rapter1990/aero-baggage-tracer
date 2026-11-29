package com.aerotrace.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.server.mvc.filter.BeforeFilterFunctions.uri;
import static org.springframework.cloud.gateway.server.mvc.handler.GatewayRouterFunctions.route;
import static org.springframework.cloud.gateway.server.mvc.handler.HandlerFunctions.http;

import com.aerotrace.gateway.support.BrokenDownstream;
import com.aerotrace.gateway.support.GatewayTestBase;
import com.aerotrace.gateway.support.TestTokens;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Many proxied calls change data, so the gateway must send each one exactly once and pass the
 * service's answer on to the client, also a 429, 503 or redirect.
 */
@Import(DownstreamNoResendTest.BusyRoute.class)
class DownstreamNoResendTest extends GatewayTestBase {

  private static final String PAYLOAD = "{\"bagTag\":\"0235123456\"}";
  private static final String ANSWER = "{\"from\":\"downstream\"}";
  private static final String NO_RETRY_AFTER = "none";

  /** Where the stub's redirects lead: nothing listens there. */
  private static final String GONE = BrokenDownstream.refusing() + "/moved";

  /** One entry per request the stub received: the method and the body. */
  private static final List<String> RECEIVED = new CopyOnWriteArrayList<>();

  private static final HttpServer STUB = startStub();

  /** Where the vanishing route leads; each case that uses it starts its own instance. */
  private static final AtomicReference<String> VANISHING = new AtomicReference<>();

  private static RSAKey key;

  @Value("${local.server.port}")
  private int gatewayPort;

  @TestConfiguration(proxyBeanMethods = false)
  static class BusyRoute {
    @Bean
    RouterFunction<ServerResponse> testBusyRoute() {
      return route("test-busy")
          .route(RequestPredicates.path("/api/v1/busy/**"), http())
          .before(uri("http://localhost:" + STUB.getAddress().getPort()))
          .build();
    }

    @Bean
    RouterFunction<ServerResponse> testVanishingRoute() {
      return route("test-vanishing")
          .route(RequestPredicates.path("/api/v1/vanishing/**"), http())
          .before(request -> uri(VANISHING.get()).apply(request))
          .build();
    }
  }

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  @AfterAll
  static void stopStub() {
    STUB.stop(0);
  }

  @BeforeEach
  void forgetEarlierRequests() {
    RECEIVED.clear();
  }

  static Stream<Arguments> calls() {
    List<Arguments> calls = new ArrayList<>();
    for (int status : new int[] {429, 503}) {
      for (String retryAfter : new String[] {NO_RETRY_AFTER, "1"}) {
        calls.add(Arguments.of("POST", "", status, retryAfter));
        calls.add(Arguments.of("POST", PAYLOAD, status, retryAfter));
        calls.add(Arguments.of("GET", "", status, retryAfter));
      }
    }
    return calls.stream();
  }

  @ParameterizedTest(name = "{0} body=[{1}] answered {2}, Retry-After: {3}")
  @MethodSource("calls")
  void aRefusedCallIsSentOnceAndTheAnswerPassedOn(
      String method, String body, int status, String retryAfter)
      throws IOException, InterruptedException {
    HttpResponse<String> response = call(method, "/api/v1/busy/" + status + "/" + retryAfter, body);

    assertThat(RECEIVED).containsExactly(method + " " + body);
    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(response.body()).isEqualTo(ANSWER);
    assertThat(response.headers().firstValue("Retry-After").orElse(NO_RETRY_AFTER))
        .isEqualTo(retryAfter);
  }

  /**
   * A request that arrived may have been processed. Sent again to an instance that has gone, it
   * would fail to connect and be answered 503, which tells the client it was never delivered.
   */
  @ParameterizedTest(name = "{0} to an instance that goes away is answered 502")
  @ValueSource(strings = {"GET", "PUT", "DELETE", "POST"})
  void aDeliveredCallIsNotReportedAsUndelivered(String method)
      throws IOException, InterruptedException {
    VANISHING.set(BrokenDownstream.goneAfterOneRequest(RECEIVED));

    HttpResponse<String> response = call(method, "/api/v1/vanishing/change", "");

    assertThat(response.statusCode()).isEqualTo(502);
    assertThat(response.body()).contains("BAD_GATEWAY");
    assertThat(RECEIVED).containsExactly(method);
  }

  /** A redirect is an answer too: following it would send the request again. */
  @ParameterizedTest(name = "{0} answered {1} is not followed")
  @CsvSource({"GET, 302", "POST, 303", "POST, 307", "PUT, 308"})
  void aRedirectIsPassedOnAndNotFollowed(String method, int status)
      throws IOException, InterruptedException {
    HttpResponse<String> response =
        call(method, "/api/v1/busy/" + status + "/" + NO_RETRY_AFTER, "");

    assertThat(RECEIVED).containsExactly(method + " ");
    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(response.headers().firstValue("Location")).contains(GONE);
  }

  private HttpResponse<String> call(String method, String path, String body)
      throws IOException, InterruptedException {
    String token =
        TestTokens.sign(
            key, TestTokens.claims(UUID.randomUUID().toString(), List.of("AGENT")).build());
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + gatewayPort + path))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .method(
                method,
                body.isEmpty()
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  /** Answers the status and Retry-After value named by the last two path segments. */
  private static HttpServer startStub() {
    try {
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext(
          "/",
          exchange -> {
            String body =
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            RECEIVED.add(exchange.getRequestMethod() + " " + body);
            String[] path = exchange.getRequestURI().getPath().split("/");
            String retryAfter = path[path.length - 1];
            if (!NO_RETRY_AFTER.equals(retryAfter)) {
              exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            int status = Integer.parseInt(path[path.length - 2]);
            if (status / 100 == 3) {
              exchange.getResponseHeaders().add("Location", GONE);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] answer = ANSWER.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
          });
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
