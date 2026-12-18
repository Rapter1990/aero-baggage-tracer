package com.aerotrace.identity.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aerotrace.common.error.ApiException;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.security.Role;
import com.aerotrace.identity.audit.AuthAuditLog;
import com.aerotrace.identity.audit.AuthEventType;
import com.aerotrace.identity.audit.AuthOutcome;
import com.aerotrace.identity.base.AbstractBaseServiceTest;
import com.aerotrace.identity.constant.ApiMessages;
import com.aerotrace.identity.model.domain.AppUser;
import com.aerotrace.identity.model.dto.request.ForgotPasswordRequest;
import com.aerotrace.identity.model.dto.request.LoginRequest;
import com.aerotrace.identity.model.dto.request.LogoutRequest;
import com.aerotrace.identity.model.dto.request.RefreshTokenRequest;
import com.aerotrace.identity.model.dto.request.RegisterRequest;
import com.aerotrace.identity.model.dto.request.ResendVerificationRequest;
import com.aerotrace.identity.model.dto.request.ResetPasswordRequest;
import com.aerotrace.identity.model.dto.request.VerifyEmailRequest;
import com.aerotrace.identity.model.dto.response.ForgotPasswordResponse;
import com.aerotrace.identity.model.dto.response.MessageResponse;
import com.aerotrace.identity.model.dto.response.RegisteredUserResponse;
import com.aerotrace.identity.model.dto.response.RegistrationAcceptedResponse;
import com.aerotrace.identity.model.dto.response.TokenResponse;
import com.aerotrace.identity.model.entity.AppUserEntity;
import com.aerotrace.identity.model.entity.EmailVerificationTokenEntity;
import com.aerotrace.identity.model.entity.PasswordResetTokenEntity;
import com.aerotrace.identity.model.entity.RefreshTokenEntity;
import com.aerotrace.identity.model.mapper.IdentityMapperImpl;
import com.aerotrace.identity.policy.AuthorizationPolicy;
import com.aerotrace.identity.repository.AppUserRepository;
import com.aerotrace.identity.repository.EmailVerificationTokenRepository;
import com.aerotrace.identity.repository.PasswordResetTokenRepository;
import com.aerotrace.identity.repository.RefreshTokenRepository;
import com.aerotrace.identity.security.jwt.JwtTokenService;
import com.aerotrace.identity.support.MutableClock;
import com.aerotrace.identity.user.UserService;
import com.aerotrace.identity.util.TokenHashUtils;
import com.aerotrace.identity.verification.VerificationMailer;
import com.aerotrace.identity.verification.VerificationProperties;
import io.jsonwebtoken.JwtException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.springframework.transaction.support.TransactionOperations;

class AuthServiceTest extends AbstractBaseServiceTest {

  private static final Instant NOW = Instant.parse("2026-11-12T10:00:00Z");
  private static final String PASSWORD = "correct-horse-battery";

  @Mock private UserService users;
  @Mock private AppUserRepository userRepository;
  @Mock private RefreshTokenRepository refreshTokens;
  @Mock private PasswordResetTokenRepository resetTokens;
  @Mock private JwtTokenService jwtTokens;
  @Mock private AuthAuditLog audit;
  @Mock private LoginThrottle throttle;
  @Mock private EmailVerificationTokenRepository verificationTokens;
  @Mock private VerificationMailer mailer;

  private final MutableClock clock = new MutableClock(NOW);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private AuthProperties properties;
  private AuthService service;
  private AppUser jane;
  private AppUserEntity janeEntity;

  @BeforeEach
  void setUp() {
    properties =
        new AuthProperties(
            Duration.ofDays(7),
            Duration.ofMinutes(15),
            5,
            Duration.ofMinutes(15),
            Duration.ofMinutes(15),
            3,
            Duration.ofMinutes(15),
            Duration.ofDays(30),
            10);
    when(throttle.recordHit(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn(new LoginThrottle.Hit(false, null));
    service = newService(properties);
    UUID id = UUID.randomUUID();
    jane =
        new AppUser(
            id,
            "jane",
            "jane@example.com",
            "Jane Doe",
            "hash",
            "P-00000000000000000001",
            true,
            Set.of(Role.PASSENGER),
            NOW,
            "system");
    janeEntity =
        new AppUserEntity(
            id,
            "jane",
            "jane@example.com",
            "Jane Doe",
            "hash",
            "P-00000000000000000001",
            Set.of(Role.PASSENGER));
    when(jwtTokens.generateToken(anyString(), any(), any())).thenReturn("signed.jwt.token");
    when(jwtTokens.ttl()).thenReturn(Duration.ofMinutes(15));
    when(jwtTokens.generateRefreshToken(anyString(), any()))
        .thenAnswer(invocation -> TokenHashUtils.randomToken());
    when(userRepository.getReferenceById(id)).thenReturn(janeEntity);
    when(refreshTokens.revoke(any(), any(), any())).thenReturn(1);
    when(resetTokens.markUsed(any(), any())).thenReturn(1);
    when(users.encode(any())).thenReturn("new-hash");
  }

  private AuthService newService(AuthProperties props) {
    return new AuthService(
        users,
        userRepository,
        refreshTokens,
        resetTokens,
        jwtTokens,
        new AuthorizationPolicy(),
        audit,
        throttle,
        props,
        new IdentityMapperImpl(),
        meters,
        clock,
        TransactionOperations.withoutTransaction(),
        verificationTokens,
        new VerificationProperties(true, Duration.ofHours(24)),
        mailer);
  }

  private static RegisterRequest register(Role role) {
    return new RegisterRequest("jane", "jane@example.com", PASSWORD, "Jane Doe", role);
  }

  private static void assertFails(Runnable call, ErrorCode code) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(code));
  }

