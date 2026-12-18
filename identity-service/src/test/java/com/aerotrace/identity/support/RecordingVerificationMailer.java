package com.aerotrace.identity.support;

import com.aerotrace.identity.verification.VerificationMailer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.stereotype.Component;

/**
 * Stands in for the Kafka mailer in the tests: remembers what would have been mailed, so a test can
 * read the token the way a user reads it from the mail.
 */
@Component
public class RecordingVerificationMailer implements VerificationMailer {

  /** One mail that would have been sent. */
  public record Mail(UUID userId, String email, String token, Instant expiresAt) {}

  private final List<Mail> sent = new CopyOnWriteArrayList<>();

  @Override
  public void send(UUID userId, String email, String token, Instant expiresAt) {
    sent.add(new Mail(userId, email, token, expiresAt));
  }

  public List<Mail> sent() {
    return List.copyOf(sent);
  }

  /** The newest token mailed to this address, or null. */
  public String lastTokenFor(String email) {
    for (int i = sent.size() - 1; i >= 0; i--) {
      if (sent.get(i).email().equals(email)) {
        return sent.get(i).token();
      }
    }
    return null;
  }

  public int countFor(String email) {
    return (int) sent.stream().filter(mail -> mail.email().equals(email)).count();
  }
}
