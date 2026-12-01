INSERT INTO nd_outbox_writer(resource_id, generation, writable) VALUES ('outbox-fixture', 1, true);
CREATE TABLE outbox_fixture_business (submission_key text PRIMARY KEY);
