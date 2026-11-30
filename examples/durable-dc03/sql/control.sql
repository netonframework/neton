CREATE TABLE fixture_timer_effect (slot text NOT NULL, token uuid NOT NULL UNIQUE, outcome text NOT NULL);
CREATE TABLE timer_fire_gate (id int PRIMARY KEY);
INSERT INTO timer_fire_gate VALUES (1);
CREATE TABLE command_commit_gate (id int PRIMARY KEY);
INSERT INTO command_commit_gate VALUES (1);
CREATE TABLE fixture_operator (id text PRIMARY KEY, allowed boolean NOT NULL);
INSERT INTO fixture_operator VALUES ('operator',true);
