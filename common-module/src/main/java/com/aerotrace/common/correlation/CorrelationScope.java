package com.aerotrace.common.correlation;

import org.slf4j.MDC;

/**
 * Puts an event's correlation id into the logging context while it is handled, so its log lines,
 * and the events written while handling it, join the trace of the request that caused it. The id is
 * restored, never generated: an event without one (or with an unsafe one) is handled without, and
 * the previous value is put back afterwards.
 *
 * <pre>{@code
 * try (CorrelationScope ignored = CorrelationScope.of(event.correlationId())) {
 *   handle(event);
 * }
 * }</pre>
 */
public final class CorrelationScope implements AutoCloseable {

  /** Logging-context key of the id of the event being handled (a field of every JSON log line). */
  public static final String EVENT_ID_KEY = "eventId";

  private final String previous;
  private final String previousEventId;

  private final boolean withEventId;

  private CorrelationScope(String correlationId, String eventId, boolean withEventId) {
    this.withEventId = withEventId;
    this.previous = MDC.get(CorrelationId.MDC_KEY);
    this.previousEventId = MDC.get(EVENT_ID_KEY);
    if (withEventId) {
      if (CorrelationId.isValid(eventId)) {
        MDC.put(EVENT_ID_KEY, eventId);
      } else {
        MDC.remove(EVENT_ID_KEY);
      }
    }
    if (CorrelationId.isValid(correlationId)) {
      MDC.put(CorrelationId.MDC_KEY, correlationId);
    } else {
      MDC.remove(CorrelationId.MDC_KEY);
    }
  }

  public static CorrelationScope of(String correlationId) {
    return new CorrelationScope(correlationId, null, false);
  }

  /**
   * Also puts the id of the event being handled into the logging context (field {@code eventId}).
   */
  public static CorrelationScope of(String correlationId, String eventId) {
    return new CorrelationScope(correlationId, eventId, true);
  }

  @Override
  public void close() {
    if (previous == null) {
      MDC.remove(CorrelationId.MDC_KEY);
    } else {
      MDC.put(CorrelationId.MDC_KEY, previous);
    }
    if (withEventId) {
      if (previousEventId == null) {
        MDC.remove(EVENT_ID_KEY);
      } else {
        MDC.put(EVENT_ID_KEY, previousEventId);
      }
    }
  }
}
