package com.aerotrace.riskstreams;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/** Issue #19: the topology continues the trace of a scan and passes it on. */
class StreamTraceTest {

  private static final String TRACEPARENT =
      "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  @Test
  @DisplayName("the span is started from the traceparent header of the scan record")
  @SuppressWarnings("unchecked")
  void startsFromTheHeader() {
    Propagator propagator = mock(Propagator.class);
    Span.Builder builder = mock(Span.Builder.class);
    Span span = mock(Span.class);
    when(propagator.extract(any(), any(Propagator.Getter.class))).thenReturn(builder);
    when(builder.name(any())).thenReturn(builder);
    when(builder.start()).thenReturn(span);
    Headers headers = new RecordHeaders();
    headers.add("traceparent", TRACEPARENT.getBytes(StandardCharsets.UTF_8));

    Span started = new StreamTrace(mock(Tracer.class), propagator).start(headers, "risk process");

    assertThat(started).isSameAs(span);
    ArgumentCaptor<Propagator.Getter<Headers>> getter =
        ArgumentCaptor.forClass(Propagator.Getter.class);
    Mockito.verify(propagator).extract(Mockito.eq(headers), getter.capture());
    assertThat(getter.getValue().get(headers, "traceparent")).isEqualTo(TRACEPARENT);
    assertThat(getter.getValue().get(new RecordHeaders(), "traceparent")).isNull();
  }

  @Test
  @DisplayName("an outgoing record carries the traceparent of the current span")
  @SuppressWarnings("unchecked")
  void injectsTheCurrentSpan() {
    Tracer tracer = mock(Tracer.class);
    Propagator propagator = mock(Propagator.class);
    Span current = mock(Span.class);
    TraceContext context = mock(TraceContext.class);
    when(tracer.currentSpan()).thenReturn(current);
    when(current.context()).thenReturn(context);
    Mockito.doAnswer(
            call -> {
              Propagator.Setter<java.util.Map<String, String>> setter = call.getArgument(2);
              setter.set(call.getArgument(1), "traceparent", TRACEPARENT);
              return null;
            })
        .when(propagator)
        .inject(Mockito.eq(context), any(), any(Propagator.Setter.class));

    Headers headers = new StreamTrace(tracer, propagator).outgoing();

    assertThat(new String(headers.lastHeader("traceparent").value(), StandardCharsets.UTF_8))
        .isEqualTo(TRACEPARENT);
  }

  @Test
  @DisplayName("without a current span, or without tracing, a record gets no header")
  void noHeaderWithoutASpan() {
    Tracer tracer = mock(Tracer.class);
    assertThat(new StreamTrace(tracer, mock(Propagator.class)).outgoing().toArray()).isEmpty();
    assertThat(StreamTrace.NONE.outgoing().toArray()).isEmpty();
  }
}
