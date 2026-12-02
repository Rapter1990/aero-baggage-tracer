package com.aerotrace.journey.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * Tests the four operational alerts of {@code observability/prometheus-rules.yml} (issue #19):
 * high-risk surge, outbox backlog, prolonged stream lag and reservation conflicts. {@code promtool}
 * feeds them made-up series and checks when each alert fires. Change this test together with the
 * rules file.
 */
class OperationalAlertRulesTest {

  private static final Path RULES = Path.of("..", "observability", "prometheus-rules.yml");

  private static final String CASES =
      """
      rule_files:
        - prometheus-rules.yml

      evaluation_interval: 1m

      tests:
        # 40 more bags at HIGH risk than 10 minutes ago, for 5 minutes: fires (from minute 25 to
        # minute 29, until the 10-minute comparison catches up). Slow growth (10 in 10 minutes) does not.
        - interval: 1m
          input_series:
            - series: 'baggage_risk_high{service_name="risk-streams-service"}'
              values: "0x20 40x20"
            - series: 'baggage_risk_high{service_name="other"}'
              values: "5+1x40"
          alert_rule_test:
            - eval_time: 18m
              alertname: HighRiskSurge
              exp_alerts: []
            - eval_time: 26m
              alertname: HighRiskSurge
              exp_alerts:
                - exp_labels:
                    severity: warning
                    service_name: risk-streams-service
                  exp_annotations:
                    summary: "Bags at HIGH risk rose by more than 25 in 10 minutes"
                    description: >-
                      The number of bags at HIGH risk grew quickly. Open the AeroTrace - Kafka
                      Streams dashboard and check which flights are affected.

        # More than 100 events waiting for 10 minutes, in the journey-service (journey_outbox_...)
        # and in the recovery-service (outbox_pending_count): both fire. A short peak does not.
        - interval: 1m
          input_series:
            - series: 'journey_outbox_pending_events{service_name="journey-service"}'
              values: "0x5 500x30"
            - series: 'outbox_pending_count{service_name="recovery-service"}'
              values: "101x30"
            - series: 'outbox_pending_count{service_name="capacity-service"}'
              values: "0x5 500x5 0x20"
          alert_rule_test:
            - eval_time: 9m
              alertname: OutboxBacklog
              exp_alerts: []
            - eval_time: 25m
              alertname: OutboxBacklog
              exp_alerts:
                - exp_labels:
                    severity: warning
                    service_name: journey-service
                  exp_annotations:
                    summary: "More than 100 outbox events are waiting to be published"
                    description: >-
                      journey-service has had more than 100 events waiting for 10 minutes. Check
                      that Kafka is reachable and look at the AeroTrace - Outbox dashboard.
                - exp_labels:
                    severity: warning
                    service_name: recovery-service
                  exp_annotations:
                    summary: "More than 100 outbox events are waiting to be published"
                    description: >-
                      recovery-service has had more than 100 events waiting for 10 minutes. Check
                      that Kafka is reachable and look at the AeroTrace - Outbox dashboard.

        # Stream lag over 5 minutes for 10 minutes fires; a lag that recovers does not.
        - interval: 1m
          input_series:
            - series: 'stream_lag_seconds{service_name="risk-streams-service"}'
              values: "0x5 400x30"
            - series: 'stream_lag_seconds{service_name="other"}'
              values: "400x5 0x30"
          alert_rule_test:
            - eval_time: 12m
              alertname: StreamLagProlonged
              exp_alerts: []
            - eval_time: 20m
              alertname: StreamLagProlonged
              exp_alerts:
                - exp_labels:
                    severity: warning
                    service_name: risk-streams-service
                  exp_annotations:
                    summary: "The stream processing is more than 5 minutes behind"
                    description: >-
                      risk-streams-service has been more than 5 minutes behind the newest scan
                      for 10 minutes. Risk results are late: check Kafka and the stream threads.

        # More than 20 refused reservations in 5 minutes, for 5 minutes, fires.
        - interval: 1m
          input_series:
            - series: 'capacity_reservation_conflicts_total{service_name="capacity-service"}'
              values: "0+5x40"
            - series: 'capacity_reservation_conflicts_total{service_name="quiet"}'
              values: "0+1x40"
          alert_rule_test:
            - eval_time: 4m
              alertname: ReservationConflicts
              exp_alerts: []
            - eval_time: 15m
              alertname: ReservationConflicts
              exp_alerts:
                - exp_labels:
                    severity: warning
                    service_name: capacity-service
                  exp_annotations:
                    summary: "Many capacity reservations are being refused"
                    description: >-
                      More than 20 reservations were refused in 5 minutes by capacity-service.
                      The slots may be sold out for a flight, or a client keeps retrying.
      """;

  @Test
  @DisplayName("The four operational alerts fire on their thresholds, and only then")
  void operationalAlertRules() throws Exception {
    boolean docker = DockerClientFactory.instance().isDockerAvailable();
    if (System.getenv("CI") != null) {
      assertThat(docker).as("Docker is required to run the journey-service tests in CI").isTrue();
    } else {
      assumeTrue(docker, "Docker is not available");
    }
    byte[] rules = Files.readAllBytes(RULES);

    try (GenericContainer<?> prometheus =
        new GenericContainer<>(DockerImageName.parse("prom/prometheus:latest"))
            .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
            .withCommand("300")
            .withCopyToContainer(Transferable.of(rules, 0644), "/rules/prometheus-rules.yml")
            .withCopyToContainer(Transferable.of(CASES, 0644), "/rules/cases.yml")) {
      prometheus.start();

      ExecResult result =
          prometheus.execInContainer("promtool", "test", "rules", "/rules/cases.yml");

      assertThat(result.getExitCode())
          .as("promtool output:%n%s%s", result.getStdout(), result.getStderr())
          .isZero();
    }
  }
}
