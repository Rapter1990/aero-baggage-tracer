package com.aerotrace.identity.verification;

import com.aerotrace.common.event.AccountVerificationPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.common.event.Topics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes {@link Topics#ACCOUNT_VERIFICATION} for the notification-service. The publish runs on
 * its own thread, so the registration answers in the same time whether or not a mail is sent, and a
 * slow or missing broker cannot hold a request. Nothing about the address or the token is logged; a
 * failure is only counted.
 */
@Component
@ConditionalOnProperty(
    name = "aerotrace.identity.verification.kafka-enabled",
    havingValue = "true",
    matchIfMissing = true)
class KafkaVerificationMailer implements VerificationMailer, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(KafkaVerificationMailer.class);
  static final String EVENT_TYPE = "AccountVerification";
  static final int SCHEMA_VERSION = 1;
  static final String METRIC = "identity.verification.mail";

  private final KafkaTemplate<String, String> kafka;
  private final Clock clock;
  private final MeterRegistry meters;
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "verification-mailer");
            thread.setDaemon(true);
            return thread;
          });

  KafkaVerificationMailer(KafkaTemplate<String, String> kafka, Clock clock, MeterRegistry meters) {
    this.kafka = kafka;
    this.clock = clock;
    this.meters = meters;
  }

  @Override
  public void send(UUID userId, String email, String token, Instant expiresAt) {
    String json =
        EventJson.write(
            EventEnvelope.create(
                EVENT_TYPE,
                SCHEMA_VERSION,
                userId.toString(),
                null,
                Instant.now(clock),
                new AccountVerificationPayload(email, token, expiresAt),
                clock));
    try {
      executor.execute(() -> publish(userId.toString(), json));
    } catch (RuntimeException rejected) {
      count("failed");
    }
  }

  private void publish(String key, String json) {
    try {
      kafka
          .send(Topics.ACCOUNT_VERIFICATION, key, json)
          .get(5, java.util.concurrent.TimeUnit.SECONDS);
      count("published");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      count("failed");
    } catch (Exception e) {
      // The class only: the message of a Kafka error can carry the record.
      LOG.warn("A verification mail could not be handed over ({})", e.getClass().getSimpleName());
      count("failed");
    }
  }

  private void count(String outcome) {
    meters.counter(METRIC, "outcome", outcome).increment();
  }

  @Override
  public void close() {
    executor.shutdown();
  }
}
