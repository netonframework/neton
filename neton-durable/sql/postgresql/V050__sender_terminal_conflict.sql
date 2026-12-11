ALTER TABLE nd_result_target
    ADD COLUMN terminal_conflict_digest text,
    ADD COLUMN terminal_conflict_at_ms bigint,
    ADD CONSTRAINT nd_sender_terminal_conflict_pair CHECK (
        (terminal_conflict_digest IS NULL AND terminal_conflict_at_ms IS NULL)
        OR (terminal_conflict_digest IS NOT NULL AND terminal_conflict_digest ~ '^[0-9a-f]{64}$'
            AND terminal_conflict_at_ms IS NOT NULL AND terminal_conflict_at_ms >= 0)
    );
