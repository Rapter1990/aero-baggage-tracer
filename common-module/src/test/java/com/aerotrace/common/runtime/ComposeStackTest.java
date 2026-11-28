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
 * AeroTrace image from the working tree, every long-running container has a readiness check, and
 * every service Dockerfile is multi-stage, non-root, health-checked and copies the Spring Boot
 * layers separately. It reads the files only; that the stack really starts is shown by running it.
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
   * Images with no shell and no health command: each is probed by the named companion container.
   */
  private static final Map<String, String> PROBED_FROM_OUTSIDE =
      Map.of("loki", "loki-ready", "otel-collector", "otel-collector-ready");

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

  @SuppressWarnings("unchecked")
  private static Map<String, Map<String, Object>> services() throws IOException {
    try (Reader reader =
        Files.newBufferedReader(ROOT.resolve("docker-compose.yml"), StandardCharsets.UTF_8)) {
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
  @DisplayName("every long-running container has a readiness check or a documented outside probe")
  void longRunningContainersAreProbed() throws IOException {
    Map<String, Map<String, Object>> services = services();

    services.forEach(
        (name, service) -> {
          if (name.equals(ONE_SHOT) || service.containsKey("profiles")) {
            return;
          }
          String probe = PROBED_FROM_OUTSIDE.get(name);
          if (probe != null) {
            assertThat(services.get(probe)).as("probe of %s", name).containsKey("healthcheck");
          } else {
            assertThat(service).as(name).containsKey("healthcheck");
          }
        });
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

  @Test
  @DisplayName("the seed and demo tools only run when asked for")
  void toolsAreNotPartOfTheStack() throws IOException {
    Map<String, Map<String, Object>> services = services();

    for (String name : List.of("seed", "demo")) {
      assertThat(services.get(name)).as(name).isNotNull().containsKey("profiles");
    }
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
