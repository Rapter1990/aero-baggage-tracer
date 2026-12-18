package com.aerotrace.identity.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.common.security.Role;
import com.aerotrace.identity.base.AbstractIntegrationTest;
import com.aerotrace.identity.security.jwt.JwtTokenService;
import com.aerotrace.identity.user.UserService;
import com.aerotrace.identity.util.TokenHashUtils;
import io.jsonwebtoken.Claims;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * The whole authentication API over HTTP against a real database: register, login, refresh-token,
 * forgot-password, reset-password and logout.
 */
class AuthFlowTest extends AbstractIntegrationTest {

  private static final String REGISTER = "/api/v1/auth/register";
  private static final String LOGIN = "/api/v1/auth/login";
  private static final String REFRESH = "/api/v1/auth/refresh-token";
  private static final String FORGOT = "/api/v1/auth/forgot-password";
  private static final String RESET = "/api/v1/auth/reset-password";
  private static final String LOGOUT = "/api/v1/auth/logout";

  @Autowired private JwtTokenService tokens;
  @Autowired private JdbcClient jdbc;
  @Autowired private UserService users;
  @Autowired private TokenPurgeJob purge;

  private HttpResponse<String> refresh(String refreshToken) {
    return postJson(REFRESH, body("refreshToken", refreshToken));
  }

  private String adminToken() {
    // Staff accounts cannot be registered without an admin, so the first one is made directly.
    String name = "admin-" + unique();
    users.create(name, name + "@example.com", "Administrator", PASSWORD, Set.of(Role.ADMIN));
    return login(name, PASSWORD).get("accessToken").asString();
  }

  // ---- register ----

  @Test
  void registersAPassengerWhoGetsAPassengerReferenceInTheirToken() {
    String name = "reg-" + unique();

    HttpResponse<String> response =
        postJson(
            REGISTER,
            body(
                "username",
                name.toUpperCase(),
                "email",
                name + "@Example.com",
                "password",
                PASSWORD,
                "fullName",
                "Reg User"));

    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    assertThat(response.body()).doesNotContain("passengerRef").doesNotContain("password");

    // Not before the address is proven: the same 401 as for a wrong password.
    assertThat(postJson(LOGIN, body("usernameOrEmail", name, "password", PASSWORD)).statusCode())
        .isEqualTo(401);
    verifyEmail(name + "@example.com");
    JsonNode tokensOfNewUser = login(name, PASSWORD);
    Claims claims = tokens.parseClaims(tokensOfNewUser.get("accessToken").asString());
    assertThat(claims.get("passengerRef", String.class)).matches("P-[0-9]{20}");
    assertThat(tokensOfNewUser.get("roles"))
        .extracting(JsonNode::asString)
        .containsExactly("PASSENGER");
    // Stored in lower case, so the mixed-case name and email still sign in.
    assertThat(login(name + "@EXAMPLE.com", PASSWORD).get("accessToken").asString()).isNotBlank();
  }

  @Test
  void storesOnlyAHashOfThePassword() {
    String name = registerPassenger();

    String hash =
        jdbc.sql("select password_hash from identity.app_user where username = :u")
            .param("u", name)
            .query(String.class)
            .single();

    assertThat(hash).startsWith("$2").doesNotContain(PASSWORD);
  }

  @Test
  void aDuplicateUsernameOrEmailIsAnsweredLikeANewRegistrationAndCreatesNothing() {
    String name = registerPassenger();
    long before = jdbc.sql("select count(*) from identity.app_user").query(Long.class).single();

    HttpResponse<String> sameName =
        postJson(
            REGISTER,
            body(
                "username",
                name,
                "email",
                "other-" + unique() + "@example.com",
                "password",
                PASSWORD,
                "fullName",
                "Dup"));
    HttpResponse<String> sameEmail =
        postJson(
            REGISTER,
            body(
                "username",
                "other-" + unique(),
                "email",
                name + "@example.com",
                "password",
                PASSWORD,
                "fullName",
                "Dup"));

    for (HttpResponse<String> response : List.of(sameName, sameEmail)) {
      assertThat(response.statusCode()).isEqualTo(201);
      assertThat(response.body()).doesNotContain(name);
    }
    assertThat(jdbc.sql("select count(*) from identity.app_user").query(Long.class).single())
        .isEqualTo(before);
  }

