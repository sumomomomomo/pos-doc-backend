-- Task: explicit retained duplicates and upload idempotency.
--
-- Flyway is the only schema owner (Hibernate ddl-auto=none). Plain SQLite SQL
-- only. Earlier applied migrations are immutable; this file only ADDS columns
-- and REBUILDS the two active-record unique indexes (preserving their names)
-- so an explicitly confirmed duplicate copy can share a normalized identifier
-- with an active original. Existing rows keep duplicate_confirmed = 0.

ALTER TABLE pos_record
    ADD COLUMN duplicate_confirmed INTEGER NOT NULL DEFAULT 0;

ALTER TABLE pos_record
    ADD COLUMN duplicate_of_pos_record_id TEXT REFERENCES pos_record (id);

ALTER TABLE pos_record
    ADD COLUMN upload_idempotency_key TEXT;

ALTER TABLE pos_record
    ADD COLUMN upload_request_fingerprint TEXT;

-- Rebuild the active-uniqueness indexes: same names, same columns, same
-- "active record" predicate, plus "duplicate_confirmed = 0" so a confirmed
-- retained copy is excluded from uniqueness (an original and its explicitly
-- accepted duplicate may both be active). The first WHERE condition is kept as
-- "deleted_at_epoch_ms IS NULL" so the recorded predicate is unchanged.
DROP INDEX uq_pos_record_active_eref;

CREATE UNIQUE INDEX uq_pos_record_active_eref
    ON pos_record (eref_number_normalized)
    WHERE deleted_at_epoch_ms IS NULL
      AND eref_number_normalized IS NOT NULL
      AND duplicate_confirmed = 0;

DROP INDEX uq_pos_record_active_policy;

CREATE UNIQUE INDEX uq_pos_record_active_policy
    ON pos_record (policy_number_normalized)
    WHERE deleted_at_epoch_ms IS NULL
      AND policy_number_normalized IS NOT NULL
      AND duplicate_confirmed = 0;

-- Idempotent upload replay: at most one record per uploader and idempotency
-- key, across soft-deleted rows too (a deleted record must still short-circuit
-- a replay rather than recreate the upload). Only applies when a key is set.
CREATE UNIQUE INDEX uq_pos_record_upload_idempotency
    ON pos_record (uploaded_by, upload_idempotency_key)
    WHERE upload_idempotency_key IS NOT NULL;
