package com.aerotrace.common.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * The Docker runtime of issue #17 keeps its shape: {@code docker-compose.yml} builds every
 * AeroTrace image from the working tree, every long-running container but the OpenTelemetry
 * Collector has a readiness check, and every service Dockerfile is multi-stage, non-root,
 * health-checked and copies the Spring Boot layers separately. It reads the files only; that the
 * stack really starts is shown by running it.
 */
class ComposeStackTest {

  private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

  private static final List<String> APPLICATIONS =
      List.of(
          "discovery-server",
          "config-server",
          "identity-service",
          "journey-service",
          "risk-streams-service",
          "recovery-service",
          "capacity-service",
          "search-service",
          "notification-service",
          "api-gateway");

  /**
   * Has no healthcheck: the stock image has no shell and no health command, so nothing in the
   * container can ask whether it is ready. Compose only sees that it is running.
   */
  private static final String UNCHECKED = "otel-collector";

  /** Runs once and exits. */
  private static final String ONE_SHOT = "kafka-init";

  private static int lastIndexStartingWith(List<String> lines, String prefix) {
    for (int i = lines.size() - 1; i >= 0; i--) {
      if (lines.get(i).startsWith(prefix)) {
        return i;
      }
    }
    throw new AssertionError("no line starts with " + prefix);
  }

