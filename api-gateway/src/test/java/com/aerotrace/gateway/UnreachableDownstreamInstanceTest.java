package com.aerotrace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.gateway.support.BrokenDownstream;
import com.aerotrace.gateway.support.GatewayTestBase;
import com.aerotrace.gateway.support.TestTokens;
import com.nimbusds.jose.jwk.RSAKey;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * An {@code lb://} route whose service has a listed instance that does not work, for example a
 * stale registry entry while the service restarts. The static discovery client stands in for the
 * registry, and each service's instance fails in its own way. A POST is used where the request
 * reaches the instance: it is the case in which a blind retry could repeat a change.
 */
class UnreachableDownstreamInstanceTest extends GatewayTestBase {

  private static RSAKey key;

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  @DynamicPropertySource
  static void staleInstances(DynamicPropertyRegistry registry) {
    registry.add("spring.cloud.discovery.enabled", () -> "true");
    registry.add("spring.http.clients.read-timeout", () -> "1s");
    instance(registry, "journey-service", BrokenDownstream.refusing());
    instance(registry, "recovery-service", BrokenDownstream.silent());
    instance(registry, "capacity-service", BrokenDownstream.hangingUp());
  }

  private static void instance(DynamicPropertyRegistry registry, String service, String uri) {
    registry.add(
        "spring.cloud.discovery.client.simple.instances." + service + "[0].uri", () -> uri);
  }

  @ParameterizedTest(name = "{0} {1} -> {2} {3}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          GET  | /api/v1/bags/AB123456 | 503 | SERVICE_UNAVAILABLE | The service is temporarily unavailable. Try again shortly.
          POST | /api/v1/scans         | 503 | SERVICE_UNAVAILABLE | The service is temporarily unavailable. Try again shortly.
          POST | /api/v1/recovery-cases | 504 | GATEWAY_TIMEOUT    | The service did not answer in time. The request may still have been processed.
          POST | /api/v1/capacity/holds | 502 | BAD_GATEWAY        | The service did not give a valid answer. The request may still have been processed.
          """)
  void aFailingInstanceIsAnsweredInTheSharedShape(
      String method, String path, int status, String code, String message) {
    String token =
        TestTokens.sign(
            key, TestTokens.claims(UUID.randomUUID().toString(), List.of("ADMIN")).build());

    HttpResponse<String> response = send(method, path, token, "X-Correlation-Id", "stale-1");

    assertThat(response.statusCode()).isEqualTo(status);
    JsonNode error = json(response);
    assertThat(error.get("code").asString()).isEqualTo(code);
    assertThat(error.get("status").asInt()).isEqualTo(status);
    assertThat(error.get("path").asString()).isEqualTo(path);
    assertThat(error.get("correlationId").asString()).isEqualTo("stale-1");
    assertThat(error.get("message").asString()).isEqualTo(message);
    // The exception's text names the instance's address; it stays in the log.
    assertThat(response.body()).doesNotContain("localhost", "127.0.0.1", "Exception");
  }
}
