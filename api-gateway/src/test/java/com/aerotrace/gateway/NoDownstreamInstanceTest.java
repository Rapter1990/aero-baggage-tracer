package com.aerotrace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.gateway.support.GatewayTestBase;
import com.aerotrace.gateway.support.TestTokens;
import com.nimbusds.jose.jwk.RSAKey;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * An {@code lb://} route whose service has no instance in the gateway's registry (for example right
 * after a restart, until the registry is fetched again) is a temporary outage, not a gateway fault.
 * The test setup disables discovery, so no service has an instance.
 */
class NoDownstreamInstanceTest extends GatewayTestBase {

  private static RSAKey key;

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  @Test
  void aRouteWithoutAnInstanceIsAnswered503InTheSharedShape() {
    String token =
        TestTokens.sign(
            key, TestTokens.claims(UUID.randomUUID().toString(), List.of("AGENT")).build());

    HttpResponse<String> response =
        get("/api/v1/bags/AB123456", token, "X-Correlation-Id", "no-instance-1");

    assertThat(response.statusCode()).isEqualTo(503);
    JsonNode error = json(response);
    assertThat(error.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(error.get("status").asInt()).isEqualTo(503);
    assertThat(error.get("path").asString()).isEqualTo("/api/v1/bags/AB123456");
    assertThat(error.get("correlationId").asString()).isEqualTo("no-instance-1");
    assertThat(error.get("message").asString())
        .isEqualTo("The service is temporarily unavailable. Try again shortly.");
    // The exception's text names the internal service; it stays in the log.
    assertThat(response.body()).doesNotContain("journey-service", "instance for");
  }
}
