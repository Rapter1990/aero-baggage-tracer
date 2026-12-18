package com.aerotrace.notification.consumer;

import com.aerotrace.common.correlation.CorrelationScope;
import com.aerotrace.common.event.AccountVerificationPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.notification.constant.MetricNames;
import com.aerotrace.notification.constant.NotificationRules;
import com.aerotrace.notification.delivery.MailProvider;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Turns one {@code identity.account.verification.v1} event into one mail. The event holds an
 * address and a one-time secret, so nothing of it is logged, stored or put in an exception message
 * (a {@link PoisonEventException} names the broken rule only), and the dead-letter copy has both
 * fields cut out. There is no deduplication: a second copy only sends a second mail, and any unused
 * token of the account works. A failure of the provider is transient: the consumer retries.
 */
@Component
public class VerificationMailHandler {

  private final MailProvider mail;
  private final MeterRegistry meters;

  public VerificationMailHandler(MailProvider mail, MeterRegistry meters) {
    this.mail = mail;
    this.meters = meters;
  }

  /** Handles one raw event; a {@link PoisonEventException} means it can never be handled. */
  public void handle(String json) {
    EventEnvelope<AccountVerificationPayload> event = read(json);
    AccountVerificationPayload payload = event.payload();
    try (CorrelationScope ignored = CorrelationScope.of(event.correlationId(), event.eventId())) {
      mail.sendVerification(payload.email(), payload.verificationToken(), payload.expiresAt());
      meters.counter(MetricNames.VERIFICATION_MAIL, MetricNames.OUTCOME, "sent").increment();
    }
  }

  private static EventEnvelope<AccountVerificationPayload> read(String json) {
    if (json == null || json.isBlank()) {
      throw new PoisonEventException("empty event");
    }
    EventEnvelope<AccountVerificationPayload> event;
    try {
      EventJson.Header header = EventJson.readHeader(json);
      if (!NotificationRules.EVENT_TYPE_ACCOUNT_VERIFICATION.equals(header.eventType())) {
        throw new PoisonEventException("unexpected event type");
      }
      event = EventJson.read(json, AccountVerificationPayload.class);
    } catch (PoisonEventException e) {
      throw e;
    } catch (RuntimeException unreadable) {
      throw new PoisonEventException("event is not readable");
    }
    if (!NotificationRules.isSafeEventId(event.eventId())) {
      throw new PoisonEventException("eventId is missing, too long or has unsafe characters");
    }
    AccountVerificationPayload payload = event.payload();
    String email = payload.email();
    if (email == null
        || email.isBlank()
        || email.length() > NotificationRules.MAX_EMAIL_LENGTH
        || email.indexOf('@') < 1
        || email.chars().anyMatch(Character::isWhitespace)) {
      throw new PoisonEventException("email is missing, too long or not an address");
    }
    String token = payload.verificationToken();
    if (token == null
        || token.isBlank()
        || token.length() > NotificationRules.MAX_VERIFICATION_TOKEN_LENGTH) {
      throw new PoisonEventException("verification token is missing or too long");
    }
    if (payload.expiresAt() == null) {
      throw new PoisonEventException("expiresAt is missing");
    }
    return event;
  }
}
