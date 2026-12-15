package com.aerotrace.identity.model.dto.response;

/**
 * The answer to a passenger registration. It is the same whether the account was created or the
 * username or email was already taken, so it cannot be used to find out who has an account.
 *
 * @param message a fixed text
 */
public record RegistrationAcceptedResponse(String message) {}
