package com.aerotrace.recovery.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.aerotrace.common.security.JwtClaims;
import com.aerotrace.common.security.Role;
import com.aerotrace.recovery.base.AbstractRecoveryTest;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Role by endpoint for every public recovery endpoint (spec section 11). The bodies are empty and
 * the ids unknown, so an allowed call ends in a business answer and changes nothing.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityMatrixTest extends AbstractRecoveryTest {

  private static final String CASES = "/api/v1/recovery-cases";
  private static final String ONE_CASE = CASES + "/" + UUID.randomUUID();
  private static final String POLICY = "/api/v1/recovery-policy";

  private static final Set<Role> STAFF = EnumSet.of(Role.AGENT, Role.DISPATCHER, Role.ADMIN);
  private static final Set<Role> HANDLERS = EnumSet.of(Role.AGENT, Role.DISPATCHER);
  private static final Set<Role> ADMINS = EnumSet.of(Role.ADMIN);

  @Autowired MockMvc mockMvc;

  static Stream<Arguments> matrix() {
    record Endpoint(HttpMethod method, String path, Set<Role> allowed) {}
    List<Endpoint> endpoints =
        List.of(
            new Endpoint(HttpMethod.POST, CASES, STAFF),
            new Endpoint(HttpMethod.GET, CASES, STAFF),
            new Endpoint(HttpMethod.PATCH, ONE_CASE + "/transitions", HANDLERS),
            new Endpoint(HttpMethod.PUT, ONE_CASE + "/assignment", HANDLERS),
            new Endpoint(HttpMethod.GET, POLICY, STAFF),
            new Endpoint(HttpMethod.PUT, POLICY, ADMINS));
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

    int status = mockMvc.perform(call).andReturn().getResponse().getStatus();

    if (role == null) {
      assertThat(status).isEqualTo(401);
    } else if (allowed) {
      assertThat(status).isNotIn(401, 403).isLessThan(500);
    } else {
      assertThat(status).isEqualTo(403);
    }
  }

  private static RequestPostProcessor as(Role role) {
    return SecurityMockMvcRequestPostProcessors.jwt()
        .jwt(
            token -> {
              token.subject("user-" + role.name().toLowerCase(java.util.Locale.ROOT));
              token.claim(JwtClaims.ROLES, List.of(role.name()));
            })
        .authorities(new SimpleGrantedAuthority(role.authority()));
  }
}
