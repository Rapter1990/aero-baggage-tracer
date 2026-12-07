package com.aerotrace.capacity.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aerotrace.capacity.base.AbstractCapacityTest;
import com.aerotrace.common.security.Role;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Role by endpoint (spec section 11), including the service token. */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityMatrixTest extends AbstractCapacityTest {

  private static final String RESERVATIONS = "/api/v1/capacity/reservations";
  private static final String RESOURCES = "/api/v1/capacity/resources";
  private static final String HOLD =
      "{\"reservationId\":\"%s\",\"caseId\":\"%s\",\"bagTag\":\"0123456789\","
          + "\"legId\":\"NO-SUCH-LEG\",\"slots\":1}";

  @Autowired MockMvc mockMvc;
  @MockitoBean KafkaTemplate<String, String> kafka;

  private static String hold() {
    return HOLD.formatted(UUID.randomUUID(), UUID.randomUUID());
  }

  static Stream<Arguments> matrix() {
    record Endpoint(HttpMethod method, String path, Set<Role> allowed) {}
    Set<Role> staff = EnumSet.of(Role.AGENT, Role.DISPATCHER, Role.ADMIN);
    String hold = RESERVATIONS + "/" + UUID.randomUUID();
    List<Endpoint> endpoints =
        List.of(
            new Endpoint(HttpMethod.POST, RESERVATIONS, staff),
            new Endpoint(HttpMethod.DELETE, hold, staff),
            new Endpoint(HttpMethod.PUT, hold + "/confirmation", staff),
            new Endpoint(HttpMethod.GET, RESOURCES, staff),
            new Endpoint(HttpMethod.GET, RESOURCES + "/LEG-SEC", staff),
            new Endpoint(HttpMethod.PUT, RESOURCES + "/LEG-SEC", EnumSet.of(Role.ADMIN)));
    List<Arguments> cells = new ArrayList<>();
    for (Endpoint e : endpoints) {
      cells.add(Arguments.of(e.method(), e.path(), null, false));
      for (Role role : Role.values()) {
        cells.add(Arguments.of(e.method(), e.path(), role, e.allowed().contains(role)));
      }
    }
    return cells.stream();
  }

  @ParameterizedTest(name = "{0} {1} as {2}: allowed={3}")
  @MethodSource("matrix")
  @DisplayName("AT-16 role by endpoint: no token is 401, a role that is not allowed is 403")
  void roleByEndpoint(HttpMethod method, String path, Role role, boolean allowed) throws Exception {
    var call = request(method, path).contentType(MediaType.APPLICATION_JSON).content("{}");
    if (role != null) {
      call.with(as(role));
    }

    int answer = mockMvc.perform(call).andReturn().getResponse().getStatus();

    if (role == null) {
      assertThat(answer).isEqualTo(401);
    } else if (allowed) {
      assertThat(answer).isNotIn(401, 403).isLessThan(500);
    } else {
      assertThat(answer).isEqualTo(403);
    }
  }

  @Test
  @DisplayName("staff hold slots; resources are managed by admins only")
  void resourceManagementIsAdminOnly() throws Exception {
    for (Role staff : new Role[] {Role.AGENT, Role.DISPATCHER}) {
      mockMvc
          .perform(
              put(RESOURCES + "/{id}", "LEG-SEC")
                  .with(as(staff))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"totalSlots\":5}"))
          .andExpect(status().isForbidden());
      mockMvc.perform(get(RESOURCES).with(as(staff))).andExpect(status().isOk());
      // Allowed to hold: an unknown leg is a business answer (404), not a permission one.
      mockMvc
          .perform(
              post(RESERVATIONS)
                  .with(as(staff))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(hold()))
          .andExpect(status().isNotFound());
    }
    mockMvc
        .perform(
            put(RESOURCES + "/{id}", "LEG-SEC")
                .with(as(Role.ADMIN))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"totalSlots\":5}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.totalSlots").value(5));
  }

  @Test
  @DisplayName("a service with the service token may release and confirm, and only that")
  void serviceTokenIsLimitedToReleaseAndConfirm() throws Exception {
    UUID id = UUID.randomUUID();
    // Passes security: the answer is 404 because there is no such hold.
    mockMvc
        .perform(delete(RESERVATIONS + "/{id}", id).header("X-Service-Token", "test-service-token"))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            // Another id: the release above left a tombstone under the first one (409, not 404).
            put(RESERVATIONS + "/{id}/confirmation", UUID.randomUUID())
                .header("X-Service-Token", "test-service-token"))
        .andExpect(status().isNotFound());
    // It cannot hold slots or manage resources.
    mockMvc
        .perform(
            post(RESERVATIONS)
                .header("X-Service-Token", "test-service-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(hold()))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(
            put(RESOURCES + "/{id}", "LEG-SEC")
                .header("X-Service-Token", "test-service-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"totalSlots\":5}"))
        .andExpect(status().isForbidden());
  }

  @Test
  @DisplayName("a wrong service token changes nothing: the call stays unauthenticated")
  void wrongServiceTokenIsIgnored() throws Exception {
    mockMvc
        .perform(
            delete(RESERVATIONS + "/{id}", UUID.randomUUID()).header("X-Service-Token", "nope"))
        .andExpect(status().isUnauthorized());
    mockMvc
        .perform(delete(RESERVATIONS + "/{id}", UUID.randomUUID()).header("X-Service-Token", ""))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("anything not listed is denied")
  void unlistedPathsAreDenied() throws Exception {
    mockMvc
        .perform(get("/api/v1/capacity/other").with(as(Role.ADMIN)))
        .andExpect(status().isForbidden());
  }
}
