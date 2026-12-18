package com.aerotrace.journey.outbox;

import com.aerotrace.journey.config.JourneyProperties;
import com.aerotrace.journey.constant.MetricNames;
import com.aerotrace.journey.model.entity.OutboxEventEntity;
import com.aerotrace.journey.repository.OutboxEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes the events in the outbox to Kafka, at least once. A batch is claimed with row locks
 * that other replicas skip, so replicas share the work and never publish the same row at the same
 * time. A row is marked published only after the broker has acknowledged it; if the process dies in
 * between, the row is published again, and consumers dedupe on the event id.
 */
@Component
public class OutboxRelay {

  private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
  private static final long SEND_TIMEOUT_SECONDS = 5;

  private final OutboxEventRepository outbox;
  private final KafkaTemplate<String, String> kafka;
  private final JourneyProperties properties;
  private final Clock clock;
  private final MeterRegistry meters;
  private final ObservationRegistry observations;
  private final Timer publishDelay;
  private final TransactionTemplate transaction;
  private final TraceContextCarrier trace;

  public OutboxRelay(
      OutboxEventRepository outbox,
      KafkaTemplate<String, String> kafka,
      JourneyProperties properties,
      Clock clock,
      MeterRegistry meters,
      ObservationRegistry observations,
      PlatformTransactionManager transactionManager,
      TraceContextCarrier trace) {
    this.trace = trace;
    this.transaction = new TransactionTemplate(transactionManager);
    this.outbox = outbox;
    this.kafka = kafka;
    this.properties = properties;
    this.clock = clock;
    this.meters = meters;
    this.observations = observations;
    this.publishDelay =
        Timer.builder(MetricNames.OUTBOX_PUBLISH_DELAY)
            .description("Time from storing an event to the broker acknowledging it")
            .publishPercentileHistogram()
            // Beyond the 30 s default, so a long Kafka outage still shows its real delay.
            .maximumExpectedValue(Duration.ofMinutes(10))
            .register(meters);
  }

  // The first run waits one delay too. With no initial delay it starts at once, so even a test
  // that turns the relay off (relay-delay: 1h) had one run at startup that raced its own
  // publishPending() calls.
  @Scheduled(
      initialDelayString = "${aerotrace.journey.outbox.relay-delay:1s}",
      fixedDelayString = "${aerotrace.journey.outbox.relay-delay:1s}")
  public void relay() {
    try {
      publishPending();
    } catch (RuntimeException e) {
      // The next run tries again; the rows are still unpublished.
      LOG.warn("Outbox relay run failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Publishes one batch in order, in one transaction, and returns how many events were sent. */
  public int publishPending() {
    Integer sent = transaction.execute(status -> sendBatch());
    return sent == null ? 0 : sent;
  }

  private int sendBatch() {
    if (!outbox.tryLockRelay(OutboxEventRepository.RELAY_LOCK)) {
      // Another replica is relaying; it keeps the order, this run has nothing to do.
      return 0;
    }
    List<OutboxEventEntity> batch = outbox.claimPending(properties.outbox().batchSize());
    if (batch.isEmpty()) {
      return 0;
    }
    // One span (and timer) per run that has work, so idle runs do not fill the traces.
    Observation run = Observation.createNotStarted(MetricNames.OUTBOX_RELAY, observations).start();
    try (Observation.Scope scope = run.openScope()) {
      int sent = send(batch);
      run.highCardinalityKeyValue("outbox.events.claimed", String.valueOf(batch.size()));
      run.highCardinalityKeyValue("outbox.events.sent", String.valueOf(sent));
      return sent;
    } catch (RuntimeException e) {
      run.error(e);
      throw e;
    } finally {
      run.stop();
    }
  }

  private int send(List<OutboxEventEntity> batch) {
    int sent = 0;
    for (OutboxEventEntity row : batch) {
      try {
        sendOne(row);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        row.recordFailure();
        break;
      } catch (Exception e) {
        if (refusedForGood(e)) {
          // Set aside, so one bad event cannot block every event behind it.
          row.park(Instant.now(clock));
          meters.counter(MetricNames.OUTBOX_PARKED).increment();
          LOG.error("An outbox event was refused by the broker and set aside: {}", rootName(e));
          continue;
        }
        // Stop at the first failure: later events of the same bag must not overtake this one.
        row.recordFailure();
        meters.counter(MetricNames.OUTBOX_FAILED).increment();
        LOG.warn("Could not publish an outbox event: {}", rootName(e));
        break;
      }
      Instant now = Instant.now(clock);
      row.markPublished(now);
      publishDelay.record(Duration.between(row.getCreatedAt(), now));
      meters.counter(MetricNames.OUTBOX_PUBLISHED).increment();
      sent++;
    }
    return sent;
  }

  /** Sends one event; with a stored trace context the send continues the request's trace. */
  private void sendOne(OutboxEventEntity row) throws Exception {
    Span span = startSpan(row);
    try (Tracer.SpanInScope ignored = span == null ? null : trace.inScope(span)) {
      kafka
          .send(row.getTopic(), row.getMessageKey(), row.getPayload())
          .get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (Exception e) {
      if (span != null) {
        span.error(e);
      }
      throw e;
    } finally {
      if (span != null) {
        span.end();
      }
    }
  }

  /** The span of the send; a trace problem must never keep an event from being published. */
  private Span startSpan(OutboxEventEntity row) {
    try {
      return trace.restore(row.getTraceContext(), "outbox publish");
    } catch (RuntimeException e) {
      LOG.warn(
          "The stored trace context of an outbox event could not be used: {}",
          e.getClass().getSimpleName());
      return null;
    }
  }

  /** True when the broker refused the event in a way that retrying cannot change. */
  private static boolean refusedForGood(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof org.apache.kafka.common.errors.RetriableException
          || t instanceof java.util.concurrent.TimeoutException) {
        return false;
      }
      if (t instanceof org.apache.kafka.common.KafkaException) {
        return true;
      }
    }
    return false;
  }

  private static String rootName(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return root.getClass().getSimpleName();
  }

  /** Removes published rows past the retention time. */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1H")
  @Transactional
  public void purge() {
    outbox.deletePublishedBefore(Instant.now(clock).minus(properties.outbox().retention()));
  }
}
