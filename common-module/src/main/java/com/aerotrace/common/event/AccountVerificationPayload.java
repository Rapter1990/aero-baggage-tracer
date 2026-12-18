package com.aerotrace.common.event;

import java.time.Instant;

/**
 * Payload of {@link Topics#ACCOUNT_VERIFICATION} (schema revision 1): a new account must prove its
 * email address, and the consumer sends the mail.
 *
 * <p>It holds a personal address and a secret, so it is never logged, never stored by a consumer
 * and never copied to a dead letter ({@link #toString()} is redacted).
 *
 * @param email the address to send to (lower case)
 * @param verificationToken the one-time secret that goes into the mail
 * @param expiresAt when the token stops working
 */
public record AccountVerificationPayload(
    String email, String verificationToken, Instant expiresAt) {

  @Override
  public String toString() {
    return "AccountVerificationPayload[redacted]";
  }
}