  @Test
  void aStaffAccountNeedsAnAdminToken() {
    String name = "staff-" + unique();
    String request =
        body(
            "username",
            name,
            "email",
            name + "@example.com",
            "password",
            PASSWORD,
            "fullName",
            "Staff",
            "role",
            "DISPATCHER");

    assertThat(postJson(REGISTER, request).statusCode()).isEqualTo(401);
    String passengerToken = login(registerPassenger(), PASSWORD).get("accessToken").asString();
    assertThat(postJson(REGISTER, request, passengerToken).statusCode()).isEqualTo(403);

    HttpResponse<String> created = postJson(REGISTER, request, adminToken());
    assertThat(created.statusCode()).isEqualTo(201);
    JsonNode staffTokens = login(name, PASSWORD);
    assertThat(staffTokens.get("roles"))
        .extracting(JsonNode::asString)
        .containsExactly("DISPATCHER");
    // Staff carry no passenger reference.
    assertThat(tokens.parseClaims(staffTokens.get("accessToken").asString()).get("passengerRef"))
        .isNull();
  }

  // ---- login ----

  @Test
  void logsInWithEitherTheUsernameOrTheEmail() {
    String name = registerPassenger();

    JsonNode byName = login(name, PASSWORD);
    JsonNode byEmail = login(name.toUpperCase() + "@EXAMPLE.COM", PASSWORD);

    for (JsonNode data : List.of(byName, byEmail)) {
      assertThat(data.get("tokenType").asString()).isEqualTo("Bearer");
      assertThat(data.get("accessToken").asString()).isNotBlank();
      assertThat(data.get("refreshToken").asString().split("\\.")).hasSize(3);
      assertThat(data.get("accessTokenExpiresAt").asString()).isNotBlank();
      assertThat(data.get("refreshTokenExpiresAt").asString()).isNotBlank();
    }
  }

  @Test
  void answersAnUnknownUserAndAWrongPasswordIdentically() {
    String name = registerPassenger();

    HttpResponse<String> wrong =
        postJson(LOGIN, body("usernameOrEmail", name, "password", "wrong-password-1"));
    HttpResponse<String> unknown =
        postJson(
            LOGIN, body("usernameOrEmail", "ghost-" + unique(), "password", "wrong-password-1"));

    assertThat(wrong.statusCode()).isEqualTo(401);
    assertThat(unknown.statusCode()).isEqualTo(401);
    assertThat(json(wrong).get("code")).isEqualTo(json(unknown).get("code"));
    assertThat(json(wrong).get("message")).isEqualTo(json(unknown).get("message"));
  }

  @Test
  void refusesAPasswordThatOnlyStartsRight() {
    String name = "long-" + unique();
    String seventyTwo = "p".repeat(72);
    postJson(
        REGISTER,
        body(
            "username",
            name,
            "email",
            name + "@example.com",
            "password",
            seventyTwo,
            "fullName",
            "Long Password"));
    verifyEmail(name + "@example.com");

    assertThat(postJson(LOGIN, body("usernameOrEmail", name, "password", seventyTwo)).statusCode())
        .isEqualTo(200);
    assertThat(
            postJson(LOGIN, body("usernameOrEmail", name, "password", seventyTwo + "junk"))
                .statusCode())
        .isEqualTo(401);
  }

  // ---- refresh ----

  @Test
  void rotatesTheRefreshTokenAndRefusesTheOldOne() {
    String name = registerPassenger();
    String first = login(name, PASSWORD).get("refreshToken").asString();

    HttpResponse<String> rotated = refresh(first);

    assertThat(rotated.statusCode()).isEqualTo(200);
    String second = json(rotated).get("data").get("refreshToken").asString();
    assertThat(second).isNotEqualTo(first);
    assertThat(refresh(first).statusCode()).isEqualTo(401);
  }

