-- V1 artifacts cannot distinguish successful generation from a failed inspection.
ALTER TABLE query_contracts ADD COLUMN operator_version TEXT NOT NULL DEFAULT 'legacy';
ALTER TABLE query_artifacts
    ALTER COLUMN query_text DROP NOT NULL,
    ADD COLUMN schema_version INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN status TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN',
    ADD COLUMN reason TEXT,
    ADD CONSTRAINT query_outcome CHECK (
        (schema_version = 1 AND status = 'LEGACY_UNKNOWN') OR
        (schema_version = 2 AND (
            (status = 'READY' AND query_text IS NOT NULL AND length(trim(query_text)) > 0 AND reason IS NULL) OR
            (status IN ('CLARIFICATION_REQUIRED','DENIED','UNSUPPORTED','VALIDATION_FAILED','INSPECTION_UNAVAILABLE')
                AND query_text IS NULL AND reason IS NOT NULL)
        ))
    );
ALTER TABLE query_artifacts ALTER COLUMN schema_version DROP DEFAULT, ALTER COLUMN status DROP DEFAULT;
ALTER TABLE query_contracts ALTER COLUMN operator_version DROP DEFAULT;
