package com.aerotrace.identity.model.dto.request;

import com.aerotrace.identity.constant.ApiMessages;
import com.aerotrace.identity.constant.UserRules;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Proves an email address with the token from the verification mail.
 *
 * @param verificationToken the token from the mail
 */
public record VerifyEmailRequest(
    @NotBlank(message = ApiMessages.MUST_NOT_BE_BLANK)
        @Size(max = UserRules.MAX_TOKEN_LENGTH, message = ApiMessages.TOKEN_TOO_LONG)
        String verificationToken) {

  @Override
  public String toString() {
    return "VerifyEmailRequest[redacted]";
  }
}
