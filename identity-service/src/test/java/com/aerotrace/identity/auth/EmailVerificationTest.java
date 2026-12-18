package com.aerotrace.identity.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.identity.base.AbstractIntegrationTest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A self-registered passenger signs in only after proving the address with the token of a mail
 * (issue #25): whether a name was free is then known to the owner of the address only, not to
 * whoever tried to register it.
 */
class EmailVerificationTest extends AbstractIntegrationTest {

  private static final String REGISTER = "/api/v1/auth/register";
  private static final String LOGIN = "/api/v1/auth/login";
  private static final String VERIFY = "/api/v1/auth/verify-email";
  private static final String RESEND = "/api/v1/auth/resend-verification";

  @Autowired private JdbcClient jdbc;
  @Autowired private TokenPurgeJob purge;

  private HttpResponse<String> register(String name, String email) {
    return postJson(
        REGISTER,
        body("username", name, "email", email, "password", PASSWORD, "fullName", "Verify Person"));
  }

  private HttpResponse<String> signIn(String name) {
    return postJson(LOGIN, body("usernameOrEmail", name, "password", PASSWORD));
  }

  private HttpResponse<String> verify(String token) {
    return postJson(VERIFY, body("verificationToken", token));
  }

  @Test
  void aNewAccountCannotSignInUntilItsAddressIsVerified() {
    String name = "ver-" + unique();
    String email = name + "@example.com";

    assertThat(register(name, email).statusCode()).isEqualTo(201);

    assertThat(signIn(name).statusCode()).isEqualTo(401);
    HttpResponse<String> verified = verify(mails.lastTokenFor(email));
    assertThat(verified.statusCode()).isEqualTo(200);
    assertThat(verified.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    assertThat(signIn(name).statusCode()).isEqualTo(200);
  }

  @Test
  void registeringAFreeNameAndSigningInLooksLikeSigningInToATakenOne() {
    String taken = registerPassenger();
    String fresh = "fresh-" + unique();
    register(fresh, fresh + "@example.com");

    // The attacker registered both names with a password they know, then tries to sign in.
    HttpResponse<String> freshAttempt = signIn(fresh);
    HttpResponse<String> takenAttempt = signIn(taken + "-not-mine");
    HttpResponse<String> takenWithAttackerPassword =
        postJson(LOGIN, body("usernameOrEmail", taken, "password", "attacker-chosen-password"));

    assertThat(freshAttempt.statusCode())
        .isEqualTo(401)
        .isEqualTo(takenWithAttackerPassword.statusCode())
        .isEqualTo(takenAttempt.statusCode());
    assertThat(json(freshAttempt).get("message"))
        .isEqualTo(json(takenWithAttackerPassword).get("message"));
    assertThat(json(freshAttempt).get("code"))
        .isEqualTo(json(takenWithAttackerPassword).get("code"));
  }

  @Test
  void theMailGoesToTheLowerCasedAddressOfANewAccountOnly() {
    String name = "mail-" + unique();
    register(name, name + "@Example.COM");
    int before = mails.sent().size();

    register(name, name + "@example.com");

    assertThat(mails.lastTokenFor(name + "@example.com")).isNotBlank();
    assertThat(mails.sent()).hasSize(before);
  }

  @Test
  void aTokenWorksOnceAndOnlyForItsOwnLifetime() {
    String name = "once-" + unique();
    String email = name + "@example.com";
    register(name, email);
    String token = mails.lastTokenFor(email);

    assertThat(verify(token).statusCode()).isEqualTo(200);
    HttpResponse<String> again = verify(token);
    HttpResponse<String> unknown = verify("never-issued");

    assertThat(again.statusCode()).isEqualTo(400).isEqualTo(unknown.statusCode());
    assertThat(json(again).get("message")).isEqualTo(json(unknown).get("message"));

    String late = "late-" + unique();
    register(late, late + "@example.com");
    jdbc.sql(
            "update identity.email_verification_token set expires_at = :t "
                + "where user_id = (select id from identity.app_user where username = :u)")
        .param("t", java.sql.Timestamp.from(Instant.now().minusSeconds(5)))
        .param("u", late)
        .update();
    assertThat(verify(mails.lastTokenFor(late + "@example.com")).statusCode()).isEqualTo(400);
    assertThat(signIn(late).statusCode()).isEqualTo(401);
  }

  @Test
  void onlyAHashOfTheTokenIsStored() {
    String name = "hash-" + unique();
    String email = name + "@example.com";
    register(name, email);

    String stored =
        jdbc.sql(
                "select token_hash from identity.email_verification_token "
                    + "where user_id = (select id from identity.app_user where username = :u)")
            .param("u", name)
            .query(String.class)
            .single();

    assertThat(stored).isNotEqualTo(mails.lastTokenFor(email)).hasSize(64);
  }

  @Test
  void aResentMailReplacesTheEarlierToken() {
    String name = "resend-" + unique();
    String email = name + "@example.com";
    register(name, email);
    String first = mails.lastTokenFor(email);

    HttpResponse<String> response = postJson(RESEND, body("usernameOrEmail", name.toUpperCase()));

    assertThat(response.statusCode()).isEqualTo(202);
    String second = mails.lastTokenFor(email);
    assertThat(second).isNotEqualTo(first);
    assertThat(verify(first).statusCode()).isEqualTo(400);
    assertThat(verify(second).statusCode()).isEqualTo(200);
  }

  @Test
  void aResendAnswersTheSameForUnknownVerifiedAndUnverifiedAccounts() {
    String pending = "pending-" + unique();
    register(pending, pending + "@example.com");
    String verified = registerPassenger();
    int before = mails.sent().size();

    HttpResponse<String> unknown = postJson(RESEND, body("usernameOrEmail", "ghost-" + unique()));
    HttpResponse<String> done = postJson(RESEND, body("usernameOrEmail", verified));
    HttpResponse<String> open = postJson(RESEND, body("usernameOrEmail", pending));

    for (HttpResponse<String> response : java.util.List.of(unknown, done, open)) {
      assertThat(response.statusCode()).isEqualTo(202);
      assertThat(json(response).get("data")).isEqualTo(json(unknown).get("data"));
    }
    // Only the account that needed it got a mail.
    assertThat(mails.sent()).hasSize(before + 1);
  }

  @Test
  void resendsAreCountedPerNameAndRefusedWithA429() {
    String name = "burst-" + unique();
    register(name, name + "@example.com");

    int refused = 0;
    for (int i = 0; i < 6; i++) {
      if (postJson(RESEND, body("usernameOrEmail", name)).statusCode() == 429) {
        refused++;
      }
    }

    assertThat(refused).isGreaterThan(0);
  }

  @Test
  void anAccountThatNeverVerifiedIsDeletedAndItsNamesAreFreeAgain() {
    String name = "stale-" + unique();
    String email = name + "@example.com";
    register(name, email);
    jdbc.sql("update identity.app_user set created_at = :t where username = :u")
        .param("t", java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(3))))
        .param("u", name)
        .update();

    purge.purge();

    assertThat(
            jdbc.sql("select count(*) from identity.app_user where username = :u")
                .param("u", name)
                .query(Long.class)
                .single())
        .isZero();
    assertThat(register(name, email).statusCode()).isEqualTo(201);
    assertThat(verify(mails.lastTokenFor(email)).statusCode()).isEqualTo(200);
  }

  @Test
  void aVerifiedAccountIsNeverPurged() {
    String name = registerPassenger();
    jdbc.sql("update identity.app_user set created_at = :t where username = :u")
        .param("t", java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(30))))
        .param("u", name)
        .update();

    purge.purge();

    assertThat(signIn(name).statusCode()).isEqualTo(200);
  }
}
