package com.aerotrace.recovery.outbox;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Carries a trace across the outbox. {@link #capture()} reads the current span as a W3C {@code
 * traceparent} when an event is stored; {@link #restore} starts a span that continues it when the
 * relay publishes the event, so the Kafka send and the consumers join the request's trace.
 */
@Component
public class TraceContextCarrier {

  static final String TRACEPARENT = "traceparent";

  private final Tracer tracer;
  private final Propagator propagator;

  public TraceContextCarrier(Tracer tracer, Propagator propagator) {
    this.tracer = tracer;
    this.propagator = propagator;
  }

  /** The current span as a {@code traceparent}, or null when there is none. */
  public String capture() {
    Span current = tracer.currentSpan();
    if (current == null) {
      return null;
    }
    Map<String, String> carrier = new HashMap<>();
    propagator.inject(current.context(), carrier, Map::put);
    return carrier.get(TRACEPARENT);
  }

  /** Makes {@code span} the current one until the returned scope is closed. */
  public Tracer.SpanInScope inScope(Span span) {
    return tracer.withSpan(span);
  }

  /**
   * Starts a span named {@code name} as a child of the stored {@code traceparent}. With nothing
   * stored (an old row) it starts a span in the current trace. The caller ends the span.
   */
  public Span restore(String traceparent, String name) {
    if (traceparent == null || traceparent.isBlank()) {
      return tracer.nextSpan().name(name).start();
    }
    return propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get).name(name).start();
  }
}
