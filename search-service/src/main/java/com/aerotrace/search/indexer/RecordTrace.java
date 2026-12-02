package com.aerotrace.search.indexer;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.stereotype.Component;

/**
 * Puts the indexing of an event on the trace of the request that caused it (issue #19, AT-20).
 * Spring Kafka does not observe batch listeners, so no consumer span exists on its own; this starts
 * one per event as a child of the {@code traceparent} header the journey-service relay sent. A
 * record without the header gets a span in a new trace.
 */
@Component
public class RecordTrace {

  private final Tracer tracer;
  private final Propagator propagator;

  public RecordTrace(Tracer tracer, Propagator propagator) {
    this.tracer = tracer;
    this.propagator = propagator;
  }

  /** Starts the span {@code name} for {@code record}; the caller ends it. */
  public Span start(ConsumerRecord<String, String> record, String name) {
    Span.Builder builder =
        propagator.extract(
            record,
            (r, key) -> {
              Header header = r.headers().lastHeader(key);
              return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
            });
    return builder.name(name).tag("messaging.destination.name", record.topic()).start();
  }

  /** Makes {@code span} the current span until the scope is closed (so logs carry its ids). */
  public Tracer.SpanInScope inScope(Span span) {
    return tracer.withSpan(span);
  }
}