  private static Map<String, Map<String, Object>> services() throws IOException {
    return services("docker-compose.yml");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Map<String, Object>> services(String file) throws IOException {
    try (Reader reader = Files.newBufferedReader(ROOT.resolve(file), StandardCharsets.UTF_8)) {
      Map<String, Object> compose = new Yaml().load(reader);
      return (Map<String, Map<String, Object>>) compose.get("services");
    }
  }

  @Test
  @DisplayName("every AeroTrace service is built from the working tree by default")
  @SuppressWarnings("unchecked")
  void applicationsAreBuiltLocally() throws IOException {
    Map<String, Map<String, Object>> services = services();

    for (String name : APPLICATIONS) {
      Map<String, Object> service = services.get(name);
      assertThat(service).as(name).isNotNull();
      assertThat((Map<String, Object>) service.get("build"))
          .as("build of %s", name)
          .containsEntry("context", ".")
          .containsEntry("dockerfile", name + "/Dockerfile");
      assertThat(service.get("pull_policy"))
          .as("pull_policy of %s", name)
          .isEqualTo("${AEROTRACE_PULL_POLICY:-build}");
    }
  }

  @Test
  @DisplayName("every long-running container but the collector has its own readiness check")
  void longRunningContainersAreProbed() throws IOException {
    services()
        .forEach(
            (name, service) -> {
              if (!name.equals(ONE_SHOT) && !name.equals(UNCHECKED)) {
                assertThat(service).as(name).containsKey("healthcheck");
              }
            });
  }

  @Test
  @DisplayName("both Compose files check Loki itself and run the stock collector image")
  @SuppressWarnings("unchecked")
  void lokiAndCollectorInBothFiles() throws IOException {
    for (String file : List.of("docker-compose.yml", "docker-compose-local.yml")) {
      Map<String, Map<String, Object>> services = services(file);

      assertThat(services).as(file).doesNotContainKeys("loki-ready", "otel-collector-ready");
      assertThat((Map<String, Object>) services.get("loki").get("healthcheck"))
          .as("loki in %s", file)
          .containsEntry("test", List.of("CMD", "/usr/bin/loki", "-health"));
      assertThat(services.get(UNCHECKED))
          .as("collector in %s", file)
          .containsEntry("image", "otel/opentelemetry-collector-contrib:latest")
          .doesNotContainKeys("build", "pull_policy", "healthcheck");
    }
  }

  /** Starting together, some services needed over 100 s, so 40 s plus the retries was too short. */
  @Test
  @DisplayName("a service has time to start while all the others start too")
  @SuppressWarnings("unchecked")
  void applicationsHaveTimeToStart() throws IOException {
    Map<String, Map<String, Object>> services = services();

    for (String name : APPLICATIONS) {
      assertThat((Map<String, Object>) services.get(name).get("healthcheck"))
          .as("healthcheck of %s", name)
          .containsEntry("start_period", "180s");
    }
  }

  /** Grafana has no volume, so every new container runs all its database migrations first. */
  @Test
  @DisplayName("Grafana has time for its migrations while all the services start")
  @SuppressWarnings("unchecked")
  void grafanaHasTimeToStart() throws IOException {
    assertThat((Map<String, Object>) services().get("grafana").get("healthcheck"))
        .containsEntry("start_period", "180s");
  }

  /** On an empty volume, while everything else starts, it has needed over 200 s. */
  @Test
  @DisplayName("Elasticsearch has time for its first start while all the services start")
  @SuppressWarnings("unchecked")
  void elasticsearchHasTimeToStart() throws IOException {
    assertThat((Map<String, Object>) services().get("elasticsearch").get("healthcheck"))
        .containsEntry("start_period", "300s");
  }

  /** Both files mount the same prometheus.yml, so each must run everything it scrapes. */
  @Test
  @DisplayName("every host Prometheus scrapes is a service in both Compose files")
  @SuppressWarnings("unchecked")
  void everyScrapeTargetExists() throws IOException {
    List<String> hosts;
    try (Reader reader =
        Files.newBufferedReader(
            ROOT.resolve("observability/prometheus.yml"), StandardCharsets.UTF_8)) {
      Map<String, Object> prometheus = new Yaml().load(reader);
      hosts =
          ((List<Map<String, Object>>) prometheus.get("scrape_configs"))
              .stream()
                  .flatMap(job -> ((List<Map<String, Object>>) job.get("static_configs")).stream())
                  .flatMap(config -> ((List<String>) config.get("targets")).stream())
                  .map(target -> target.substring(0, target.indexOf(':')))
                  .toList();
    }
    assertThat(hosts).isNotEmpty();

    for (String file : List.of("docker-compose.yml", "docker-compose-local.yml")) {
      assertThat(services(file).keySet()).as("services of %s", file).containsAll(hosts);
    }
  }

  @Test
  @DisplayName("the seed and demo scripts are not Compose services")
  void toolsAreNotComposeServices() throws IOException {
    assertThat(services()).doesNotContainKeys("seed", "demo");
  }

  @Test
  @DisplayName("every service image is multi-stage, non-root, health-checked and layered")
  void dockerfilesAreLayered() throws IOException {
    for (String name : APPLICATIONS) {
      String dockerfile = Files.readString(ROOT.resolve(name).resolve("Dockerfile"));
      List<String> instructions =
          dockerfile.lines().filter(line -> !line.stripLeading().startsWith("#")).toList();

      assertThat(instructions.stream().filter(line -> line.startsWith("FROM ")))
          .as("stages of %s", name)
          .hasSize(2);
      List<String> runtime =
          instructions.subList(lastIndexStartingWith(instructions, "FROM "), instructions.size());
      assertThat(runtime.stream().filter(l -> l.startsWith("USER ")).reduce((a, b) -> b))
          .as("user the runtime stage of %s ends with", name)
          .hasValueSatisfying(user -> assertThat(user).doesNotMatch("USER (root|0)(:.*)?"));
      assertThat(String.join("\n", runtime))
          .as("healthcheck of %s", name)
          .containsPattern("HEALTHCHECK [^\\n]*\\\\?\\s+CMD ");
      assertThat(dockerfile).as("extraction in %s", name).contains("-Djarmode=tools");
      assertThat(instructions.stream().filter(line -> line.startsWith("COPY --from=build")))
          .as("layers of %s, least often changed first", name)
          .containsExactly(
              "COPY --from=build /layers/dependencies/ ./",
              "COPY --from=build /layers/spring-boot-loader/ ./",
              "COPY --from=build /layers/snapshot-dependencies/ ./",
              "COPY --from=build /layers/application/ ./");
    }
  }
}