  @Test
  void reusingARefreshTokenEndsEverySessionOfThatUser() {
    String name = registerPassenger();
    String stolen = login(name, PASSWORD).get("refreshToken").asString();
    String legitimate = json(refresh(stolen)).get("data").get("refreshToken").asString();
    // Some time passes: a replay right away would be taken for a client retry.
    ageRevocation(stolen);

    // The thief replays the token the user has already used.
    assertThat(refresh(stolen).statusCode()).isEqualTo(401);

    // The user's newer token is gone as well.
    assertThat(refresh(legitimate).statusCode()).isEqualTo(401);
    assertThat(
            jdbc.sql(
                    "select count(*) from identity.auth_audit "
                        + "where event_type = 'REFRESH_REUSE_DETECTED' and username = :u")
                .param("u", name)
                .query(Integer.class)
                .single())
        .isGreaterThanOrEqualTo(1);
  }

  private void ageRevocation(String refreshToken) {
    jdbc.sql(
            "update identity.refresh_token set revoked_at = now() - interval '1 minute' "
                + "where token_hash = :h")
        .param("h", TokenHashUtils.sha256(refreshToken))
        .update();
  }

  @Test
  void aRefreshTokenIsAJwtLikeTheAccessTokenButCannotBeUsedAsOne() {
    String name = registerPassenger();
    JsonNode tokens = login(name, PASSWORD);
    String access = tokens.get("accessToken").asString();
    String refresh = tokens.get("refreshToken").asString();

    // Same shape: header.payload.signature.
    assertThat(refresh.split("\\.")).hasSameSizeAs(access.split("\\."));
    // Not accepted where an access token is expected ...
    String staff =
        body(
            "username",
            "x-" + unique(),
            "email",
            "x-" + unique() + "@example.com",
            "password",
            PASSWORD,
            "fullName",
            "Nope",
            "role",
            "AGENT");
    assertThat(postJson(REGISTER, staff, refresh).statusCode()).isEqualTo(401);
    // ... and an access token is not accepted as a refresh token.
    assertThat(refresh(access).statusCode()).isEqualTo(401);
    assertThat(refresh(refresh).statusCode()).isEqualTo(200);
  }

  @Test
  void aRetryRightAfterRotationIsRefusedButLeavesTheNewSessionAlone() {
    String name = registerPassenger();
    String first = login(name, PASSWORD).get("refreshToken").asString();
    String second = json(refresh(first)).get("data").get("refreshToken").asString();

    assertThat(refresh(first).statusCode()).isEqualTo(401);

    assertThat(refresh(second).statusCode()).isEqualTo(200);
  }

  @Test
  void aTokenRevokedByLogoutDoesNotEndTheOtherSessions() {
    String name = registerPassenger();
    String phone = login(name, PASSWORD).get("refreshToken").asString();
    String laptop = login(name, PASSWORD).get("refreshToken").asString();
    postJson(LOGOUT, body("refreshToken", phone));
    ageRevocation(phone);

    // A stale background refresh on the phone, long after it signed out.
    assertThat(refresh(phone).statusCode()).isEqualTo(401);

    assertThat(refresh(laptop).statusCode()).isEqualTo(200);
  }

  @Test
  void anExpiredStolenTokenCannotKeepEndingSessions() {
    String name = registerPassenger();
    String stolen = login(name, PASSWORD).get("refreshToken").asString();
    json(refresh(stolen));
    jdbc.sql(
            "update identity.refresh_token set revoked_at = now() - interval '2 days', "
                + "expires_at = now() - interval '1 day' where token_hash = :h")
        .param("h", TokenHashUtils.sha256(stolen))
        .update();
    String current = login(name, PASSWORD).get("refreshToken").asString();

    assertThat(refresh(stolen).statusCode()).isEqualTo(401);

    assertThat(refresh(current).statusCode()).isEqualTo(200);
  }

  @Test
  void twoSimultaneousRefreshesOfOneTokenSucceedExactlyOnce() throws Exception {
    String token = login(registerPassenger(), PASSWORD).get("refreshToken").asString();

    List<Integer> statuses = inParallel(2, () -> refresh(token).statusCode());

    assertThat(statuses).containsExactlyInAnyOrder(200, 401);
  }

  @Test
  void twoSimultaneousResetsWithOneTokenSucceedExactlyOnce() throws Exception {
    String name = registerPassenger();
    String reset =
        json(postJson(FORGOT, body("usernameOrEmail", name)))
            .get("data")
            .get("resetToken")
            .asString();

    List<Integer> statuses =
        inParallel(
            2,
            () ->
                postJson(RESET, body("resetToken", reset, "newPassword", "a-brand-new-password"))
                    .statusCode());

    assertThat(statuses).containsExactlyInAnyOrder(200, 400);
  }

