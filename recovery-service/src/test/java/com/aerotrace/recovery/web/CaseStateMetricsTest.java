package com.aerotrace.recovery.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aerotrace.common.model.RecoveryState;
import com.aerotrace.common.security.JwtClaims;
import com.aerotrace.common.security.Role;
import com.aerotrace.recovery.base.AbstractRecoveryTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;

/** Issue #19: {@code recovery_cases{state}} counts the cases in each state. */
@SpringBootTest
@AutoConfigureMockMvc
class CaseStateMetricsTest extends AbstractRecoveryTest {

  @Autowired MockMvc mockMvc;
  @Autowired MeterRegistry meters;

  private double cases(RecoveryState state) {
    return meters.get("recovery.cases").tag("state", state.name()).gauge().value();
  }

  @Test
  @DisplayName("every state has a gauge, and opening a case raises the OPEN one by one")
  void countsCasesPerState() throws Exception {
    for (RecoveryState state : RecoveryState.values()) {
      assertThat(cases(state)).isGreaterThanOrEqualTo(0);
    }
    double before = cases(RecoveryState.OPEN);

    String bagTag = String.format("%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    mockMvc
        .perform(
            post("/api/v1/recovery-cases")
                .with(
                    SecurityMockMvcRequestPostProcessors.jwt()
                        .jwt(
                            token -> {
                              token.subject("user-agent");
                              token.claim(JwtClaims.ROLES, List.of(Role.AGENT.name()));
                            })
                        .authorities(new SimpleGrantedAuthority(Role.AGENT.authority())))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"bagTag\":\""
                        + bagTag
                        + "\",\"legId\":\"LEG-2\",\"reason\":\"HIGH_CONNECTION_RISK\"}"))
        .andExpect(status().isCreated());

    assertThat(cases(RecoveryState.OPEN)).isEqualTo(before + 1);
  }
}
