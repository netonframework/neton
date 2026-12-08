-- Dispatch progress is local to the fixed target. Epoch milliseconds are portable between writers.
ALTER TABLE nd_result_target ADD COLUMN query_dispatch jsonb CHECK (
    query_dispatch IS NULL OR (
        query_wire IS NOT NULL AND jsonb_typeof(query_dispatch) = 'object'
        AND query_dispatch->>'state' IN ('LEASED','RETRY','HANDED_OFF','NEEDS_ATTENTION')
    )
);
