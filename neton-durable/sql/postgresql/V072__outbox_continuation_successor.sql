-- The wire plan names the successor. V056 still fences the physical writer.
ALTER TABLE nd_outbox_continuation_move
    ADD COLUMN prior_activation uuid REFERENCES nd_migration_activation(receipt_id),
    ADD CHECK (prior_activation IS NULL OR side='SOURCE');

CREATE VIEW nd_outbox_continuation_origin AS
SELECT p.resource_id,p.target_epoch AS generation,p.migration_id,p.target_incarnation,
       a.receipt_id,'outbox-next:' || a.receipt_id::text AS successor
FROM nd_migration_activation a
JOIN nd_migration_cutover p USING(resource_id,migration_id)
JOIN nd_migration_control c USING(resource_id,migration_id)
JOIN nd_outbox_continuation_move m ON m.side='TARGET' AND m.migration_id=p.migration_id
    AND (m.source_resource,m.source_epoch,m.target_resource,m.target_epoch,m.target_incarnation)=
        (p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,p.target_incarnation)
JOIN nd_outbox_continuation_import i ON i.cursor='z:profile' AND i.item->'profile'->>'offer_id'=m.offer_id::text
WHERE p.resource_id=p.target_resource AND p.outbox_managed AND p.activation_group IS NOT NULL
    AND c.phase='ACTIVATED';

CREATE FUNCTION nd_bind_continuation_origin() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    origin public.nd_outbox_continuation_origin%ROWTYPE;
BEGIN
    IF NEW.prior_activation IS NOT NULL THEN
        RAISE EXCEPTION 'Prior activation is derived from the active writer' USING ERRCODE='P0055';
    END IF;
    IF NEW.side='SOURCE' AND EXISTS (SELECT FROM public.nd_outbox_continuation_move WHERE side='TARGET') THEN
        SELECT o.* INTO origin FROM public.nd_outbox_continuation_origin o
        JOIN public.nd_outbox_writer w ON w.singleton AND (w.resource_id,w.generation)=(o.resource_id,o.generation)
        WHERE w.writable AND w.drain_deadline IS NULL AND o.successor=NEW.source_resource
          AND o.generation=NEW.source_epoch AND o.migration_id<>NEW.migration_id
          AND o.resource_id<>NEW.target_resource AND o.target_incarnation<>NEW.target_incarnation
          AND to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NULL
        FOR UPDATE OF w;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Continuation move has no active predecessor' USING ERRCODE='P0055';
        END IF;
        NEW.source_resource := origin.resource_id;
        NEW.prior_activation := origin.receipt_id;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_bind_continuation_origin BEFORE INSERT ON nd_outbox_continuation_move
    FOR EACH ROW EXECUTE FUNCTION nd_bind_continuation_origin();

CREATE VIEW nd_outbox_continuation_link AS
SELECT o.successor, o.receipt_id, o.resource_id AS predecessor
FROM nd_outbox_continuation_origin o
JOIN nd_outbox_continuation_move m ON m.side='SOURCE' AND m.prior_activation=o.receipt_id
    AND (m.source_resource,m.source_epoch)=(o.resource_id,o.generation)
JOIN nd_migration_cutover p ON p.resource_id=o.successor AND p.source_resource=o.successor AND p.outbox_managed
    AND (p.migration_id,p.source_epoch,p.target_resource,p.target_epoch,p.target_incarnation)=
        (m.migration_id,m.source_epoch,m.target_resource,m.target_epoch,m.target_incarnation);

CREATE FUNCTION nd_guard_continuation_link() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM public.nd_outbox_continuation_profile WHERE singleton)
        AND NOT EXISTS (SELECT FROM public.nd_outbox_continuation_link
                        WHERE successor=NEW.resource_id AND receipt_id=NEW.activation_id AND predecessor=NEW.predecessor) THEN
        RAISE EXCEPTION 'Outbox successor differs from continuation reservation' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_continuation_link BEFORE INSERT ON nd_outbox_successor
    FOR EACH ROW EXECUTE FUNCTION nd_guard_continuation_link();
