package com.aerotrace.identity.verification;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Email verification of self-registered passengers.
 *
 * @param required whether a new passenger must verify the address before signing in. Turn it off
 *     only for a development stack with no mail: then a registration and a sign-in tell whether a
 *     name was free.
 * @param tokenTtl how long a verification token works; an account that is still unverified after
 *     this time (and a day more) is deleted, which frees its username and email again
 */
@ConfigurationProperties("aerotrace.identity.verification")
public record VerificationProperties(
    @DefaultValue("true") boolean required, @DefaultValue("24h") Duration tokenTtl) {

  public VerificationProperties {
    if (tokenTtl.isZero() || tokenTtl.isNegative()) {
      throw new IllegalArgumentException("The verification token lifetime must be positive");
    }
  }
}
