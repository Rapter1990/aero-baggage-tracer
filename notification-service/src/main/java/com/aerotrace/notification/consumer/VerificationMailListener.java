package com.aerotrace.notification.consumer;

import com.aerotrace.common.event.Topics;
import com.aerotrace.notification.constant.KafkaConstants;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Reads {@code identity.account.verification.v1} in the group {@code
 * notification-service-verification}. Failures are retried and finally dead-lettered by the error
 * handler in {@link KafkaConsumerConfiguration}, which cuts the address and the token out of the
 * copy. The payload is never logged.
 */
@Component
class VerificationMailListener {

  private final VerificationMailHandler handler;

  VerificationMailListener(VerificationMailHandler handler) {
    this.handler = handler;
  }

  @KafkaListener(
      id = KafkaConstants.VERIFICATION_LISTENER_ID,
      idIsGroup = false,
      // Its own group: the case consumer's group is rewound and reset on its own (ADR 0005), which
      // must not wait on a member that reads another topic.
      groupId = "${spring.kafka.consumer.group-id:notification-service}-verification",
      topics = Topics.ACCOUNT_VERIFICATION,
      autoStartup = "${aerotrace.notification.consumers.enabled:true}")
  void onVerification(String event) {
    handler.handle(event);
  }
}
