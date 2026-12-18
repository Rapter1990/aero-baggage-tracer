package com.aerotrace.identity.auth;

import com.aerotrace.identity.constant.AuthConstants;
import com.aerotrace.identity.repository.PasswordResetTokenRepository;
import com.aerotrace.identity.repository.RefreshTokenRepository;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes refresh and password reset tokens that expired a while ago, so the tables do not grow
 * without bound. Several instances can run it at once: the deletes are idempotent.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class TokenPurgeJob {

  private final RefreshTokenRepository refreshTokens;
  private final PasswordResetTokenRepository resetTokens;
  private final LoginThrottle throttle;
  private final com.aerotrace.identity.repository.AppUserRepository users;
  private final com.aerotrace.identity.verification.VerificationProperties verification;
  private final Clock clock;

  @Scheduled(
      fixedDelayString =
          "${aerotrace.identity.auth.purge-interval:" + AuthConstants.DEFAULT_PURGE_INTERVAL + "}",
      initialDelayString =
          "${aerotrace.identity.auth.purge-interval:" + AuthConstants.DEFAULT_PURGE_INTERVAL + "}")
  void purge() {
    Instant now = clock.instant();
    Instant cutoff = now.minus(AuthConstants.TOKEN_RETENTION);
    int refresh = refreshTokens.deleteExpiredBefore(cutoff);
    int reset = resetTokens.deleteExpiredBefore(cutoff);
    int counters = throttle.purge(now.minus(AuthConstants.THROTTLE_RETENTION), now);
    // An account that never proved its address gives its username and email back.
    int unverified =
        users.deleteUnverifiedCreatedBefore(
            now.minus(verification.tokenTtl()).minus(AuthConstants.UNVERIFIED_GRACE));
    if (unverified > 0) {
      log.info("Deleted {} accounts that never verified their address", unverified);
    }
    if (refresh + reset + counters > 0) {
      log.info(
          "Purged {} refresh tokens, {} password reset tokens and {} attempt counters",
          refresh,
          reset,
          counters);
    }
  }
}
