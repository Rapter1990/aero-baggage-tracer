package com.aerotrace.identity.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aerotrace.common.event.AccountVerificationPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.common.event.Topics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

class KafkaVerificationMailerTest {

  private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  @SuppressWarnings("unchecked")
  private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final KafkaVerificationMailer mailer = new KafkaVerificationMailer(kafka, CLOCK, meters);

  private double count(String outcome) {
    return meters.counter(KafkaVerificationMailer.METRIC, "outcome", outcome).count();
  }

  @Test
  void publishesTheEnvelopeKeyedByTheUserOffTheCallingThread() {
    UUID user = UUID.randomUUID();
    when(kafka.send(any(String.class), any(String.class), any(String.class)))
        .thenReturn(CompletableFuture.completedFuture(null));

    mailer.send(user, "a@example.com", "s3cret", NOW.plusSeconds(60));

    ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(count("published")).isEqualTo(1));
    verify(kafka).send(eq(Topics.ACCOUNT_VERIFICATION), eq(user.toString()), json.capture());
    EventEnvelope<AccountVerificationPayload> event =
        EventJson.read(json.getValue(), AccountVerificationPayload.class);
    assertThat(event.eventType()).isEqualTo("AccountVerification");
    assertThat(event.payload())
        .isEqualTo(new AccountVerificationPayload("a@example.com", "s3cret", NOW.plusSeconds(60)));
  }

  @Test
  void aBrokerFailureIsCountedAndNeverThrownOrLogged() {
    CompletableFuture<org.springframework.kafka.support.SendResult<String, String>> failed =
        new CompletableFuture<>();
    failed.completeExceptionally(new IllegalStateException("record with a@example.com s3cret"));
    when(kafka.send(any(String.class), any(String.class), any(String.class))).thenReturn(failed);

    mailer.send(UUID.randomUUID(), "a@example.com", "s3cret", NOW);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(count("failed")).isEqualTo(1));
    assertThat(count("published")).isZero();
  }

  @Test
  void aRejectedHandOverIsCountedAndNeverThrown() {
    mailer.close();

    mailer.send(UUID.randomUUID(), "a@example.com", "s3cret", NOW);

    assertThat(count("failed")).isEqualTo(1);
  }
}
