CREATE TABLE ns_recovery_queue_profile (
    scope text PRIMARY KEY CHECK (length(scope) BETWEEN 1 AND 128),
    physical_limit integer NOT NULL,
    compensation_reserve integer NOT NULL CHECK (compensation_reserve > 0),
    result_reserve integer NOT NULL CHECK (result_reserve > 0),
    CHECK (physical_limit::bigint > compensation_reserve::bigint + result_reserve::bigint)
);
