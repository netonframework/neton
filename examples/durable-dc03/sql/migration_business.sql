CREATE TABLE fixture_business_gate (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    resource text NOT NULL,
    side text NOT NULL CHECK (side IN ('source','target')),
    phase text NOT NULL,
    snapshot text,
    digest text CHECK (digest ~ '^[0-9a-f]{64}$'),
    CHECK ((side='source' AND phase IN ('SOURCE','FROZEN'))
        OR (side='target' AND phase IN ('STANDBY','ACTIVE'))),
    CHECK ((phase='FROZEN' AND snapshot IS NOT NULL AND digest IS NOT NULL)
        OR (phase<>'FROZEN' AND snapshot IS NULL AND digest IS NULL))
);

CREATE FUNCTION fixture_business_gate_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR NEW.singleton IS DISTINCT FROM OLD.singleton
       OR NEW.resource IS DISTINCT FROM OLD.resource OR NEW.side IS DISTINCT FROM OLD.side
       OR NOT ((OLD.phase='SOURCE' AND NEW.phase='FROZEN') OR
               (OLD.phase='STANDBY' AND NEW.phase='ACTIVE')) THEN
        RAISE EXCEPTION 'business migration writer fence is immutable';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER fixture_business_gate_transition BEFORE UPDATE OR DELETE ON fixture_business_gate
    FOR EACH ROW EXECUTE FUNCTION fixture_business_gate_transition();

CREATE TABLE fixture_business_reservation (
    reservation_key text PRIMARY KEY CHECK (reservation_key ~ '^[A-Za-z0-9_.:-]{1,128}$'),
    amount bigint NOT NULL CHECK (amount > 0),
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    legacy_scope text NOT NULL,
    legacy_id bigint NOT NULL CHECK (legacy_id > 0),
    target_id uuid UNIQUE,
    UNIQUE (legacy_scope,legacy_id)
);

CREATE TABLE fixture_business_claim (
    reservation_key text PRIMARY KEY REFERENCES fixture_business_reservation(reservation_key),
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid()
);