  // ---- register ----

  @Test
  void shouldRegisterAPassengerWithoutAnyToken() {
    when(users.createIfAbsent(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(Optional.of(jane));

    RegistrationAcceptedResponse response = service.registerPassenger(register(null));

    assertThat(response.message()).isEqualTo(ApiMessages.REGISTRATION_ACCEPTED);
    // Not verified yet: the account cannot sign in until the mail's token is used.
    verify(users)
        .createIfAbsent(
            "jane", "jane@example.com", "Jane Doe", PASSWORD, Set.of(Role.PASSENGER), false);
    verify(audit).record(AuthEventType.USER_REGISTERED, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldAnswerAPassengerRegistrationOfATakenNameLikeANewOneAndAuditItWithoutTheName() {
    when(users.createIfAbsent(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(Optional.empty());

    RegistrationAcceptedResponse response = service.registerPassenger(register(null));

    assertThat(response)
        .isEqualTo(new RegistrationAcceptedResponse(ApiMessages.REGISTRATION_ACCEPTED));
    verify(audit).record(AuthEventType.REGISTRATION_IGNORED, AuthOutcome.FAILURE, null, null);
  }

  @Test
  void shouldMailAHashedOneTimeTokenToTheNewAccountsAddress() {
    when(users.createIfAbsent(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(Optional.of(jane));

    service.registerPassenger(
        new RegisterRequest("jane", "Jane@Example.com", PASSWORD, "Jane Doe", null));

    ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
    verify(mailer)
        .send(
            eq(jane.id()),
            eq("jane@example.com"),
            token.capture(),
            eq(NOW.plus(Duration.ofHours(24))));
    ArgumentCaptor<EmailVerificationTokenEntity> stored =
        ArgumentCaptor.forClass(EmailVerificationTokenEntity.class);
    verify(verificationTokens).save(stored.capture());
    assertThat(stored.getValue().getTokenHash()).isEqualTo(TokenHashUtils.sha256(token.getValue()));
    assertThat(stored.getValue().getTokenHash()).isNotEqualTo(token.getValue());
  }

  @Test
  void shouldSendNothingForATakenName() {
    when(users.createIfAbsent(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(Optional.empty());

    service.registerPassenger(register(null));

    verify(mailer, never()).send(any(), any(), any(), any());
    verify(verificationTokens, never()).save(any());
  }

  @Test
  void shouldCreateAVerifiedAccountAndSendNoMailWhenVerificationIsOff() {
    AuthService off = serviceWith(new VerificationProperties(false, Duration.ofHours(24)));
    when(users.createIfAbsent(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(Optional.of(jane));

    off.registerPassenger(register(null));

    verify(users)
        .createIfAbsent(
            "jane", "jane@example.com", "Jane Doe", PASSWORD, Set.of(Role.PASSENGER), true);
    verify(mailer, never()).send(any(), any(), any(), any());
  }

  private AuthService serviceWith(VerificationProperties verificationProperties) {
    return new AuthService(
        users,
        userRepository,
        refreshTokens,
        resetTokens,
        jwtTokens,
        new AuthorizationPolicy(),
        audit,
        throttle,
        properties,
        new IdentityMapperImpl(),
        meters,
        clock,
        TransactionOperations.withoutTransaction(),
        verificationTokens,
        verificationProperties,
        mailer);
  }

  // ---- email verification ----

  private String storedVerificationToken(Instant expiresAt, boolean used) {
    String raw = TokenHashUtils.randomToken();
    EmailVerificationTokenEntity stored =
        new EmailVerificationTokenEntity(janeEntity, TokenHashUtils.sha256(raw), expiresAt, NOW);
    if (used) {
      org.springframework.test.util.ReflectionTestUtils.setField(stored, "usedAt", NOW);
    }
    when(verificationTokens.findByTokenHash(TokenHashUtils.sha256(raw)))
        .thenReturn(Optional.of(stored));
    return raw;
  }

  @Test
  void shouldVerifyTheAddressOnceWithTheMailedToken() {
    String raw = storedVerificationToken(NOW.plusSeconds(60), false);
    when(verificationTokens.markUsed(any(), eq(NOW))).thenReturn(1);

    MessageResponse response = service.verifyEmail(new VerifyEmailRequest(raw));

    assertThat(response.message()).isEqualTo(ApiMessages.EMAIL_VERIFIED);
    verify(users).markEmailVerified(jane.id());
    verify(audit).record(AuthEventType.EMAIL_VERIFIED, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldGiveTheSameRefusalForAnUnknownUsedExpiredOrRacedVerificationToken() {
    when(verificationTokens.findByTokenHash(any())).thenReturn(Optional.empty());
    String used = storedVerificationToken(NOW.plusSeconds(60), true);
    String expired = storedVerificationToken(NOW, false);
    String raced = storedVerificationToken(NOW.plusSeconds(60), false);
    when(verificationTokens.markUsed(any(), any())).thenReturn(0);

    for (String token : new String[] {"never-issued", used, expired, raced}) {
      assertFails(
          () -> service.verifyEmail(new VerifyEmailRequest(token)), ErrorCode.VALIDATION_ERROR);
    }
    verify(users, never()).markEmailVerified(any());
  }

  @Test
  void shouldMailANewTokenToAnAccountThatStillNeedsVerifying() {
    when(users.findUnverified("Jane"))
        .thenReturn(Optional.of(new UserService.Unverified(jane.id(), "jane@example.com")));

    MessageResponse response = service.resendVerification(new ResendVerificationRequest("Jane"));

    assertThat(response.message()).isEqualTo(ApiMessages.VERIFICATION_RESEND_ACCEPTED);
    verify(verificationTokens).invalidateAllForUser(jane.id(), NOW);
    verify(mailer).send(eq(jane.id()), eq("jane@example.com"), anyString(), any());
  }

  @Test
  void shouldAnswerAResendForAnUnknownOrVerifiedAccountLikeAKnownOne() {
    when(users.findUnverified(any())).thenReturn(Optional.empty());

    MessageResponse response = service.resendVerification(new ResendVerificationRequest("ghost"));

    assertThat(response.message()).isEqualTo(ApiMessages.VERIFICATION_RESEND_ACCEPTED);
    verify(mailer, never()).send(any(), any(), any(), any());
  }

  @Test
  void shouldCountResendsPerTypedNameAndRefuseOnceLocked() {
    when(throttle.lockedUntil(LoginThrottle.Scope.VERIFICATION_RESEND, "jane", NOW))
        .thenReturn(Optional.of(NOW.plus(FIFTEEN_MINUTES)));

    assertFails(
        () -> service.resendVerification(new ResendVerificationRequest("jane")),
        ErrorCode.RATE_LIMITED);

    verify(users, never()).findUnverified(any());
    verify(mailer, never()).send(any(), any(), any(), any());
  }

  @Test
  void shouldTellAPassengerRegistrationFromAStaffOne() {
    assertThat(AuthService.isPassengerRegistration(register(null))).isTrue();
    assertThat(AuthService.isPassengerRegistration(register(Role.PASSENGER))).isTrue();
    assertThat(AuthService.isPassengerRegistration(register(Role.AGENT))).isFalse();
  }

  @Test
  void shouldAskAnAnonymousCallerForAStaffRoleToSignIn() {
    assertFails(
        () -> service.registerStaff(register(Role.ADMIN), AuthService.Caller.anonymous()),
        ErrorCode.UNAUTHENTICATED);
    verify(users, never()).create(any(), any(), any(), any(), any());
  }

  @Test
  void shouldRefuseAStaffRoleToACallerWhoIsNotAnAdmin() {
    AppUser agentCaller = userWith(Set.of(Role.AGENT), true);
    when(users.findById(agentCaller.id())).thenReturn(Optional.of(agentCaller));

    assertFails(
        () -> service.registerStaff(register(Role.DISPATCHER), callerOf(agentCaller)),
        ErrorCode.ACCESS_DENIED);
    verify(users, never()).create(any(), any(), any(), any(), any());
  }

  @Test
  void shouldLetAnAdminRegisterStaff() {
    AppUser admin = userWith(Set.of(Role.ADMIN), true);
    when(users.findById(admin.id())).thenReturn(Optional.of(admin));
    AppUser agent = userWith(Set.of(Role.AGENT), true);
    when(users.create(any(), any(), any(), any(), eq(Set.of(Role.AGENT)))).thenReturn(agent);

    RegisteredUserResponse response = service.registerStaff(register(Role.AGENT), callerOf(admin));

    assertThat(response.roles()).containsExactly("AGENT");
  }

  @Test
  void shouldTrustTheDatabaseAndNotTheTokenWhenAnAdminWasDemoted() {
    AppUser demoted = userWith(Set.of(Role.AGENT), true);
    when(users.findById(demoted.id())).thenReturn(Optional.of(demoted));
    // The token still says ADMIN.
    AuthService.Caller staleToken = new AuthService.Caller(true, demoted.id(), Set.of(Role.ADMIN));

    assertFails(
        () -> service.registerStaff(register(Role.AGENT), staleToken), ErrorCode.ACCESS_DENIED);
    verify(users, never()).create(any(), any(), any(), any(), any());
  }

  @Test
  void shouldRefuseADisabledAdminAndAnAdminWhoNoLongerExists() {
    AppUser disabled = userWith(Set.of(Role.ADMIN), false);
    when(users.findById(disabled.id())).thenReturn(Optional.of(disabled));
    UUID gone = UUID.randomUUID();
    when(users.findById(gone)).thenReturn(Optional.empty());

    assertFails(
        () -> service.registerStaff(register(Role.AGENT), callerOf(disabled)),
        ErrorCode.ACCESS_DENIED);
    assertFails(
        () ->
            service.registerStaff(
                register(Role.AGENT), new AuthService.Caller(true, gone, Set.of(Role.ADMIN))),
        ErrorCode.ACCESS_DENIED);
    assertFails(
        () ->
            service.registerStaff(
                register(Role.AGENT), new AuthService.Caller(true, null, Set.of(Role.ADMIN))),
        ErrorCode.ACCESS_DENIED);
    verify(users, never()).create(any(), any(), any(), any(), any());
  }

  private static AppUser userWith(Set<Role> roles, boolean enabled) {
    return new AppUser(
        UUID.randomUUID(), "u", "u@example.com", "U", "hash", null, enabled, roles, NOW, "system");
  }

  /** A caller whose token carries the roles the database has. */
  private static AuthService.Caller callerOf(AppUser user) {
    return new AuthService.Caller(true, user.id(), user.roles());
  }

  // ---- login ----

  @Test
  void shouldLogInAndIssueATokenPairWhoseRefreshTokenIsStoredHashed() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), eq(PASSWORD))).thenReturn(true);

    TokenResponse tokens = service.login(new LoginRequest("jane", PASSWORD));

    assertThat(tokens.accessToken()).isEqualTo("signed.jwt.token");
    assertThat(tokens.tokenType()).isEqualTo("Bearer");
    assertThat(tokens.roles()).containsExactly("PASSENGER");
    assertThat(tokens.issuedAt()).isEqualTo(NOW);
    assertThat(tokens.accessTokenExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    assertThat(tokens.refreshTokenExpiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
    ArgumentCaptor<RefreshTokenEntity> stored = ArgumentCaptor.forClass(RefreshTokenEntity.class);
    verify(refreshTokens).save(stored.capture());
    assertThat(stored.getValue().getTokenHash())
        .isEqualTo(TokenHashUtils.sha256(tokens.refreshToken()))
        .isNotEqualTo(tokens.refreshToken());
    verify(audit).record(AuthEventType.TOKEN_ISSUED, AuthOutcome.SUCCESS, "jane", jane.id());
    assertThat(meters.counter("identity.auth.token.requests", "outcome", "success").count())
        .isEqualTo(1);
  }

  @Test
  void shouldGiveTheSameFailureForAnUnknownUserAndAWrongPassword() {
    when(users.findByUsernameOrEmail("ghost")).thenReturn(Optional.empty());
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), any())).thenReturn(false);

    for (String name : new String[] {"ghost", "jane"}) {
      assertThatThrownBy(() -> service.login(new LoginRequest(name, "wrong-password-1")))
          .isInstanceOfSatisfying(
              ApiException.class,
              e -> {
                assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED);
                assertThat(e.getMessage()).isEqualTo("Invalid credentials.");
              });
    }
    verify(audit).record(AuthEventType.LOGIN_FAILED, AuthOutcome.FAILURE, null, null);
    verify(audit).record(AuthEventType.LOGIN_FAILED, AuthOutcome.FAILURE, "jane", jane.id());
    verify(refreshTokens, never()).save(any());
    assertThat(meters.counter("identity.auth.token.requests", "outcome", "failure").count())
        .isEqualTo(2);
  }

  // ---- lockout ----

  private static final Duration FIFTEEN_MINUTES = Duration.ofMinutes(15);

  @Test
  void shouldRefuseALockedNameWithoutLookingItUpOrCheckingThePassword() {
    Instant until = NOW.plus(Duration.ofMinutes(10));
    when(throttle.lockedUntil(LoginThrottle.Scope.LOGIN, "jane", NOW))
        .thenReturn(Optional.of(until));

    assertThatThrownBy(() -> service.login(new LoginRequest("  Jane ", PASSWORD)))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.retryAfter()).isEqualTo(Duration.ofMinutes(10));
              assertThat(e.getMessage()).isEqualTo("Too many attempts. Try again later.");
            });

    verify(users, never()).findByUsernameOrEmail(any());
    verify(users, never()).authenticates(any(), any());
    verify(throttle, never()).recordHit(any(), any(), any(), anyInt(), any(), any());
    assertThat(meters.counter("identity.auth.refused", "reason", "locked").count()).isEqualTo(1);
  }

  @Test
  void shouldCountEveryFailedSignInForTheTypedNameWhetherOrNotItExists() {
    when(users.findByUsernameOrEmail(any())).thenReturn(Optional.empty());
    when(users.authenticates(any(), any())).thenReturn(false);

    assertFails(
        () -> service.login(new LoginRequest(" Ghost@Example.com ", "wrong-password-1")),
        ErrorCode.UNAUTHENTICATED);

    verify(throttle)
        .recordHit(
            LoginThrottle.Scope.LOGIN,
            "ghost@example.com",
            NOW,
            5,
            FIFTEEN_MINUTES,
            FIFTEEN_MINUTES);
  }

  @Test
  void shouldAuditTheLockOnceAndStillAnswerWithTheUsualFailure() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), any())).thenReturn(false);
    when(throttle.recordHit(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn(new LoginThrottle.Hit(true, NOW.plus(FIFTEEN_MINUTES)));

    assertThatThrownBy(() -> service.login(new LoginRequest("jane", "wrong-password-1")))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED);
              assertThat(e.getMessage()).isEqualTo("Invalid credentials.");
            });

    verify(audit).record(AuthEventType.LOGIN_FAILED, AuthOutcome.FAILURE, "jane", jane.id());
    verify(audit).record(AuthEventType.LOGIN_LOCKED, AuthOutcome.FAILURE, "jane", jane.id());
  }

