package com.aerotrace.identity.auth;

import com.aerotrace.common.error.ApiException;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.security.Role;
import com.aerotrace.identity.audit.AuthAuditLog;
import com.aerotrace.identity.audit.AuthEventType;
import com.aerotrace.identity.audit.AuthOutcome;
import com.aerotrace.identity.constant.ApiMessages;
import com.aerotrace.identity.constant.AuthConstants;
import com.aerotrace.identity.constant.MetricNames;
import com.aerotrace.identity.constant.SecurityConstants;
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
import com.aerotrace.identity.model.dto.response.LogoutResponse;
import com.aerotrace.identity.model.dto.response.MessageResponse;
import com.aerotrace.identity.model.dto.response.RegisteredUserResponse;
import com.aerotrace.identity.model.dto.response.RegistrationAcceptedResponse;
import com.aerotrace.identity.model.dto.response.TokenResponse;
import com.aerotrace.identity.model.entity.EmailVerificationTokenEntity;
import com.aerotrace.identity.model.entity.PasswordResetTokenEntity;
import com.aerotrace.identity.model.entity.RefreshTokenEntity;
import com.aerotrace.identity.model.mapper.IdentityMapper;
import com.aerotrace.identity.policy.AuthorizationPolicy;
import com.aerotrace.identity.policy.Permission;
import com.aerotrace.identity.repository.AppUserRepository;
import com.aerotrace.identity.repository.EmailVerificationTokenRepository;
import com.aerotrace.identity.repository.PasswordResetTokenRepository;
import com.aerotrace.identity.repository.RefreshTokenRepository;
import com.aerotrace.identity.security.jwt.JwtTokenService;
import com.aerotrace.identity.user.UserService;
import com.aerotrace.identity.util.TokenHashUtils;
import com.aerotrace.identity.verification.VerificationMailer;
import com.aerotrace.identity.verification.VerificationProperties;
import io.jsonwebtoken.JwtException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Registration, sign-in, token refresh, password reset and sign-out.
 *
 * <p>Design rules, all of them about not helping an attacker:
 *
 * <ul>
 *   <li>A failed sign-in always looks the same (unknown user, wrong password, disabled account),
 *       takes the same work, and is audited.
 *   <li>A refresh token is a signed JWT (for its own audience), a reset token is random; both are
 *       stored only as hashes and used once. Presenting a refresh token that was rotated away a
 *       while ago is treated as theft and revokes every session of that user; a retry within
 *       seconds, or a token revoked by logout, is only refused.
 *   <li>A passenger registration answers the same whether the username or email was free or taken,
 *       and does the same work. A staff account is created by an ADMIN, who is told about a clash.
 *   <li>A session ends at an absolute limit after its sign-in, however often it is refreshed, and a
 *       user holds only a few at a time (the oldest is ended first).
 *   <li>Asking for a password reset returns the same message whether or not the account exists (but
 *       only an existing account gets a token).
 *   <li>Nothing secret is logged, counted or put in a span: only the outcome is a metric label.
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class AuthService {

  private final UserService users;
  private final AppUserRepository userRepository;
  private final RefreshTokenRepository refreshTokens;
  private final PasswordResetTokenRepository resetTokens;
  private final JwtTokenService jwtTokens;
  private final AuthorizationPolicy policy;
  private final AuthAuditLog audit;
  private final LoginThrottle throttle;
  private final AuthProperties properties;
  private final IdentityMapper mapper;
  private final MeterRegistry meters;
  private final Clock clock;
  private final TransactionOperations transactions;
  private final EmailVerificationTokenRepository verificationTokens;
  private final VerificationProperties verification;
  private final VerificationMailer mailer;

  /**
   * Who is calling: anonymous, or a signed-in user. The roles are the ones in the access token,
   * which can be older than the database; they are not trusted for creating staff.
   */
  public record Caller(boolean authenticated, UUID userId, Set<Role> roles) {
    public Caller {
      roles = Set.copyOf(roles);
    }

    public static Caller anonymous() {
      return new Caller(false, null, Set.of());
    }
  }

  /** Whether a request asks for a passenger account, which anyone may register. */
  public static boolean isPassengerRegistration(RegisterRequest request) {
    return request.role() == null || request.role() == Role.PASSENGER;
  }

  /**
   * Registers a passenger. The answer is the same whether the account was created or the username
   * or email was already taken (nothing is changed then). A new account cannot sign in until its
   * address is proven with the token in a mail, so signing in afterwards does not tell whether the
   * name was free either; only the owner of the address learns, from the mail.
   */
  public RegistrationAcceptedResponse registerPassenger(RegisterRequest request) {
    Optional<AppUser> created =
        users.createIfAbsent(
            request.username(),
            request.email(),
            request.fullName(),
            request.password(),
            Set.of(Role.PASSENGER),
            !verification.required());
    if (created.isPresent()) {
      audit.record(
          AuthEventType.USER_REGISTERED,
          AuthOutcome.SUCCESS,
          created.get().username(),
          created.get().id());
      if (verification.required()) {
        startVerification(created.get().id(), throttleKey(request.email()));
      }
    } else {
      // Not the typed name: it is someone else's, and the audit trail is read by staff.
      audit.record(AuthEventType.REGISTRATION_IGNORED, AuthOutcome.FAILURE, null, null);
    }
    return new RegistrationAcceptedResponse(ApiMessages.REGISTRATION_ACCEPTED);
  }

  /** Makes a token for the account and hands it to the mailer; earlier tokens stop working. */
  private void startVerification(UUID userId, String email) {
    Instant now = clock.instant();
    Instant expiresAt = now.plus(verification.tokenTtl());
    String token = TokenHashUtils.randomToken();
    verificationTokens.invalidateAllForUser(userId, now);
    verificationTokens.save(
        new EmailVerificationTokenEntity(
            userRepository.getReferenceById(userId), TokenHashUtils.sha256(token), expiresAt, now));
    mailer.send(userId, email, token, expiresAt);
  }

  /** Proves an address with the token of the mail (once) and lets the account sign in. */
  public MessageResponse verifyEmail(VerifyEmailRequest request) {
    return transactions.execute(status -> applyVerification(request.verificationToken()));
  }

  private MessageResponse applyVerification(String token) {
    Instant now = clock.instant();
    EmailVerificationTokenEntity stored =
        verificationTokens
            .findByTokenHash(TokenHashUtils.sha256(token))
            .orElseThrow(AuthService::invalidVerificationToken);
    AppUser user = mapper.toDomain(stored.getUser());
    if (stored.isUsed() || stored.isExpired(now)) {
      throw invalidVerificationToken();
    }
    if (verificationTokens.markUsed(stored.getId(), now) == 0) {
      throw invalidVerificationToken();
    }
    users.markEmailVerified(user.id());
    audit.record(AuthEventType.EMAIL_VERIFIED, AuthOutcome.SUCCESS, user.username(), user.id());
    return new MessageResponse(ApiMessages.EMAIL_VERIFIED);
  }

  /**
   * Sends the verification mail again, when the account exists and still needs it. The answer is
   * the same in every case, and requests are counted per typed name (known or not) like password
   * reset requests, so the counting cannot be used to find accounts either.
   */
  public MessageResponse resendVerification(ResendVerificationRequest request) {
    String key = throttleKey(request.usernameOrEmail());
    Instant now = clock.instant();
    Optional<Instant> lockedUntil =
        throttle.lockedUntil(LoginThrottle.Scope.VERIFICATION_RESEND, key, now);
    if (lockedUntil.isPresent()) {
      throw refused(MetricNames.REASON_THROTTLED, lockedUntil.get(), now);
    }
    LoginThrottle.Hit hit =
        throttle.recordHit(
            LoginThrottle.Scope.VERIFICATION_RESEND,
            key,
            now,
            properties.maxPasswordResetRequests() + 1,
            properties.passwordResetRequestWindow(),
            properties.passwordResetRequestWindow());
    if (hit.lockedNow()) {
      throw refused(MetricNames.REASON_THROTTLED, hit.lockedUntil(), now);
    }
    users
        .findUnverified(request.usernameOrEmail())
        .ifPresent(
            account -> {
              transactions.executeWithoutResult(
                  status -> startVerification(account.id(), account.email()));
              audit.record(
                  AuthEventType.VERIFICATION_RESENT, AuthOutcome.SUCCESS, null, account.id());
            });
    return new MessageResponse(ApiMessages.VERIFICATION_RESEND_ACCEPTED);
  }

  /**
   * Registers a staff account for a caller who may manage users. The caller's current roles and
   * enabled flag are read from the database: a token can be 15 minutes old, and an admin who was
   * demoted or disabled since must not create accounts with it.
   */
  public RegisteredUserResponse registerStaff(RegisterRequest request, Caller caller) {
    if (!caller.authenticated()) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED, ApiMessages.AUTHENTICATION_REQUIRED);
    }
    boolean allowed =
        caller.userId() != null
            && users
                .findById(caller.userId())
                .filter(AppUser::enabled)
                .filter(current -> policy.isAllowed(Permission.USER_MANAGE, current.roles()))
                .isPresent();
    if (!allowed) {
      throw new ApiException(ErrorCode.ACCESS_DENIED, ApiMessages.INSUFFICIENT_PERMISSIONS);
    }
    AppUser created =
        users.create(
            request.username(),
            request.email(),
            request.fullName(),
            request.password(),
            Set.of(request.role()));
    audit.record(
        AuthEventType.USER_REGISTERED, AuthOutcome.SUCCESS, created.username(), created.id());
    return mapper.toRegisteredUserResponse(created);
  }

  /**
   * Checks the credentials and issues an access token and a refresh token.
   *
   * <p>A typed name with too many recent failures is locked for a limited time: it is refused with
   * a 429 before anything is looked up or hashed, even with the right password, and whether or not
   * the account exists. The wrong attempt that causes the lock still gets the usual 401.
   */
  public TokenResponse login(LoginRequest request) {
    String key = throttleKey(request.usernameOrEmail());
    Instant now = clock.instant();
    Optional<Instant> lockedUntil = throttle.lockedUntil(LoginThrottle.Scope.LOGIN, key, now);
    if (lockedUntil.isPresent()) {
      throw refused(MetricNames.REASON_LOCKED, lockedUntil.get(), now);
    }
    Optional<AppUser> found = users.findByUsernameOrEmail(request.usernameOrEmail());
    if (!users.authenticates(found, request.password())) {
      // The typed text is only kept when it names a real account: people paste passwords and
      // email addresses into that box, and the audit trail can never be cleaned up.
      String username = found.map(AppUser::username).orElse(null);
      UUID userId = found.map(AppUser::id).orElse(null);
      audit.record(AuthEventType.LOGIN_FAILED, AuthOutcome.FAILURE, username, userId);
      count(MetricNames.OUTCOME_FAILURE);
      LoginThrottle.Hit hit =
          throttle.recordHit(
              LoginThrottle.Scope.LOGIN,
              key,
              now,
              properties.maxFailedLogins(),
              properties.failureWindow(),
              properties.lockoutDuration());
      if (hit.lockedNow()) {
        audit.record(AuthEventType.LOGIN_LOCKED, AuthOutcome.FAILURE, username, userId);
      }
      throw new ApiException(ErrorCode.UNAUTHENTICATED, ApiMessages.INVALID_CREDENTIALS);
    }
    AppUser user = found.get();
    throttle.clear(LoginThrottle.Scope.LOGIN, key);
    // Making room and storing the new token succeed or fail together. Two sign-ins at the same
    // moment make room one after the other (the user row is locked).
    TokenResponse tokens = transactions.execute(status -> issueTokens(user, now, true));
    audit.record(AuthEventType.TOKEN_ISSUED, AuthOutcome.SUCCESS, user.username(), user.id());
    count(MetricNames.OUTCOME_SUCCESS);
    return tokens;
  }

  /**
   * Exchanges a refresh token for a new pair. The old token is revoked. If it was already revoked,
   * someone is replaying a stolen or copied token: every session of that user is ended.
   *
   * <p>No rollback on the failure paths, so the revocation done before the error is kept.
   */
  @Transactional(noRollbackFor = ApiException.class)
  public TokenResponse refreshToken(RefreshTokenRequest request) {
    Instant now = clock.instant();
    // A forged, foreign or expired token is refused before the database is asked about it.
    try {
      jwtTokens.parseRefreshClaims(request.refreshToken());
    } catch (JwtException | IllegalArgumentException e) {
      throw invalidRefreshToken();
    }
    RefreshTokenEntity stored =
        refreshTokens
            .findByTokenHash(TokenHashUtils.sha256(request.refreshToken()))
            .orElseThrow(AuthService::invalidRefreshToken);
    AppUser user = mapper.toDomain(stored.getUser());

    if (stored.isExpired(now) || !user.enabled()) {
      throw invalidRefreshToken();
    }
    Instant sessionEnd = stored.getSessionStartedAt().plus(properties.sessionMaxLifetime());
    if (!now.isBefore(sessionEnd)) {
      // The session reached its absolute limit: only a new sign-in starts another.
      throw invalidRefreshToken();
    }
    if (stored.isRevoked()) {
      boolean rotatedLongAgo =
          AuthConstants.REVOKED_ROTATED.equals(stored.getRevokedReason())
              && stored.getRevokedAt().plus(AuthConstants.REFRESH_REUSE_GRACE).isBefore(now);
      if (rotatedLongAgo) {
        // A token that was already exchanged is back: a copy of it is in someone else's hands.
        refreshTokens.revokeAllActiveForUser(user.id(), now, AuthConstants.REVOKED_REUSE);
        audit.record(
            AuthEventType.REFRESH_REUSE_DETECTED, AuthOutcome.FAILURE, user.username(), user.id());
      }
      // Logged out, reset, or rotated moments ago (a retry or a second tab): refused, no more.
      throw invalidRefreshToken();
    }
    if (refreshTokens.revoke(stored.getId(), now, AuthConstants.REVOKED_ROTATED) == 0) {
      // Another request used this token between our read and our update.
      throw invalidRefreshToken();
    }
    TokenResponse tokens = issueTokens(user, stored.getSessionStartedAt(), false);
    audit.record(AuthEventType.TOKEN_REFRESHED, AuthOutcome.SUCCESS, user.username(), user.id());
    return tokens;
  }

  /**
   * Starts a password reset. The reset token is returned in the answer. The message is the same
   * whether or not the account exists, but only an existing account gets a token.
   *
   * <p>Requests are counted per typed name, known or not. After {@code maxPasswordResetRequests}
   * the next one (and everything for a while after it) is refused with a 429. The counting is done
   * outside the transaction that creates the token, so a refusal does not roll the count back.
   */
  public ForgotPasswordResponse forgotPassword(ForgotPasswordRequest request) {
    String key = throttleKey(request.usernameOrEmail());
    Instant now = clock.instant();
    Optional<Instant> lockedUntil =
        throttle.lockedUntil(LoginThrottle.Scope.PASSWORD_RESET, key, now);
    if (lockedUntil.isPresent()) {
      throw refused(MetricNames.REASON_THROTTLED, lockedUntil.get(), now);
    }
    // The limit-th request is answered; the one after it starts the lock.
    LoginThrottle.Hit hit =
        throttle.recordHit(
            LoginThrottle.Scope.PASSWORD_RESET,
            key,
            now,
            properties.maxPasswordResetRequests() + 1,
            properties.passwordResetRequestWindow(),
            properties.passwordResetRequestWindow());
    if (hit.lockedNow()) {
      Optional<AppUser> account = users.findByUsernameOrEmail(request.usernameOrEmail());
      audit.record(
          AuthEventType.PASSWORD_RESET_LOCKED,
          AuthOutcome.FAILURE,
          account.map(AppUser::username).orElse(null),
          account.map(AppUser::id).orElse(null));
      throw refused(MetricNames.REASON_THROTTLED, hit.lockedUntil(), now);
    }
    return transactions.execute(status -> startPasswordReset(request));
  }

  private ForgotPasswordResponse startPasswordReset(ForgotPasswordRequest request) {
    Optional<AppUser> found =
        users.findByUsernameOrEmail(request.usernameOrEmail()).filter(AppUser::enabled);
    if (found.isEmpty()) {
      return new ForgotPasswordResponse(ApiMessages.PASSWORD_RESET_STARTED, null, null);
    }
    AppUser user = found.get();
    Instant now = clock.instant();
    Instant expiresAt = now.plus(properties.passwordResetTtl());
    String token = TokenHashUtils.randomToken();

    resetTokens.invalidateAllForUser(user.id(), now);
    resetTokens.save(
        new PasswordResetTokenEntity(
            userRepository.getReferenceById(user.id()),
            TokenHashUtils.sha256(token),
            expiresAt,
            now));
    audit.record(
        AuthEventType.PASSWORD_RESET_REQUESTED, AuthOutcome.SUCCESS, user.username(), user.id());

    return new ForgotPasswordResponse(ApiMessages.PASSWORD_RESET_STARTED, token, expiresAt);
  }

  /**
   * Sets a new password with a reset token (once) and ends every session of the user. The password
   * is hashed before the transaction opens, so the slow hash does not hold a connection or a lock.
   */
  public LogoutResponse resetPassword(ResetPasswordRequest request) {
    users.requireFitsBcrypt(request.newPassword());
    String newHash = users.encode(request.newPassword());
    return transactions.execute(status -> applyReset(request.resetToken(), newHash));
  }

  private LogoutResponse applyReset(String resetToken, String newHash) {
    Instant now = clock.instant();
    PasswordResetTokenEntity stored =
        resetTokens
            .findByTokenHash(TokenHashUtils.sha256(resetToken))
            .orElseThrow(AuthService::invalidResetToken);
    AppUser user = mapper.toDomain(stored.getUser());

    if (stored.isUsed() || stored.isExpired(now) || !user.enabled()) {
      throw invalidResetToken();
    }
    if (resetTokens.markUsed(stored.getId(), now) == 0) {
      throw invalidResetToken();
    }
    users.changePasswordHash(user.id(), newHash);
    refreshTokens.revokeAllActiveForUser(user.id(), now, AuthConstants.REVOKED_RESET);
    audit.record(AuthEventType.PASSWORD_RESET, AuthOutcome.SUCCESS, user.username(), user.id());
    return new LogoutResponse(ApiMessages.PASSWORD_RESET_DONE);
  }

  /** Revokes a refresh token. Unknown or already revoked tokens are not an error. */
  @Transactional
  public LogoutResponse logout(LogoutRequest request) {
    refreshTokens
        .findByTokenHash(TokenHashUtils.sha256(request.refreshToken()))
        .ifPresent(
            stored -> {
              AppUser user = mapper.toDomain(stored.getUser());
              if (refreshTokens.revoke(
                      stored.getId(), clock.instant(), AuthConstants.REVOKED_LOGOUT)
                  == 1) {
                audit.record(
                    AuthEventType.LOGGED_OUT, AuthOutcome.SUCCESS, user.username(), user.id());
              }
            });
    return new LogoutResponse(ApiMessages.LOGOUT_DONE);
  }

  /**
   * Issues a pair for a session that started at {@code sessionStartedAt}. A refresh token never
   * outlives the absolute limit of its session. A new sign-in first makes room: past the cap of
   * active sessions, the oldest ones are ended.
   */
  private TokenResponse issueTokens(AppUser user, Instant sessionStartedAt, boolean newSession) {
    Instant now = clock.instant();
    if (newSession) {
      endOldestSessionsToFit(user, now);
    }
    List<String> roles = user.roles().stream().map(Role::name).sorted().toList();
    String accessToken = jwtTokens.generateToken(user.id().toString(), roles, user.passengerRef());
    Instant refreshExpiresAt = now.plus(properties.refreshTokenTtl());
    Instant sessionEnd = sessionStartedAt.plus(properties.sessionMaxLifetime());
    if (sessionEnd.isBefore(refreshExpiresAt)) {
      refreshExpiresAt = sessionEnd;
    }
    String refreshToken =
        jwtTokens.generateRefreshToken(
            user.id().toString(),
            max(Duration.between(now, refreshExpiresAt), Duration.ofSeconds(1)));
    refreshTokens.save(
        new RefreshTokenEntity(
            userRepository.getReferenceById(user.id()),
            TokenHashUtils.sha256(refreshToken),
            refreshExpiresAt,
            now,
            sessionStartedAt));
    return new TokenResponse(
        accessToken,
        refreshToken,
        SecurityConstants.TOKEN_TYPE,
        now,
        now.plus(jwtTokens.ttl()),
        refreshExpiresAt,
        roles);
  }

  private static Duration max(Duration a, Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  /** Ends the oldest sessions so that, with the one about to start, the cap is not passed. */
  private void endOldestSessionsToFit(AppUser user, Instant now) {
    userRepository.lockById(user.id());
    List<UUID> active = refreshTokens.findActiveIdsOldestFirst(user.id(), now);
    int excess = active.size() - (properties.maxActiveSessions() - 1);
    for (int i = 0; i < excess; i++) {
      refreshTokens.revoke(active.get(i), now, AuthConstants.REVOKED_EVICTED);
    }
  }

  /** The typed name as the counters know it: trimmed and lower case, like the account lookup. */
  private static String throttleKey(String usernameOrEmail) {
    return usernameOrEmail.trim().toLowerCase(Locale.ROOT);
  }

  /** A 429 that says when to come back, counted by reason (never by name). */
  private ApiException refused(String reason, Instant lockedUntil, Instant now) {
    meters.counter(MetricNames.AUTH_REFUSED, MetricNames.TAG_REASON, reason).increment();
    return ApiException.rateLimited(
        ApiMessages.TOO_MANY_ATTEMPTS, Duration.between(now, lockedUntil));
  }

  private static ApiException invalidRefreshToken() {
    return new ApiException(ErrorCode.UNAUTHENTICATED, ApiMessages.INVALID_REFRESH_TOKEN);
  }

  private static ApiException invalidVerificationToken() {
    return new ApiException(ErrorCode.VALIDATION_ERROR, ApiMessages.INVALID_VERIFICATION_TOKEN);
  }

  private static ApiException invalidResetToken() {
    return new ApiException(ErrorCode.VALIDATION_ERROR, ApiMessages.INVALID_RESET_TOKEN);
  }

  private void count(String outcome) {
    meters.counter(MetricNames.TOKEN_REQUESTS, MetricNames.TAG_OUTCOME, outcome).increment();
  }
}
