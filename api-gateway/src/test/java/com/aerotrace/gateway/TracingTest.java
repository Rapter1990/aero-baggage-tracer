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

/** Tracing is active: the gateway starts its own trace and propagates it downstream. */
class TracingTest extends GatewayTestBase {

  private static RSAKey key;

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  private static String token() {
    return TestTokens.sign(
        key, TestTokens.claims(UUID.randomUUID().toString(), List.of("AGENT")).build());
  }

  @Test
  void startsATraceAndSendsItDownstream() {
    HttpResponse<String> response = get("/api/v1/echo/ping", token());

    assertThat(json(response).get("traceparent").asString())
        .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]");
  }

  @Test
  void ignoresTheTraceContextOfTheCaller() {
    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";

    HttpResponse<String> response =
        get("/api/v1/echo/ping", token(), "traceparent", "00-" + traceId + "-00f067aa0ba902b7-00");

    // A client cannot pick the trace id or turn sampling off or on: the gateway starts its own
    // trace, and passes that one downstream.
    String downstream = json(response).get("traceparent").asString();
    assertThat(downstream).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]");
    assertThat(downstream).doesNotContain(traceId);
  }
}
