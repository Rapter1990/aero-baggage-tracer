package com.aerotrace.riskstreams;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;

/**
 * Keeps the trace of a scan through the stream topology (issue #19). Kafka Streams has no consumer
 * observation of its own: this starts a span as a child of the {@code traceparent} header of the
 * scan record, and the records the topology forwards carry the {@code traceparent} of that span, so
 * the consumers of the risk and anomaly events join the trace of the request that caused the scan.
 */
final class StreamTrace {

  static final String TRACEPARENT = "traceparent";

  /** No tracing: used by tests that build the topology by hand. */
  static final StreamTrace NONE = new StreamTrace(Tracer.NOOP, Propagator.NOOP);

  private final Tracer tracer;
  private final Propagator propagator;

  StreamTrace(Tracer tracer, Propagator propagator) {
    this.tracer = tracer;
    this.propagator = propagator;
  }

  /**
   * Starts the span {@code name} as a child of the record's {@code traceparent}; caller ends it.
   */
  Span start(Headers incoming, String name) {
    return propagator
        .extract(
            incoming,
            (headers, key) -> {
              Header header = headers.lastHeader(key);
              return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
            })
        .name(name)
        .start();
  }

  Tracer.SpanInScope inScope(Span span) {
    return tracer.withSpan(span);
  }

  /** The headers for an outgoing record: the current span as a {@code traceparent}, or none. */
  Headers outgoing() {
    RecordHeaders headers = new RecordHeaders();
    Span current = tracer.currentSpan();
    if (current != null) {
      Map<String, String> carrier = new HashMap<>();
      propagator.inject(current.context(), carrier, Map::put);
      String traceparent = carrier.get(TRACEPARENT);
      if (traceparent != null) {
        headers.add(TRACEPARENT, traceparent.getBytes(StandardCharsets.UTF_8));
      }
    }
    return headers;
  }
}
