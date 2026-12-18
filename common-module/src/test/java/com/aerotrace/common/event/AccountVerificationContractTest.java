package com.aerotrace.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AccountVerificationContractTest {

  private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

  @Test
  @DisplayName("The verification event survives a JSON round trip inside its envelope")
  void roundTrips() {
    AccountVerificationPayload payload =
        new AccountVerificationPayload("a@example.com", "secret-token", NOW.plusSeconds(3600));
    EventEnvelope<AccountVerificationPayload> envelope =
        EventEnvelope.create(
            "AccountVerification",
            1,
            "user-1",
            null,
            NOW,
            payload,
            Clock.fixed(NOW, java.time.ZoneOffset.UTC));

    String json = EventJson.write(envelope);
    EventEnvelope<AccountVerificationPayload> read =
        EventJson.read(json, AccountVerificationPayload.class);

    assertThat(read.payload()).isEqualTo(payload);
    assertThat(read.aggregateId()).isEqualTo("user-1");
  }

  @Test
  @DisplayName("The payload never prints the address or the token")
  void isRedacted() {
    AccountVerificationPayload payload =
        new AccountVerificationPayload("a@example.com", "secret-token", NOW);

    assertThat(payload.toString()).doesNotContain("a@example.com").doesNotContain("secret-token");
  }

  @Test
  @DisplayName("The topic is listed, versioned and named like the others")
  void topicIsListed() {
    assertThat(Topics.ALL).contains(Topics.ACCOUNT_VERIFICATION);
    assertThat(Topics.ACCOUNT_VERIFICATION).endsWith(".v1");
  }
}
