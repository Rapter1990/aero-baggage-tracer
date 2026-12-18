package com.aerotrace.notification.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.aerotrace.common.event.AccountVerificationPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.notification.delivery.DeliveryFailedException;
import com.aerotrace.notification.delivery.MockMailProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VerificationMailHandlerTest {

  private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private final MockMailProvider provider = new MockMailProvider();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final VerificationMailHandler handler = new VerificationMailHandler(provider, meters);
  private final List<MockMailProvider.Mail> sent = new ArrayList<>();

  @BeforeEach
  void listen() {
    provider.onSend(sent::add);
  }

  static String event(String type, String email, String token, Instant expiresAt) {
    return EventJson.write(
        EventEnvelope.create(
            type,
            1,
            "user-1",
            null,
            NOW,
            new AccountVerificationPayload(email, token, expiresAt),
            CLOCK));
  }

  private static String valid() {
    return event("AccountVerification", "a@example.com", "s3cret-token", NOW.plusSeconds(3600));
  }

  @Test
  @DisplayName("A verification event sends one mail with its address, token and expiry")
  void sendsOneMail() {
    handler.handle(valid());

    assertThat(sent).hasSize(1);
    assertThat(sent.getFirst().email()).isEqualTo("a@example.com");
    assertThat(sent.getFirst().token()).isEqualTo("s3cret-token");
    assertThat(sent.getFirst().expiresAt()).isEqualTo(NOW.plusSeconds(3600));
    assertThat(meters.counter("notification.verification.mail", "outcome", "sent").count())
        .isEqualTo(1);
  }

  @Test
  @DisplayName("An event that breaks the contract is poison and its message never quotes it")
  void poisonNeverQuotesTheEvent() {
    String[] bad = {
      "",
      "not json",
      event("SomethingElse", "a@example.com", "s3cret-token", NOW),
      event("AccountVerification", null, "s3cret-token", NOW),
      event("AccountVerification", "no-at-sign", "s3cret-token", NOW),
      event("AccountVerification", "a b@example.com", "s3cret-token", NOW),
      event("AccountVerification", "a@example.com", null, NOW),
      event("AccountVerification", "a@example.com", "x".repeat(600), NOW),
      event("AccountVerification", "a@example.com", "s3cret-token", null),
    };

    for (String json : bad) {
      assertThatThrownBy(() -> handler.handle(json))
          .isInstanceOf(PoisonEventException.class)
          .satisfies(
              e ->
                  assertThat(e.toString() + e.getCause())
                      .doesNotContain("a@example.com")
                      .doesNotContain("s3cret-token"));
    }
    assertThat(sent).isEmpty();
  }

  @Test
  @DisplayName("A provider failure is transient, not poison, so the consumer retries it")
  void providerFailureIsTransient() {
    provider.failNext(1);

    assertThatThrownBy(() -> handler.handle(valid()))
        .isInstanceOf(DeliveryFailedException.class)
        .isNotInstanceOf(PoisonEventException.class);

    handler.handle(valid());
    assertThat(sent).hasSize(1);
  }

  @Test
  @DisplayName("The dead-letter copy of a verification event has no address and no token")
  void deadLetterCopyHasNoPersonalData() {
    String copy = KafkaConsumerConfiguration.rawCopy(valid());

    assertThat(copy).isNotNull().contains("AccountVerification");
    assertThat(copy).doesNotContain("a@example.com").doesNotContain("s3cret-token");
  }

  @Test
  @DisplayName("Unreadable text that mentions the address or token field is not copied at all")
  void unreadableTextWithPrivateFieldsIsNotCopied() {
    assertThat(KafkaConsumerConfiguration.rawCopy("{\"email\": \"a@example.com\", oops")).isNull();
    assertThat(KafkaConsumerConfiguration.rawCopy("verificationToken=abc")).isNull();
  }

  @Test
  @DisplayName("The payload never prints its address or token")
  void payloadIsRedacted() {
    assertThat(new AccountVerificationPayload("a@example.com", "s3cret-token", NOW).toString())
        .doesNotContain("a@example.com")
        .doesNotContain("s3cret-token");
  }
}
