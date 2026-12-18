--liquibase formatted sql

--changeset identity:007-email-verified
-- A passenger who registers on their own must prove the address before signing in. Accounts that
-- exist now (and staff made by an ADMIN, who vouches for them) count as verified.
ALTER TABLE identity.app_user ADD COLUMN email_verified boolean NOT NULL DEFAULT true;
--rollback ALTER TABLE identity.app_user DROP COLUMN email_verified;

--changeset identity:007-email-verification-token
-- Single-use tokens, stored as a SHA-256 hash like the reset tokens. The token itself only goes
-- to the mail (through the notification-service), never into this table.
CREATE TABLE identity.email_verification_token (
    id         uuid        PRIMARY KEY,
    user_id    uuid        NOT NULL REFERENCES identity.app_user (id) ON DELETE CASCADE,
    token_hash varchar(64) NOT NULL,
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    created_at timestamptz NOT NULL,
    CONSTRAINT uq_email_verification_token_hash UNIQUE (token_hash)
);
CREATE INDEX ix_email_verification_token_user ON identity.email_verification_token (user_id);
--rollback DROP TABLE identity.email_verification_token;
