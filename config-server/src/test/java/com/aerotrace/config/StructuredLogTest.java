package com.aerotrace.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Issue #19: with the two settings that Compose passes to every service ({@code
 * LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash}, {@code LOGGING_STRUCTURED_JSON_ADD_SERVICE=<name>}),
 * each console log line is one JSON object with {@code traceId}, {@code spanId}, {@code
 * correlationId}, {@code service} and {@code eventId}.
 */
@SpringBootTest(
    properties = {
      "eureka.client.enabled=false",
      "EUREKA_PASSWORD=x",
      "EUREKA_USER=svc",
      "management.otlp.metrics.export.enabled=false",
      "management.tracing.export.otlp.enabled=false",
      "management.logging.export.otlp.enabled=false",
      "logging.structured.format.console=logstash",
      "logging.structured.json.add.service=config-server"
    })
@ExtendWith(OutputCaptureExtension.class)
class StructuredLogTest {

  private static final Logger LOG = LoggerFactory.getLogger(StructuredLogTest.class);

  @Autowired Tracer tracer;

  @Test
  @DisplayName("a log line is JSON with traceId, spanId, correlationId, service and eventId")
  void logLineIsJsonWithTheCorrelationFields(CapturedOutput output) throws Exception {
    Span span = tracer.nextSpan().name("structured-log-test").start();
    // The services put these two keys into the logging context (common-module CorrelationScope).
    try (Tracer.SpanInScope ignored = tracer.withSpan(span);
        MDC.MDCCloseable c = MDC.putCloseable("correlationId", "corr-19");
        MDC.MDCCloseable e = MDC.putCloseable("eventId", "evt-19")) {
      LOG.info("structured-log-marker");
    } finally {
      span.end();
    }

    String line =
        Arrays.stream(output.getAll().split("\\R"))
            .filter(l -> l.contains("structured-log-marker"))
            .findFirst()
            .orElseThrow();
    JsonNode json = new JsonMapper().readTree(line);

    assertThat(json.path("message").asString()).isEqualTo("structured-log-marker");
    assertThat(json.path("service").asString()).isEqualTo("config-server");
    assertThat(json.path("correlationId").asString()).isEqualTo("corr-19");
    assertThat(json.path("eventId").asString()).isEqualTo("evt-19");
    assertThat(json.path("traceId").asString()).isEqualTo(span.context().traceId());
    assertThat(json.path("spanId").asString()).isEqualTo(span.context().spanId());
  }
}
