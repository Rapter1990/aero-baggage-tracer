package com.aerotrace.notification.delivery;

import java.time.Instant;

/**
 * Sends the mail that proves an email address. It is called from the consumer of {@code
 * identity.account.verification.v1}; a failure (any exception) makes the consumer retry and then
 * dead-letter the event, without the address or the token.
 *
 * <p>The mail holds a one-time secret: an implementation must not log it, store it or put it in a
 * metric. Sending it twice is harmless (the later token replaces the earlier only if the account
 * asked again; both work until used), so delivery is at least once.
 */
public interface MailProvider {

  /**
   * Sends one verification mail.
   *
   * @param email the address to send to
   * @param token the secret that goes into the link of the mail
   * @param expiresAt when the token stops working
   */
  void sendVerification(String email, String token, Instant expiresAt);
}
