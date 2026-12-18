package com.aerotrace.identity.verification;

import java.time.Instant;
import java.util.UUID;

/**
 * Hands a verification token to whatever sends the mail. It must not block the caller and must not
 * throw: a mail that could not be handed over is repaired by asking for it again (resend).
 */
public interface VerificationMailer {

  void send(UUID userId, String email, String token, Instant expiresAt);
}