  private static <T> List<T> inParallel(int count, java.util.concurrent.Callable<T> call)
      throws Exception {
    var pool = java.util.concurrent.Executors.newFixedThreadPool(count);
    var start = new java.util.concurrent.CountDownLatch(1);
    try {
      List<java.util.concurrent.Future<T>> futures = new java.util.ArrayList<>();
      for (int i = 0; i < count; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return call.call();
                }));
      }
      start.countDown();
      List<T> results = new java.util.ArrayList<>();
      for (var future : futures) {
        results.add(future.get(30, java.util.concurrent.TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aDisabledUserCannotLogInRefreshOrReset() {
    String name = registerPassenger();
    JsonNode session = login(name, PASSWORD);
    String reset =
        json(postJson(FORGOT, body("usernameOrEmail", name)))
            .get("data")
            .get("resetToken")
            .asString();
    jdbc.sql("update identity.app_user set enabled = false where username = :u")
        .param("u", name)
        .update();

    assertThat(postJson(LOGIN, body("usernameOrEmail", name, "password", PASSWORD)).statusCode())
        .isEqualTo(401);
    assertThat(refresh(session.get("refreshToken").asString()).statusCode()).isEqualTo(401);
    assertThat(
            postJson(RESET, body("resetToken", reset, "newPassword", "a-brand-new-password"))
                .statusCode())
        .isEqualTo(400);
    // And no new reset token is handed out.
    assertThat(json(postJson(FORGOT, body("usernameOrEmail", name))).get("data").has("resetToken"))
        .isFalse();
  }

  @Test
  void refusesANewPasswordLongerThan72BytesAtReset() {
    String name = registerPassenger();
    String reset =
        json(postJson(FORGOT, body("usernameOrEmail", name)))
            .get("data")
            .get("resetToken")
            .asString();

    HttpResponse<String> response =
        postJson(RESET, body("resetToken", reset, "newPassword", "\u00e9".repeat(40)));

    assertThat(response.statusCode()).isEqualTo(400);
    // The token was not used up by the refused request.
    assertThat(
            postJson(RESET, body("resetToken", reset, "newPassword", "a-brand-new-password"))
                .statusCode())
        .isEqualTo(200);
  }

  @Test
  void thePurgeJobDeletesOnlyTokensThatExpiredLongAgo() {
    String name = registerPassenger();
    String old = login(name, PASSWORD).get("refreshToken").asString();
    String current = login(name, PASSWORD).get("refreshToken").asString();
    jdbc.sql(
            "update identity.refresh_token set expires_at = now() - interval '3 days' "
                + "where token_hash = :h")
        .param("h", TokenHashUtils.sha256(old))
        .update();

    purge.purge();

    assertThat(refresh(current).statusCode()).isEqualTo(200);
    assertThat(
            jdbc.sql("select count(*) from identity.refresh_token where token_hash = :h")
                .param("h", TokenHashUtils.sha256(old))
                .query(Integer.class)
                .single())
        .isZero();
  }

  @Test
  void refusesAnUnknownRefreshTokenWithoutRevealingWhy() {
    HttpResponse<String> response = refresh("this-token-was-never-issued");

    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(json(response).get("message").asString())
        .isEqualTo("Invalid or expired refresh token.");
  }

  @Test
  void storesOnlyAHashOfTheRefreshToken() {
    String name = registerPassenger();
    String refreshToken = login(name, PASSWORD).get("refreshToken").asString();

    List<String> hashes =
        jdbc.sql(
                "select t.token_hash from identity.refresh_token t "
                    + "join identity.app_user u on u.id = t.user_id where u.username = :u")
            .param("u", name)
            .query(String.class)
            .list();

    assertThat(hashes).isNotEmpty().doesNotContain(refreshToken);
  }

  // ---- logout ----

  @Test
  void logoutRevokesTheRefreshTokenAndIsIdempotent() {
    String name = registerPassenger();
    String refreshToken = login(name, PASSWORD).get("refreshToken").asString();

    HttpResponse<String> first = postJson(LOGOUT, body("refreshToken", refreshToken));
    HttpResponse<String> again = postJson(LOGOUT, body("refreshToken", refreshToken));
    HttpResponse<String> unknown = postJson(LOGOUT, body("refreshToken", "never-issued"));

    for (HttpResponse<String> response : List.of(first, again, unknown)) {
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(json(response).get("data").get("message").asString())
          .isEqualTo("Logout completed successfully");
    }
    assertThat(refresh(refreshToken).statusCode()).isEqualTo(401);
  }

  // ---- forgot / reset ----

  @Test
  void resetsAPasswordOnceAndEndsEverySession() {
    String name = registerPassenger();
    String session = login(name, PASSWORD).get("refreshToken").asString();

    HttpResponse<String> forgot = postJson(FORGOT, body("usernameOrEmail", name));
    assertThat(forgot.statusCode()).isEqualTo(200);
    String resetToken = json(forgot).get("data").get("resetToken").asString();
    assertThat(resetToken).hasSize(64);

    String newPassword = "a-brand-new-password";
    HttpResponse<String> reset =
        postJson(RESET, body("resetToken", resetToken, "newPassword", newPassword));
    assertThat(reset.statusCode()).isEqualTo(200);

    assertThat(refresh(session).statusCode()).isEqualTo(401);
    assertThat(postJson(LOGIN, body("usernameOrEmail", name, "password", PASSWORD)).statusCode())
        .isEqualTo(401);
    assertThat(login(name, newPassword).get("accessToken").asString()).isNotBlank();
    // A reset token works once.
    assertThat(
            postJson(RESET, body("resetToken", resetToken, "newPassword", "yet-another-password"))
                .statusCode())
        .isEqualTo(400);
  }

  @Test
  void aNewResetRequestReplacesTheEarlierOne() {
    String name = registerPassenger();
    String first =
        json(postJson(FORGOT, body("usernameOrEmail", name)))
            .get("data")
            .get("resetToken")
            .asString();
    String second =
        json(postJson(FORGOT, body("usernameOrEmail", name)))
            .get("data")
            .get("resetToken")
            .asString();

    assertThat(
            postJson(RESET, body("resetToken", first, "newPassword", "a-brand-new-password"))
                .statusCode())
        .isEqualTo(400);
    assertThat(
            postJson(RESET, body("resetToken", second, "newPassword", "a-brand-new-password"))
                .statusCode())
        .isEqualTo(200);
  }

  @Test
  void forgotPasswordAnswersTheSameWhetherOrNotTheAccountExistsExceptForTheDevelopmentToken() {
    HttpResponse<String> unknown = postJson(FORGOT, body("usernameOrEmail", "ghost-" + unique()));

    assertThat(unknown.statusCode()).isEqualTo(200);
    assertThat(json(unknown).get("data").get("message").asString())
        .isEqualTo("If the account exists, a password reset has been started.");
    assertThat(json(unknown).get("data").has("resetToken")).isFalse();
  }

  @Test
  void refusesAnUnknownResetToken() {
    HttpResponse<String> response =
        postJson(RESET, body("resetToken", "never-issued", "newPassword", "a-brand-new-password"));

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(json(response).get("message").asString())
        .isEqualTo("Invalid or expired password reset token.");
  }

  // ---- audit ----

  @Test
  void recordsTheEventsWithoutAnySecret() {
    String name = registerPassenger();
    JsonNode data = login(name, PASSWORD);
    postJson(LOGIN, body("usernameOrEmail", name, "password", "wrong-password-1"));

    List<String> events =
        jdbc.sql("select event_type from identity.auth_audit where username = :u")
            .param("u", name)
            .query(String.class)
            .list();

    assertThat(events).contains("USER_REGISTERED", "TOKEN_ISSUED", "LOGIN_FAILED");
    String everything =
        String.join(
            " ",
            jdbc.sql(
                    "select concat_ws(' ', event_type, outcome, username) from identity.auth_audit")
                .query(String.class)
                .list());
    assertThat(everything)
        .doesNotContain(PASSWORD)
        .doesNotContain(data.get("accessToken").asString())
        .doesNotContain(data.get("refreshToken").asString());
  }
}
