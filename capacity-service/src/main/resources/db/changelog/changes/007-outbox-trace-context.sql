--liquibase formatted sql

--changeset capacity:007-outbox-trace-context
-- Issue #19 (AT-20): the W3C traceparent of the request that stored the event. The relay publishes
-- the event as a child of that span, so one trace runs from the gateway through this service and
-- Kafka to the consumers. Expand step: a nullable column that old rows and old code leave empty (a
-- row without it is published on the relay's own trace, as before).
ALTER TABLE capacity.outbox_event ADD COLUMN trace_context varchar(128);
--rollback ALTER TABLE capacity.outbox_event DROP COLUMN trace_context;
