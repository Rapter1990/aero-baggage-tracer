--liquibase formatted sql

--changeset identity:006-session-start
-- A session is the chain of refresh tokens that rotation produces from one sign-in. Every token of
-- the chain carries the time of that sign-in, so the session can be ended at an absolute limit
-- however often it is refreshed. Tokens that exist now start their own session at their creation.
ALTER TABLE identity.refresh_token ADD COLUMN session_started_at timestamptz;
UPDATE identity.refresh_token SET session_started_at = created_at;
ALTER TABLE identity.refresh_token ALTER COLUMN session_started_at SET NOT NULL;
-- The default stays, so an older version of the service (a rolling deploy, a rollback) that does
-- not know the column can still insert tokens: its sessions simply start at their creation.
ALTER TABLE identity.refresh_token ALTER COLUMN session_started_at SET DEFAULT now();
--rollback ALTER TABLE identity.refresh_token DROP COLUMN session_started_at;

--changeset identity:006-refresh-token-evicted
-- EVICTED: the oldest session of a user, ended because the user went past the cap of active ones.
ALTER TABLE identity.refresh_token DROP CONSTRAINT ck_refresh_token_reason;
ALTER TABLE identity.refresh_token ADD CONSTRAINT ck_refresh_token_reason
    CHECK (revoked_reason IN ('ROTATED','LOGOUT','RESET','REUSE','EVICTED'));
--rollback UPDATE identity.refresh_token SET revoked_reason = 'LOGOUT' WHERE revoked_reason = 'EVICTED'; ALTER TABLE identity.refresh_token DROP CONSTRAINT ck_refresh_token_reason; ALTER TABLE identity.refresh_token ADD CONSTRAINT ck_refresh_token_reason CHECK (revoked_reason IN ('ROTATED','LOGOUT','RESET','REUSE'));

--changeset identity:006-email-form
-- An email address is plain ASCII, so lower() means the same thing in PostgreSQL and in Java (the
-- application lower-cases with Locale.ROOT). Anything else is refused by the database too. The
-- constraint is checked against the rows that exist: an address that is not in this form (upper
-- case, non-ASCII) stops the migration and must be fixed first.
ALTER TABLE identity.app_user ADD CONSTRAINT ck_app_user_email_form
    CHECK (email ~ '^[a-z0-9._%+-]{1,64}@[a-z0-9-]+(\.[a-z0-9-]+)+$');
--rollback ALTER TABLE identity.app_user DROP CONSTRAINT ck_app_user_email_form;
