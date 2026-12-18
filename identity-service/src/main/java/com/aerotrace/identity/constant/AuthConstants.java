package com.aerotrace.identity.constant;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** Settings of the refresh-token and password-reset flows. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class AuthConstants {

  public static final String PROPERTY_PREFIX = "aerotrace.identity.auth";

  public static final String DEFAULT_REFRESH_TOKEN_TTL = "7d";
  public static final String DEFAULT_PASSWORD_RESET_TTL = "15m";

  /** A session ends this long after the sign-in that started it, however often it is refreshed. */
  public static final String DEFAULT_SESSION_MAX_LIFETIME = "30d";

  /** Sessions (active refresh tokens) one user can have at the same time. */
  public static final String DEFAULT_MAX_ACTIVE_SESSIONS = "10";

  /** A refresh or reset token is 48 random bytes (384 bits), base64url without padding. */
  public static final int RANDOM_TOKEN_BYTES = 48;

  /**
   * A just-rotated refresh token presented again within this time is a client retry or a second
   * tab, not theft: it is refused, but the user's sessions are left alone.
   */
  public static final java.time.Duration REFRESH_REUSE_GRACE = java.time.Duration.ofSeconds(10);

  /** Why a refresh token was revoked. */
  public static final String REVOKED_ROTATED = "ROTATED";

  public static final String REVOKED_LOGOUT = "LOGOUT";
  public static final String REVOKED_RESET = "RESET";
  public static final String REVOKED_REUSE = "REUSE";

  /** The oldest session of a user, ended because the user went past the cap of active ones. */
  public static final String REVOKED_EVICTED = "EVICTED";

  /** Expired token rows are kept this long (for diagnosis), then deleted. */
  public static final java.time.Duration TOKEN_RETENTION = java.time.Duration.ofDays(1);

  public static final String DEFAULT_PURGE_INTERVAL = "1h";

  /** Failed sign-ins for one typed name within the window that lock it. */
  public static final String DEFAULT_MAX_FAILED_LOGINS = "5";

  public static final String DEFAULT_LOCKOUT_DURATION = "15m";
  public static final String DEFAULT_FAILURE_WINDOW = "15m";

  /** Password reset requests for one typed name within the window that are answered; more lock. */
  public static final String DEFAULT_MAX_RESET_REQUESTS = "3";

  public static final String DEFAULT_RESET_REQUEST_WINDOW = "15m";

  /** Counter rows that stopped changing this long ago (and are not locked) are deleted. */
  public static final java.time.Duration THROTTLE_RETENTION = java.time.Duration.ofDays(1);

  /** How long a caller refused because every hashing slot was busy is told to wait. */
  public static final java.time.Duration BUSY_RETRY_AFTER = java.time.Duration.ofSeconds(1);

  public static final String TOKEN_HASH_ALGORITHM = "SHA-256";

  /** An unverified account is deleted this long after its verification token expired. */
  public static final java.time.Duration UNVERIFIED_GRACE = java.time.Duration.ofDays(1);

  public static final String STATUS_ACTIVE = "ACTIVE";
  public static final String STATUS_DISABLED = "DISABLED";
}
