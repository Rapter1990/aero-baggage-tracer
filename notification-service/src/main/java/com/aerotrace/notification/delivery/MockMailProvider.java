package com.aerotrace.notification.delivery;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The only mail channel in this slice: it accepts the mail and sends nothing (an SMTP provider
 * replaces it later, behind {@link MailProvider}). It never logs or keeps the address or the token.
 * Tests can make it fail, or look at what it was given through {@link #onSend}.
 */
@Component
public class MockMailProvider implements MailProvider {

  /** What a send was given, for tests. */
  public record Mail(String email, String token, Instant expiresAt) {
    @Override
    public String toString() {
      return "Mail[redacted]";
    }
  }

  private static final Logger LOG = LoggerFactory.getLogger(MockMailProvider.class);
  private static final Consumer<Mail> NOTHING = mail -> {};

  private final AtomicInteger failNext = new AtomicInteger();
  private final AtomicInteger accepted = new AtomicInteger();
  private volatile Consumer<Mail> onSend = NOTHING;

  @Override
  public void sendVerification(String email, String token, Instant expiresAt) {
    if (failNext.getAndUpdate(n -> Math.max(n - 1, 0)) > 0) {
      throw new DeliveryFailedException("the mock mail provider was told to fail");
    }
    onSend.accept(new Mail(email, token, expiresAt));
    accepted.incrementAndGet();
    LOG.info("A verification mail was accepted by the mock provider");
  }

  /** Makes the next {@code times} sends fail. */
  public void failNext(int times) {
    failNext.set(times);
  }

  public int acceptedCount() {
    return accepted.get();
  }

  /** Calls the consumer with every mail accepted from now on; null clears it. */
  public void onSend(Consumer<Mail> consumer) {
    this.onSend = consumer == null ? NOTHING : consumer;
  }

  public void reset() {
    failNext.set(0);
    accepted.set(0);
    onSend = NOTHING;
  }
}
