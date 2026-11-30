CREATE TABLE projection_authority (
    id integer PRIMARY KEY CHECK (id = 1),
    version bigint NOT NULL CHECK (version >= 0),
    balance bigint NOT NULL
);
CREATE TABLE projection_generation (
    generation bigint PRIMARY KEY CHECK (generation > 0),
    version bigint NOT NULL CHECK (version >= 0),
    balance bigint NOT NULL,
    retired boolean NOT NULL DEFAULT false
);
CREATE TABLE projection_head (
    id integer PRIMARY KEY CHECK (id = 1),
    generation bigint NOT NULL REFERENCES projection_generation
);
INSERT INTO projection_authority VALUES (1, 0, 0);
INSERT INTO projection_generation VALUES (1, 0, 0, false);
INSERT INTO projection_head VALUES (1, 1);
