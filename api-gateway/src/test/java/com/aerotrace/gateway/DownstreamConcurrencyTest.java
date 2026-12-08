package com.aerotrace.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.gateway.support.GatewayTestBase;
import com.aerotrace.gateway.support.TestTokens;
import com.nimbusds.jose.jwk.RSAKey;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Calls to one downstream service run side by side. The HTTP client's own default, 5 connections to
 * a service, makes further calls queue in the gateway and caps its throughput
 * (docs/performance.md).
 */
class DownstreamConcurrencyTest extends GatewayTestBase {

  private static final int CALLS = 20;

  private static RSAKey key;

  @BeforeAll
  static void publishKey() {
    key = TestTokens.trusted();
  }

  @Test
  void slowCallsToOneServiceDoNotQueueBehindEachOther() {
    long start = System.nanoTime();

    List<Integer> statuses;
    try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      List<CompletableFuture<Integer>> answers =
          IntStream.range(0, CALLS)
              .mapToObj(
                  call -> CompletableFuture.supplyAsync(() -> slowCall().statusCode(), callers))
              .toList();
      statuses = answers.stream().map(CompletableFuture::join).toList();
    }
    Duration took = Duration.ofNanos(System.nanoTime() - start);

    assertThat(statuses).hasSize(CALLS).containsOnly(200);
    // The stub takes 3 seconds a call: side by side that is about 3 s, 5 at a time 12 s.
    assertThat(took).isLessThan(Duration.ofSeconds(8));
  }

  private HttpResponse<String> slowCall() {
    String token =
        TestTokens.sign(
            key, TestTokens.claims(UUID.randomUUID().toString(), List.of("AGENT")).build());
    return get("/api/v1/slow/report", token);
  }
}
