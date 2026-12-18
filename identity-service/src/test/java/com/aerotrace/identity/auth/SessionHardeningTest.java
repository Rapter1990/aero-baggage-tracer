package com.aerotrace.identity.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.aerotrace.common.error.ApiException;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.security.Role;
import com.aerotrace.identity.base.AbstractIntegrationTest;
import com.aerotrace.identity.user.UserService;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * The hardening of the identity-service (issue #25), over HTTP against a real database: an absolute
 * session lifetime, a staff creation that trusts the database and not the token, a registration
 * that does not reveal which names exist, an email form PostgreSQL and Java agree on, and a cap on
 * the active sessions of one user.
 */
class SessionHardeningTest extends AbstractIntegrationTest {

  private static final String REGISTER = "/api/v1/auth/register";
  private static final String REFRESH = "/api/v1/auth/refresh-token";
  private static final Duration SESSION_LIMIT = Duration.ofDays(30);
  private static final int MAX_SESSIONS = 10;

  @Autowired private JdbcClient jdbc;
  @Autowired private UserService users;

  private static String registration(String username, String email, String password) {
    return body(
        "username", username, "email", email, "password", password, "fullName", "Test Person");
  }

  private static String staffRequest(String name) {
    return body(
        "username",
        name,
        "email",
        name + "@example.com",
        "password",
        PASSWORD,
        "fullName",
        "Staff",
        "role",
        "AGENT");
  }

  private HttpResponse<String> refresh(String refreshToken) {
    return postJson(REFRESH, body("refreshToken", refreshToken));
  }

  private void startSessionsAt(String username, Instant startedAt) {
    jdbc.sql(
            "update identity.refresh_token set session_started_at = :t "
                + "where user_id = (select id from identity.app_user where username = :u)")
        .param("t", java.sql.Timestamp.from(startedAt))
        .param("u", username)
        .update();
  }

  private String newAdmin(String name) {
    users.create(name, name + "@example.com", "Administrator", PASSWORD, Set.of(Role.ADMIN));
    return login(name, PASSWORD).get("accessToken").asString();
  }

  // ---- absolute session lifetime ----

  @Test
  void aSessionEndsAtTheAbsoluteLimitEvenWhenItIsRefreshedContinuously() {
    String name = registerPassenger();
    String refresh = login(name, PASSWORD).get("refreshToken").asString();
    startSessionsAt(name, Instant.now().minus(SESSION_LIMIT).minusSeconds(60));

    HttpResponse<String> response = refresh(refresh);

    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.body()).doesNotContain("accessToken");
  }

  @Test
  void aRotatedTokenKeepsTheStartOfItsSessionAndNeverOutlivesTheLimit() {
    String name = registerPassenger();
    String first = login(name, PASSWORD).get("refreshToken").asString();
    Instant started =
        Instant.now()
            .minus(SESSION_LIMIT)
            .plus(Duration.ofHours(1))
            .truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    startSessionsAt(name, started);

    HttpResponse<String> rotated = refresh(first);

    assertThat(rotated.statusCode()).isEqualTo(200);
    Instant expiresAt =
        Instant.parse(json(rotated).get("data").get("refreshTokenExpiresAt").asString());
    assertThat(expiresAt).isBeforeOrEqualTo(started.plus(SESSION_LIMIT).plusSeconds(1));
    assertThat(expiresAt).isAfter(Instant.now());
    Instant storedStart =
        jdbc.sql(
                "select max(session_started_at) from identity.refresh_token "
                    + "where user_id = (select id from identity.app_user where username = :u)"
                    + " and revoked_at is null")
            .param("u", name)
            .query(java.sql.Timestamp.class)
            .single()
            .toInstant();
    assertThat(storedStart).isEqualTo(started);
  }

  // ---- staff creation checks the database ----

  @Test
  void aDemotedAdminCannotCreateStaffEvenWithAnUnexpiredToken() {
    String name = "demoted-" + unique();
    String token = newAdmin(name);
    jdbc.sql(
            "update identity.user_role set role = 'AGENT' "
                + "where user_id = (select id from identity.app_user where username = :u)")
        .param("u", name)
        .update();

    HttpResponse<String> response = postJson(REGISTER, staffRequest("s-" + unique()), token);

    assertThat(response.statusCode()).isEqualTo(403);
  }

  @Test
  void aDisabledAdminCannotCreateStaffEvenWithAnUnexpiredToken() {
    String name = "disabled-" + unique();
    String token = newAdmin(name);
    jdbc.sql("update identity.app_user set enabled = false where username = :u")
        .param("u", name)
        .update();

    HttpResponse<String> response = postJson(REGISTER, staffRequest("s-" + unique()), token);

    assertThat(response.statusCode()).isEqualTo(403);
  }

  @Test
  void anAdminWhoIsStillAnAdminCanCreateStaff() {
    String token = newAdmin("admin-" + unique());

    HttpResponse<String> response = postJson(REGISTER, staffRequest("s-" + unique()), token);

    assertThat(response.statusCode()).isEqualTo(201);
  }

  // ---- registration does not reveal which names exist ----

  @Test
  void registrationAnswersTheSameForNewAndExistingUsernamesAndEmails() {
    String taken = registerPassenger();
    String fresh = "fresh-" + unique();

    HttpResponse<String> isNew =
        postJson(REGISTER, registration(fresh, fresh + "@example.com", PASSWORD));
    HttpResponse<String> sameName =
        postJson(REGISTER, registration(taken, "other-" + unique() + "@example.com", PASSWORD));
    HttpResponse<String> sameEmail =
        postJson(REGISTER, registration("other-" + unique(), taken + "@example.com", PASSWORD));

    for (HttpResponse<String> response : java.util.List.of(isNew, sameName, sameEmail)) {
      assertThat(response.statusCode()).isEqualTo(201);
      assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    }
    JsonNode expected = json(isNew).get("data");
    assertThat(json(sameName).get("data")).isEqualTo(expected);
    assertThat(json(sameEmail).get("data")).isEqualTo(expected);
    assertThat(isNew.body()).doesNotContain(fresh).doesNotContain("passengerRef");
    // The new account exists but cannot sign in before its owner proves the address from the mail.
    verifyEmail(fresh + "@example.com");
    assertThat(login(fresh, PASSWORD).get("accessToken").asString()).isNotBlank();
  }

  @Test
  void registeringAnExistingNameDoesNotChangeThatAccount() {
    String taken = registerPassenger();

    postJson(REGISTER, registration(taken, taken + "@example.com", "another-long-password"));

    assertThat(login(taken, PASSWORD).get("accessToken").asString()).isNotBlank();
    HttpResponse<String> intruder =
        postJson(
            "/api/v1/auth/login",
            body("usernameOrEmail", taken, "password", "another-long-password"));
    assertThat(intruder.statusCode()).isEqualTo(401);
  }

  @Test
  void aStaffCreationByAnAdminStillTellsThatTheNameIsTaken() {
    String token = newAdmin("admin-" + unique());
    String taken = registerPassenger();

    HttpResponse<String> response = postJson(REGISTER, staffRequest(taken), token);

    assertThat(response.statusCode()).isEqualTo(409);
  }

  // ---- email form ----

  @Test
  void refusesAnEmailThatJavaAndPostgresqlWouldLowerCaseDifferently() {
    String name = "mail-" + unique();

    for (String email : new String[] {"tést@example.com", "x@examİple.com", "a b@x.com"}) {
      HttpResponse<String> response = postJson(REGISTER, registration(name, email, PASSWORD));
      assertThat(response.statusCode()).as(email).isEqualTo(400);
      assertThat(json(response).get("code").asString()).isEqualTo("VALIDATION_ERROR");
    }
  }

  @Test
  void aCheckConstraintViolationIsAValidationErrorNotAConflict() {
    String name = "chk-" + unique();

    assertThatThrownBy(
            () ->
                users.create(
                    name,
                    "bäd-" + name + "@example.com",
                    "Bad Mail",
                    PASSWORD,
                    Set.of(Role.PASSENGER)))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
  }

  // ---- cap on active sessions ----

  @Test
  void theOldestSessionIsEndedWhenAUserSignsInPastTheCap() {
    String name = registerPassenger();
    String oldest = login(name, PASSWORD).get("refreshToken").asString();
    for (int i = 0; i < MAX_SESSIONS; i++) {
      login(name, PASSWORD);
    }

    long active =
        jdbc.sql(
                "select count(*) from identity.refresh_token where revoked_at is null "
                    + "and user_id = (select id from identity.app_user where username = :u)")
            .param("u", name)
            .query(Long.class)
            .single();

    assertThat(active).isEqualTo(MAX_SESSIONS);
    assertThat(refresh(oldest).statusCode()).isEqualTo(401);
  }

  @Test
  void aSessionEndedByTheCapIsNotTreatedAsTheftAndKeepsTheOthersAlive() {
    String name = registerPassenger();
    String oldest = login(name, PASSWORD).get("refreshToken").asString();
    String newest = null;
    for (int i = 0; i <= MAX_SESSIONS; i++) {
      newest = login(name, PASSWORD).get("refreshToken").asString();
    }

    assertThat(refresh(oldest).statusCode()).isEqualTo(401);

    assertThat(refresh(newest).statusCode()).isEqualTo(200);
  }
}
