package com.aerotrace.identity.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.identity.base.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * With verification switched off (the development stack, which has no real mail) a new passenger
 * signs in at once and no mail is made.
 */
@TestPropertySource(properties = "aerotrace.identity.verification.required=false")
class VerificationNotRequiredTest extends AbstractIntegrationTest {

  @Test
  void aNewPassengerSignsInAtOnceAndNoMailIsMade() {
    int before = mails.sent().size();
    String name = registerUnverifiedPassenger();

    assertThat(
            postJson("/api/v1/auth/login", body("usernameOrEmail", name, "password", PASSWORD))
                .statusCode())
        .isEqualTo(200);
    assertThat(mails.sent()).hasSize(before);
  }
}