  @Test
  void shouldNotAuditALockForAnUnknownNameWithTheTypedText() {
    when(users.findByUsernameOrEmail(any())).thenReturn(Optional.empty());
    when(users.authenticates(any(), any())).thenReturn(false);
    when(throttle.recordHit(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn(new LoginThrottle.Hit(true, NOW.plus(FIFTEEN_MINUTES)));

    assertFails(
        () -> service.login(new LoginRequest("pasted-a-password", "wrong-password-1")),
        ErrorCode.UNAUTHENTICATED);

    verify(audit).record(AuthEventType.LOGIN_LOCKED, AuthOutcome.FAILURE, null, null);
  }

  @Test
  void shouldForgetEarlierFailuresAfterASuccessfulSignIn() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), eq(PASSWORD))).thenReturn(true);

    service.login(new LoginRequest("jane", PASSWORD));

    verify(throttle).clear(LoginThrottle.Scope.LOGIN, "jane");
    verify(throttle, never()).recordHit(any(), any(), any(), anyInt(), any(), any());
  }

  @Test
  void shouldRefuseAPasswordResetRequestWhileTheNameIsLocked() {
    when(throttle.lockedUntil(LoginThrottle.Scope.PASSWORD_RESET, "jane", NOW))
        .thenReturn(Optional.of(NOW.plus(Duration.ofMinutes(3))));

    assertThatThrownBy(() -> service.forgotPassword(new ForgotPasswordRequest("Jane")))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.retryAfter()).isEqualTo(Duration.ofMinutes(3));
            });

    verify(users, never()).findByUsernameOrEmail(any());
    verify(resetTokens, never()).save(any());
    assertThat(meters.counter("identity.auth.refused", "reason", "throttled").count()).isEqualTo(1);
  }

  @Test
  void shouldCountPasswordResetRequestsForTheTypedNameAndRefuseTheOneThatTriggersTheLock() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(throttle.recordHit(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn(new LoginThrottle.Hit(true, NOW.plus(FIFTEEN_MINUTES)));

    assertThatThrownBy(() -> service.forgotPassword(new ForgotPasswordRequest("jane")))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.retryAfter()).isEqualTo(FIFTEEN_MINUTES);
            });

    // Three requests are allowed, so the fourth is the one that locks.
    verify(throttle)
        .recordHit(
            LoginThrottle.Scope.PASSWORD_RESET, "jane", NOW, 4, FIFTEEN_MINUTES, FIFTEEN_MINUTES);
    verify(resetTokens, never()).save(any());
    verify(audit)
        .record(AuthEventType.PASSWORD_RESET_LOCKED, AuthOutcome.FAILURE, "jane", jane.id());
  }

  @Test
  void shouldCountPasswordResetRequestsForAnUnknownNameToo() {
    when(users.findByUsernameOrEmail(any())).thenReturn(Optional.empty());

    service.forgotPassword(new ForgotPasswordRequest("Ghost"));

    verify(throttle)
        .recordHit(
            LoginThrottle.Scope.PASSWORD_RESET, "ghost", NOW, 4, FIFTEEN_MINUTES, FIFTEEN_MINUTES);
  }

  // ---- refresh ----

  private String issueRefreshToken(boolean revoked, Instant expiresAt) {
    return issueRevokedRefreshToken(revoked ? "ROTATED" : null, NOW.minusSeconds(60), expiresAt);
  }

  private String issueRevokedRefreshToken(String reason, Instant revokedAt, Instant expiresAt) {
    String raw = TokenHashUtils.randomToken();
    RefreshTokenEntity stored =
        new RefreshTokenEntity(janeEntity, TokenHashUtils.sha256(raw), expiresAt, NOW);
    if (reason != null) {
      org.springframework.test.util.ReflectionTestUtils.setField(stored, "revokedAt", revokedAt);
      org.springframework.test.util.ReflectionTestUtils.setField(stored, "revokedReason", reason);
    }
    when(refreshTokens.findByTokenHash(TokenHashUtils.sha256(raw))).thenReturn(Optional.of(stored));
    return raw;
  }

  @Test
  void shouldRotateARefreshTokenAndIssueANewPair() {
    String raw = issueRefreshToken(false, NOW.plusSeconds(60));

    TokenResponse tokens = service.refreshToken(new RefreshTokenRequest(raw));

    assertThat(tokens.refreshToken()).isNotEqualTo(raw);
    verify(refreshTokens).revoke(any(), eq(NOW), eq("ROTATED"));
    verify(refreshTokens).save(any(RefreshTokenEntity.class));
    verify(audit).record(AuthEventType.TOKEN_REFRESHED, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldKeepTheStartOfTheSessionAndNeverIssueATokenThatOutlivesIt() {
    // The session started 29 days ago: 1 day is left of its 30, less than the 7-day token life.
    Instant started = NOW.minus(Duration.ofDays(29));
    String raw = issueRefreshTokenOfSession(started);

    TokenResponse tokens = service.refreshToken(new RefreshTokenRequest(raw));

    assertThat(tokens.refreshTokenExpiresAt()).isEqualTo(started.plus(Duration.ofDays(30)));
    ArgumentCaptor<RefreshTokenEntity> saved = ArgumentCaptor.forClass(RefreshTokenEntity.class);
    verify(refreshTokens).save(saved.capture());
    assertThat(saved.getValue().getSessionStartedAt()).isEqualTo(started);
    verify(jwtTokens).generateRefreshToken(anyString(), eq(Duration.ofDays(1)));
  }

  @Test
  void shouldRefuseARefreshOnceTheSessionReachedItsAbsoluteLimit() {
    String raw = issueRefreshTokenOfSession(NOW.minus(Duration.ofDays(30)));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);

    verify(refreshTokens, never()).save(any());
    verify(refreshTokens, never()).revoke(any(), any(), any());
  }

  private String issueRefreshTokenOfSession(Instant sessionStartedAt) {
    String raw = TokenHashUtils.randomToken();
    RefreshTokenEntity stored =
        new RefreshTokenEntity(
            janeEntity,
            TokenHashUtils.sha256(raw),
            NOW.plus(Duration.ofDays(3)),
            NOW.minusSeconds(60),
            sessionStartedAt);
    when(refreshTokens.findByTokenHash(TokenHashUtils.sha256(raw))).thenReturn(Optional.of(stored));
    return raw;
  }

  @Test
  void shouldStartANewSessionAtSignInAndEndNoneBelowTheCap() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), eq(PASSWORD))).thenReturn(true);
    when(refreshTokens.findActiveIdsOldestFirst(jane.id(), NOW))
        .thenReturn(java.util.List.of(UUID.randomUUID(), UUID.randomUUID()));

    service.login(new LoginRequest("jane", PASSWORD));

    ArgumentCaptor<RefreshTokenEntity> saved = ArgumentCaptor.forClass(RefreshTokenEntity.class);
    verify(refreshTokens).save(saved.capture());
    assertThat(saved.getValue().getSessionStartedAt()).isEqualTo(NOW);
    verify(refreshTokens, never()).revoke(any(), any(), any());
  }

  @Test
  void shouldEndTheOldestSessionsWhenSigningInAtTheCap() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));
    when(users.authenticates(any(), eq(PASSWORD))).thenReturn(true);
    java.util.List<UUID> active =
        java.util.stream.Stream.generate(UUID::randomUUID).limit(11).toList();
    when(refreshTokens.findActiveIdsOldestFirst(jane.id(), NOW)).thenReturn(active);

    service.login(new LoginRequest("jane", PASSWORD));

    // 11 active, a cap of 10 and one about to start: the two oldest go.
    verify(refreshTokens).revoke(active.get(0), NOW, "EVICTED");
    verify(refreshTokens).revoke(active.get(1), NOW, "EVICTED");
    verify(refreshTokens, never()).revoke(eq(active.get(2)), any(), any());
  }

  @Test
  void shouldNotEndAnySessionWhenRefreshing() {
    String raw = issueRefreshToken(false, NOW.plusSeconds(60));

    service.refreshToken(new RefreshTokenRequest(raw));

    verify(refreshTokens, never()).findActiveIdsOldestFirst(any(), any());
  }

  @Test
  void shouldRefuseAForgedOrExpiredRefreshTokenWithoutAskingTheDatabase() {
    when(jwtTokens.parseRefreshClaims(any())).thenThrow(new JwtException("bad signature"));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest("not.a.jwt")),
        ErrorCode.UNAUTHENTICATED);

    verify(refreshTokens, never()).findByTokenHash(any());
    verify(refreshTokens, never()).save(any());
  }

  @Test
  void shouldRefuseAnUnknownRefreshToken() {
    when(refreshTokens.findByTokenHash(any())).thenReturn(Optional.empty());

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest("nope")), ErrorCode.UNAUTHENTICATED);
    verify(refreshTokens, never()).save(any());
  }

  @Test
  void shouldRefuseAnExpiredRefreshTokenWithoutRevokingAnythingElse() {
    String raw = issueRefreshToken(false, NOW);

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);
    verify(refreshTokens, never()).revokeAllActiveForUser(any(), any(), any());
  }

  @Test
  void shouldTreatAReusedRefreshTokenAsTheftAndEndEverySession() {
    String raw = issueRefreshToken(true, NOW.plusSeconds(60));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);

    verify(refreshTokens).revokeAllActiveForUser(jane.id(), NOW, "REUSE");
    verify(audit)
        .record(AuthEventType.REFRESH_REUSE_DETECTED, AuthOutcome.FAILURE, "jane", jane.id());
    verify(refreshTokens, never()).save(any());
  }

  @Test
  void shouldOnlyRefuseARetryOfAJustRotatedToken() {
    String raw = issueRevokedRefreshToken("ROTATED", NOW.minusSeconds(3), NOW.plusSeconds(60));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);

    verify(refreshTokens, never()).revokeAllActiveForUser(any(), any(), any());
    verify(audit, never()).record(eq(AuthEventType.REFRESH_REUSE_DETECTED), any(), any(), any());
  }

  @Test
  void shouldNotTreatATokenRevokedByLogoutOrResetAsTheft() {
    for (String reason : new String[] {"LOGOUT", "RESET", "REUSE"}) {
      String raw = issueRevokedRefreshToken(reason, NOW.minusSeconds(3600), NOW.plusSeconds(60));

      assertFails(
          () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);
    }
    verify(refreshTokens, never()).revokeAllActiveForUser(any(), any(), any());
  }

  @Test
  void shouldCheckExpiryBeforeReuseSoAnOldStolenTokenCannotKeepKillingSessions() {
    String raw = issueRevokedRefreshToken("ROTATED", NOW.minusSeconds(3600), NOW.minusSeconds(1));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);

    verify(refreshTokens, never()).revokeAllActiveForUser(any(), any(), any());
  }

  @Test
  void shouldRefuseWhenAnotherRequestUsedTheTokenFirst() {
    String raw = issueRefreshToken(false, NOW.plusSeconds(60));
    when(refreshTokens.revoke(any(), any(), any())).thenReturn(0);

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);
    verify(refreshTokens, never()).save(any());
  }

  @Test
  void shouldRefuseARefreshTokenOfADisabledUser() {
    org.springframework.test.util.ReflectionTestUtils.setField(janeEntity, "enabled", false);
    String raw = issueRefreshToken(false, NOW.plusSeconds(60));

    assertFails(
        () -> service.refreshToken(new RefreshTokenRequest(raw)), ErrorCode.UNAUTHENTICATED);
  }

  // ---- forgot password ----

  @Test
  void shouldAnswerTheSameForAnUnknownAccountAndCreateNothing() {
    when(users.findByUsernameOrEmail("ghost")).thenReturn(Optional.empty());

    ForgotPasswordResponse response = service.forgotPassword(new ForgotPasswordRequest("ghost"));

    assertThat(response.message())
        .isEqualTo("If the account exists, a password reset has been started.");
    assertThat(response.resetToken()).isNull();
    verify(resetTokens, never()).save(any());
  }

  @Test
  void shouldReturnTheTokenAndStoreOnlyItsHash() {
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(jane));

    ForgotPasswordResponse response = service.forgotPassword(new ForgotPasswordRequest("jane"));

    assertThat(response.resetToken()).hasSize(64);
    assertThat(response.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    ArgumentCaptor<PasswordResetTokenEntity> stored =
        ArgumentCaptor.forClass(PasswordResetTokenEntity.class);
    verify(resetTokens).invalidateAllForUser(jane.id(), NOW);
    verify(resetTokens).save(stored.capture());
    assertThat(stored.getValue().getTokenHash())
        .isEqualTo(TokenHashUtils.sha256(response.resetToken()))
        .isNotEqualTo(response.resetToken());
    assertThat(stored.getValue().getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    verify(audit)
        .record(AuthEventType.PASSWORD_RESET_REQUESTED, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldNotStartAResetForADisabledAccount() {
    AppUser disabled =
        new AppUser(
            jane.id(),
            "jane",
            "jane@example.com",
            "Jane",
            "hash",
            null,
            false,
            Set.of(Role.AGENT),
            NOW,
            "system");
    when(users.findByUsernameOrEmail("jane")).thenReturn(Optional.of(disabled));

    service.forgotPassword(new ForgotPasswordRequest("jane"));

    verify(resetTokens, never()).save(any());
  }

  // ---- reset password ----

  private String issueResetToken(boolean used, Instant expiresAt) {
    String raw = TokenHashUtils.randomToken();
    PasswordResetTokenEntity stored =
        new PasswordResetTokenEntity(janeEntity, TokenHashUtils.sha256(raw), expiresAt, NOW);
    if (used) {
      org.springframework.test.util.ReflectionTestUtils.setField(stored, "usedAt", NOW);
    }
    when(resetTokens.findByTokenHash(TokenHashUtils.sha256(raw))).thenReturn(Optional.of(stored));
    return raw;
  }

  @Test
  void shouldResetThePasswordAndEndEverySession() {
    String raw = issueResetToken(false, NOW.plusSeconds(60));

    var response = service.resetPassword(new ResetPasswordRequest(raw, "a-brand-new-password"));

    assertThat(response.message()).contains("reset successfully");
    verify(users).changePasswordHash(jane.id(), "new-hash");
    verify(refreshTokens).revokeAllActiveForUser(jane.id(), NOW, "RESET");
    verify(audit).record(AuthEventType.PASSWORD_RESET, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldRefuseAnUnknownUsedOrExpiredResetToken() {
    when(resetTokens.findByTokenHash(any())).thenReturn(Optional.empty());
    String used = issueResetToken(true, NOW.plusSeconds(60));
    String expired = issueResetToken(false, NOW);

    for (String token : new String[] {"unknown", used, expired}) {
      assertFails(
          () -> service.resetPassword(new ResetPasswordRequest(token, "a-brand-new-password")),
          ErrorCode.VALIDATION_ERROR);
    }
    verify(users, never()).changePasswordHash(any(), any());
  }

  @Test
  void shouldRefuseAResetTokenThatAnotherRequestJustUsed() {
    String raw = issueResetToken(false, NOW.plusSeconds(60));
    when(resetTokens.markUsed(any(), any())).thenReturn(0);

    assertFails(
        () -> service.resetPassword(new ResetPasswordRequest(raw, "a-brand-new-password")),
        ErrorCode.VALIDATION_ERROR);
    verify(users, never()).changePasswordHash(any(), any());
  }

  // ---- logout ----

  @Test
  void shouldRevokeTheRefreshTokenOnLogout() {
    String raw = issueRefreshToken(false, NOW.plusSeconds(60));

    var response = service.logout(new LogoutRequest(raw));

    assertThat(response.message()).isEqualTo("Logout completed successfully");
    verify(refreshTokens).revoke(any(), eq(NOW), eq("LOGOUT"));
    verify(audit).record(AuthEventType.LOGGED_OUT, AuthOutcome.SUCCESS, "jane", jane.id());
  }

  @Test
  void shouldSucceedOnLogoutOfAnUnknownToken() {
    when(refreshTokens.findByTokenHash(any())).thenReturn(Optional.empty());

    assertThat(service.logout(new LogoutRequest("unknown")).message())
        .isEqualTo("Logout completed successfully");
    verify(refreshTokens, never()).revoke(any(), any(), any());
  }
}
