package com.aerotrace.search.indexer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Issue #19, AT-20: the consumer span continues the trace of the {@code traceparent} header. */
class RecordTraceTest {

  private static final String TRACEPARENT =
      "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  private final Propagator propagator = mock(Propagator.class);
  private final Span.Builder builder = mock(Span.Builder.class);
  private final Span span = mock(Span.class);
  private RecordTrace trace;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    when(propagator.extract(any(), any(Propagator.Getter.class))).thenReturn(builder);
    when(builder.name(any())).thenReturn(builder);
    when(builder.tag(any(String.class), any(String.class))).thenReturn(builder);
    when(builder.start()).thenReturn(span);
    trace = new RecordTrace(mock(Tracer.class), propagator);
  }

  @SuppressWarnings("unchecked")
  private String read(ConsumerRecord<String, String> record) {
    ArgumentCaptor<Propagator.Getter<ConsumerRecord<String, String>>> getter =
        ArgumentCaptor.forClass(Propagator.Getter.class);
    verify(propagator).extract(eq(record), getter.capture());
    return getter.getValue().get(record, "traceparent");
  }

  @Test
  @DisplayName("the span is started from the traceparent header of the record")
  void startsFromTheHeader() {
    ConsumerRecord<String, String> record =
        new ConsumerRecord<>("baggage.bag.registered.v1", 0, 0L, "k", "v");
    record.headers().add("traceparent", TRACEPARENT.getBytes(StandardCharsets.UTF_8));

    Span started = trace.start(record, "index baggage.bag.registered.v1");

    assertThat(started).isSameAs(span);
    assertThat(read(record)).isEqualTo(TRACEPARENT);
    verify(builder).name("index baggage.bag.registered.v1");
    verify(builder).tag("messaging.destination.name", "baggage.bag.registered.v1");
  }

  @Test
  @DisplayName("a record without the header gives the propagator nothing to continue")
  void withoutAHeader() {
    ConsumerRecord<String, String> record =
        new ConsumerRecord<>("baggage.bag.registered.v1", 0, 0L, "k", "v");

    trace.start(record, "index baggage.bag.registered.v1");

    assertThat(read(record)).isNull();
  }
}
