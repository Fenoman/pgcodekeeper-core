CREATE SCHEMA app;

CREATE TYPE app.comp_t AS (
	a integer,
	b text
);

CREATE TYPE app.mood AS ENUM (
	'sad',
	'ok'
);

CREATE DOMAIN app.posint AS integer
	CONSTRAINT posint_check CHECK ((VALUE > 0));

CREATE SEQUENCE app.s
	START WITH 1
	INCREMENT BY 1
	NO MAXVALUE
	NO MINVALUE
	CACHE 1;

CREATE FUNCTION app.f(integer) RETURNS integer
    LANGUAGE sql
    AS $$SELECT $1$$;

CREATE FUNCTION app.f(text) RETURNS integer
    LANGUAGE sql
    AS $$SELECT length($1)$$;

CREATE FUNCTION app.trg() RETURNS trigger
    LANGUAGE plpgsql
    AS $$BEGIN RETURN NEW; END$$;

CREATE PROCEDURE app.p(integer)
    LANGUAGE sql
    AS $$SELECT $1$$;

CREATE AGGREGATE app.total(integer) (
	SFUNC = int4pl,
	STYPE = integer
);

CREATE TABLE app.ref (
	id integer NOT NULL
);

ALTER TABLE app.ref
	ADD CONSTRAINT ref_pkey PRIMARY KEY (id);

CREATE TABLE app.item (
	id integer NOT NULL,
	ref_id integer,
	qty integer,
	CONSTRAINT item_qty_check CHECK ((qty > 0))
);

ALTER TABLE app.item ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
	SEQUENCE NAME app.item_id_seq
	START WITH 1
	INCREMENT BY 1
	NO MAXVALUE
	NO MINVALUE
	CACHE 1
);

ALTER TABLE app.item OWNER TO postgres;

ALTER TABLE app.item
	ADD CONSTRAINT item_pkey PRIMARY KEY (id);

ALTER TABLE app.item
	ADD CONSTRAINT item_ref_fkey FOREIGN KEY (ref_id) REFERENCES app.ref(id);

CREATE INDEX item_qty_idx ON app.item USING btree (qty);

CREATE TRIGGER item_trg BEFORE INSERT ON app.item FOR EACH ROW EXECUTE FUNCTION app.trg();

CREATE RULE item_rule AS
    ON DELETE TO app.item DO INSTEAD NOTHING;

ALTER TABLE app.item ENABLE ROW LEVEL SECURITY;

CREATE POLICY item_policy ON app.item USING ((qty > 0));

COMMENT ON COLUMN app.item.qty IS 'quantity';

GRANT SELECT ON TABLE app.item TO PUBLIC;

CREATE VIEW app.v AS
	SELECT item.id,
    item.qty
   FROM app.item;

CREATE MATERIALIZED VIEW app.mv AS
	SELECT ref.id
   FROM app.ref
  WITH NO DATA;

CREATE TABLE app.base (
	id integer
);

CREATE TABLE app.heir (
	extra text
)
INHERITS (app.base);

CREATE TABLE app.part (
	id integer,
	d date
)
PARTITION BY RANGE (d);

CREATE TABLE app.part_1 PARTITION OF app.part
FOR VALUES FROM ('2020-01-01') TO ('2021-01-01');

CREATE TABLE app.typed OF app.comp_t;
