-- Null remains the externally managed result observation profile.
ALTER TABLE nd_result_target ADD COLUMN query_wire text
    CHECK (octet_length(query_wire) BETWEEN 1 AND 65536);
