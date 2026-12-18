package com.aerotrace.notification.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.aerotrace.common.event.DeadLetterPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.common.event.Topics;
import com.aerotrace.notification.base.AbstractNotificationTest;
import com.aerotrace.notification.base.KafkaFixture;
import com.aerotrace.notification.delivery.MockMailProvider;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The verification mail consumer against a real Kafka: an event becomes one mail, a failing
 * provider is retried, and a bad event is dead-lettered without its address and token.
 */
@SpringBootTest
class VerificationMailKafkaTest extends AbstractNotificationTest {

  private static final String GROUP = "notification-verification-test-" + UUID.randomUUID();

  private static KafkaFixture kafka;

  private static synchronized KafkaFixture kafka() {
    if (kafka == null) {
      kafka = KafkaFixture.shared();
    }
    return kafka;
  }

  @DynamicPropertySource
  static void kafkaProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.kafka.bootstrap-servers", () -> kafka().bootstrapServers());
    registry.add("aerotrace.notification.consumers.enabled", () -> "true");
    registry.add("spring.kafka.consumer.group-id", () -> GROUP);
    registry.add("spring.kafka.consumer.auto-offset-reset", () -> "earliest");
    registry.add("spring.kafka.producer.properties.max.block.ms", () -> "10000");
    registry.add("spring.kafka.producer.properties.request.timeout.ms", () -> "10000");
    registry.add("spring.kafka.producer.properties.delivery.timeout.ms", () -> "20000");
  }

  @Autowired MockMailProvider provider;

  private final List<MockMailProvider.Mail> sent = new CopyOnWriteArrayList<>();

  @BeforeEach
  void listen() {
    provider.reset();
    sent.clear();
    provider.onSend(sent::add);
  }

  private static String event(String eventId, String email, String token) {
    return EventJson.write(
        new EventEnvelope<>(
            eventId,
            "AccountVerification",
            1,
            "user-1",
            Instant.now(),
            Instant.now(),
            null,
            new com.aerotrace.common.event.AccountVerificationPayload(
                email, token, Instant.now().plusSeconds(3600))));
  }

  @Test
  @DisplayName("A verification event on the topic is mailed once")
  void eventIsMailed() throws Exception {
    String email = "kafka-" + UUID.randomUUID() + "@example.com";
    String eventId = UUID.randomUUID().toString();

    kafka().publish(Topics.ACCOUNT_VERIFICATION, "user-1", event(eventId, email, "tok-" + eventId));

    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(sent)
                    .anySatisfy(
                        mail -> {
                          assertThat(mail.email()).isEqualTo(email);
                          assertThat(mail.token()).isEqualTo("tok-" + eventId);
                        }));
  }

  @Test
  @DisplayName("A mail that fails to send is retried until the provider accepts it")
  void failingProviderIsRetried() throws Exception {
    String email = "retry-" + UUID.randomUUID() + "@example.com";
    String eventId = UUID.randomUUID().toString();
    provider.failNext(2);

    kafka().publish(Topics.ACCOUNT_VERIFICATION, "user-2", event(eventId, email, "tok-" + eventId));

    await()
        .atMost(Duration.ofSeconds(90))
        .untilAsserted(() -> assertThat(sent).anyMatch(mail -> mail.email().equals(email)));
  }

  @Test
  @DisplayName("A bad event is dead-lettered at once, with no address and no token in the copy")
  void badEventIsDeadLetteredWithoutPrivateData() throws Exception {
    String eventId = UUID.randomUUID().toString();
    // No token: poison.
    String json = event(eventId, "poison-" + eventId + "@example.com", null);

    kafka().publish(Topics.ACCOUNT_VERIFICATION, "user-3", json);

    List<ConsumerRecord<String, String>> dead =
        kafka()
            .readByKey(
                Topics.DEAD_LETTER, eventId, 1, Duration.ofSeconds(3), Duration.ofSeconds(60));
    assertThat(dead).hasSize(1);
    EventEnvelope<DeadLetterPayload> envelope =
        EventJson.read(dead.getFirst().value(), DeadLetterPayload.class);
    assertThat(envelope.payload().originalTopic()).isEqualTo(Topics.ACCOUNT_VERIFICATION);
    assertThat(envelope.payload().attempts()).isEqualTo(1);
    assertThat(dead.getFirst().value()).doesNotContain("poison-" + eventId + "@example.com");
    assertThat(sent).noneMatch(mail -> mail.email().startsWith("poison-"));
  }
}
