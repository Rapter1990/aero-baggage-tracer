# ADR 0006: Email verification of self-registered passengers

Status: accepted (identity-service and notification-service, issue #25)

## Context

A passenger registration answered `409` for a taken username or email, and once it answered the same
for both, registering a name and then signing in still told whether the name was free: a new account
worked at once, a taken one did not. Only proof of the address closes that, and the address can only
be proven out of band, by mail. The notification-service had no mail channel, no addresses and no
topic for it.

## Decision

1. **Registration.** `POST /api/v1/auth/register` for a passenger answers `201` with a fixed message,
   whether the account was created or the username or email was taken (nothing changes then). Staff
   creation by an ADMIN still answers `409` for a taken name: the caller is trusted and authenticated.
2. **Unverified accounts.** `app_user.email_verified` is false for a self-registered passenger. The
   domain model maps it to `enabled = false`, so sign-in and refresh fail with the same `401` as for
   a wrong password. Staff made by an ADMIN and accounts that existed before are verified.
3. **Token.** 48 random bytes, stored only as a SHA-256 hash in `email_verification_token`, single
   use, 24 h (`IDENTITY_EMAIL_VERIFICATION_TTL`). `POST /verify-email` consumes it; an unknown, used
   or expired token gets the same `400`. `POST /resend-verification` always answers `202` with one
   text, replaces the earlier tokens, and is counted per typed name (known or not) with the limits
   of password reset requests.
4. **Delivery.** The identity-service publishes `identity.account.verification.v1` (key: user id,
   `AccountVerificationPayload`: address, token, expiry; contract in common-module). The publish runs
   on its own thread after the token is stored, so the registration takes the same time whether or
   not a mail is sent; a failure is counted and repaired by asking for the mail again. There is no
   outbox: an outbox would keep the token in a table, and the resend path already repairs a lost mail.
   The notification-service reads it in its own group (`notification-service-verification`, so the
   case consumer's group can still be rewound) and calls `MailProvider`. The only provider is a mock
   that accepts the mail and sends nothing; SMTP goes behind the same interface.
5. **Secrets on Kafka.** The topic keeps events for one hour. Neither service logs the payload
   (`toString` is redacted, errors name the broken rule only), the notification-service stores nothing,
   and the dead-letter copy has `email`, `verificationToken` and `reason` cut out at any depth (an
   unreadable event that mentions one of them is not copied at all).
6. **Clean-up.** The purge job deletes accounts still unverified a day after their token expired,
   which frees their username and email. Until then someone who registers a victim's email first
   blocks its owner: accepted, bounded by that time.
7. **Dev switch.** `aerotrace.identity.verification.required` (`IDENTITY_EMAIL_VERIFICATION_REQUIRED`,
   default true). `docker-compose.yml` sets it to false because the provider is a mock and the Postman
   collection, the seed and the demo register and sign in directly. With it off a new account is
   verified at once and the registration is again an oracle for the name.

## Consequences

- `201` for a registration no longer means "an account was created for you"; the mail does.
- The topic holds a personal address and a secret for an hour; whoever can read it can verify an
  account that is not theirs. Restrict read access to the notification-service.
- A mail lost between the services is only repaired by the user asking again.
- Real delivery needs an SMTP `MailProvider` and the link template of the mail.
