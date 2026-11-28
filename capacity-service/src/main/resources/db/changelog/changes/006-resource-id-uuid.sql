--liquibase formatted sql

--changeset capacity:006-resource-id-uuid
-- A resource id is the leg id of the journey-service, a 36 character UUID, but these columns were
-- varchar(32), so no real leg could be given capacity or be reserved. 64 matches the resource id
-- limit of the recovery-service. Widening a varchar keeps every value and rewrites no rows.
ALTER TABLE capacity.capacity_resource ALTER COLUMN id TYPE varchar(64);
ALTER TABLE capacity.capacity_reservation ALTER COLUMN resource_id TYPE varchar(64);
--rollback ALTER TABLE capacity.capacity_reservation ALTER COLUMN resource_id TYPE varchar(32);
--rollback ALTER TABLE capacity.capacity_resource ALTER COLUMN id TYPE varchar(32);
