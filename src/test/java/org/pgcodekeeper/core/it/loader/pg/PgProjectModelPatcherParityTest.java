/*******************************************************************************
 * Copyright 2017-2026 TAXTELECOM, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.pgcodekeeper.core.it.loader.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.assertSameModel;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.retainedStructuralModel;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.structuralSettings;
import static org.pgcodekeeper.core.it.loader.pg.PgProjectModelPatcherRefusalTest.append;
import static org.pgcodekeeper.core.it.loader.pg.PgProjectModelPatcherRefusalTest.paths;
import static org.pgcodekeeper.core.it.loader.pg.PgProjectModelPatcherRefusalTest.write;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pgcodekeeper.core.database.api.loader.ProjectInputFingerprint;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Applied;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatcher;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.routine.RoutineIdentity;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.it.IntegrationTestUtils;
import org.pgcodekeeper.core.monitor.NullMonitor;

class PgProjectModelPatcherParityTest {

    static final String FUNCTION = "SCHEMA/app/FUNCTION/";
    static final String TABLE = "SCHEMA/app/TABLE/";
    static final String F = FUNCTION + "f.sql";
    static final String ITEM = TABLE + "item.sql";
    static final String TOTAL = "SCHEMA/app/AGGREGATE/total.sql";

    static final String F_INTEGER = "CREATE FUNCTION app.f(integer) RETURNS integer\n"
            + "    LANGUAGE sql\n    AS $$SELECT $1$$;\n\n";
    static final String F_TEXT = "CREATE FUNCTION app.f(text) RETURNS integer\n"
            + "    LANGUAGE sql\n    AS $$SELECT length($1)$$;\n";

    static final String ITEM_SQL = """
            CREATE TABLE app.item (
            \tid integer NOT NULL,
            \tref_id integer,
            \tqty integer,
            \tCONSTRAINT item_qty_check CHECK ((qty > 0))
            );

            ALTER TABLE app.item ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
            \tSEQUENCE NAME app.item_id_seq
            \tSTART WITH 1
            \tINCREMENT BY 1
            \tNO MAXVALUE
            \tNO MINVALUE
            \tCACHE 1
            );

            ALTER TABLE app.item OWNER TO postgres;

            ALTER TABLE app.item
            \tADD CONSTRAINT item_pkey PRIMARY KEY (id);

            ALTER TABLE app.item
            \tADD CONSTRAINT item_ref_fkey FOREIGN KEY (ref_id) REFERENCES app.ref(id);

            CREATE INDEX item_qty_idx ON app.item USING btree (qty);

            CREATE TRIGGER item_trg BEFORE INSERT ON app.item FOR EACH ROW EXECUTE FUNCTION app.trg();

            CREATE RULE item_rule AS
                ON DELETE TO app.item DO INSTEAD NOTHING;

            ALTER TABLE app.item ENABLE ROW LEVEL SECURITY;

            CREATE POLICY item_policy ON app.item USING ((qty > 0));

            COMMENT ON COLUMN app.item.qty IS 'quantity';

            GRANT SELECT ON TABLE app.item TO PUBLIC;
            """;

    @TempDir
    Path dir;

    static Stream<Arguments> edits() {
        return Stream.of(
                edit("routine body", write(F, F_INTEGER + F_TEXT.replace("length($1)", "octet_length($1)")),
                        List.of(F), List.of()),
                edit("removed overload", write(F, F_INTEGER), List.of(F), List.of()),
                edit("added overload", append(F, "\nCREATE FUNCTION app.f(bigint) RETURNS integer\n"
                        + "    LANGUAGE sql\n    AS $$SELECT 3$$;\n"), List.of(F), List.of()),
                edit("procedure", write("SCHEMA/app/PROCEDURE/p.sql", "CREATE PROCEDURE app.p(integer)\n"
                        + "    LANGUAGE sql\n    AS $$SELECT $1 + 1$$;\n"),
                        List.of("SCHEMA/app/PROCEDURE/p.sql"), List.of()),
                edit("aggregate", write(TOTAL, "CREATE AGGREGATE app.total(integer) (\n"
                        + "\tSFUNC = int4pl,\n\tSTYPE = integer,\n\tINITCOND = '0'\n);\n"),
                        List.of(TOTAL), List.of()),
                edit("deleted aggregate file", delete(TOTAL), List.of(), List.of(TOTAL)),
                edit("view", write("SCHEMA/app/VIEW/v.sql", "CREATE VIEW app.v AS\n\tSELECT item.id\n"
                        + "   FROM app.item;\n"), List.of("SCHEMA/app/VIEW/v.sql"), List.of()),
                edit("materialized view", write("SCHEMA/app/VIEW/mv.sql",
                        "CREATE MATERIALIZED VIEW app.mv AS\n\tSELECT ref.id + 1 AS id\n"
                                + "   FROM app.ref\n  WITH NO DATA;\n"),
                        List.of("SCHEMA/app/VIEW/mv.sql"), List.of()),
                edit("enum", write("SCHEMA/app/TYPE/mood.sql",
                        "CREATE TYPE app.mood AS ENUM (\n\t'sad',\n\t'ok',\n\t'happy'\n);\n"),
                        List.of("SCHEMA/app/TYPE/mood.sql"), List.of()),
                edit("domain", write("SCHEMA/app/DOMAIN/posint.sql", "CREATE DOMAIN app.posint AS integer\n"
                        + "\tCONSTRAINT posint_check CHECK ((VALUE >= 0));\n"),
                        List.of("SCHEMA/app/DOMAIN/posint.sql"), List.of()),
                edit("sequence", write("SCHEMA/app/SEQUENCE/s.sql", "CREATE SEQUENCE app.s\n"
                        + "\tSTART WITH 1\n\tINCREMENT BY 2\n\tNO MAXVALUE\n\tNO MINVALUE\n\tCACHE 1;\n"),
                        List.of("SCHEMA/app/SEQUENCE/s.sql"), List.of()),
                item("column in the middle", "\tref_id integer,\n", "\tref_id integer,\n\tnote text,\n"),
                item("check constraint", "CHECK ((qty > 0))", "CHECK ((qty >= 0))"),
                item("trigger", "BEFORE INSERT", "BEFORE UPDATE"),
                item("column comment", "'quantity'", "'amount'"),
                item("owner", "OWNER TO postgres", "OWNER TO app_owner"),
                item("privileges", "GRANT SELECT ON", "GRANT SELECT, INSERT ON"),
                item("identity", "\tSTART WITH 1\n\tINCREMENT BY 1", "\tSTART WITH 10\n\tINCREMENT BY 1"),
                edit("index", write(ITEM, ITEM_SQL
                        + "\nCREATE INDEX item_ref_idx ON app.item USING btree (ref_id);\n"),
                        List.of(ITEM), List.of()),
                edit("new routine file", write(FUNCTION + "g.sql", "CREATE FUNCTION app.g() RETURNS integer\n"
                        + "    LANGUAGE sql\n    AS $$SELECT 7$$;\n"), List.of(FUNCTION + "g.sql"), List.of()),
                edit("new table file", write(TABLE + "extra.sql", "CREATE TABLE app.extra (\n\tid integer\n);\n"),
                        List.of(TABLE + "extra.sql"), List.of()),
                edit("deleted routine file", delete(F), List.of(), List.of(F)),
                edit("deleted table with the foreign key to it",
                        delete(TABLE + "ref.sql").andThen(write(ITEM, ITEM_SQL.replace(
                                "ALTER TABLE app.item\n\tADD CONSTRAINT item_ref_fkey FOREIGN KEY (ref_id)"
                                        + " REFERENCES app.ref(id);\n\n", ""))),
                        List.of(ITEM), List.of(TABLE + "ref.sql")),
                edit("renamed routine", delete(F).andThen(write(FUNCTION + "f2.sql",
                        "CREATE FUNCTION app.f2(integer) RETURNS integer\n    LANGUAGE sql\n"
                                + "    AS $$SELECT $1$$;\n")),
                        List.of(FUNCTION + "f2.sql"), List.of(F)),
                edit("same bytes", project -> { }, List.of(ITEM), List.of()),
                edit("two files", write(F, F_INTEGER + F_TEXT.replace("length($1)", "1"))
                        .andThen(write(ITEM, ITEM_SQL.replace("'quantity'", "'count'"))),
                        List.of(F, ITEM), List.of()),
                edit("routine first in its directory", write(FUNCTION + "a_first.sql",
                        "CREATE FUNCTION app.a_first() RETURNS integer\n    LANGUAGE sql\n"
                                + "    AS $$SELECT 0$$;\n"), List.of(FUNCTION + "a_first.sql"), List.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("edits")
    void patchedModelMatchesTheColdLoad(String name, Consumer<Path> edit, List<String> parse,
            List<String> delete) throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        edit.accept(project);

        var result = assertInstanceOf(Applied.class, new PgProjectModelPatcher(project, structuralSettings())
                .patch(model, routines.get(), paths(parse), paths(delete), new NullMonitor()));

        assertSameModel(retainedStructuralModel(project, structuralSettings(), new AtomicReference<>()),
                model);
        assertTrue(model.getAnalysisLaunchers().isEmpty());
        assertTrue(result.routines().isCompatibleWith(model));
        assertEquals(fingerprintsOf(project, parse), result.fingerprints());
    }

    /**
     * An identity sequence is held by its column, not by the schema, so the
     * model comparison does not reach its parent.
     */
    @Test
    void identitySequenceOfAReplacedTableBelongsToTheModel() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);

        assertInstanceOf(Applied.class, new PgProjectModelPatcher(project, structuralSettings())
                .patch(model, routines.get(), paths(List.of(ITEM)), List.of(), new NullMonitor()));

        var sequence = model.getSchema("app").getTable("item").getColumn("id").getSequence();
        assertSame(model, sequence.getDatabase());
        assertSame(sequence, sequence.getTwin(model));
    }

    @Test
    void appliedCatalogOffersTheNewBodyAndDropsTheRemovedOne() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        var oldText = model.getSchema("app").getFunction("f(text)");
        write(F, F_INTEGER + F_TEXT.replace("length($1)", "octet_length($1)")).accept(project);

        var changed = assertInstanceOf(Applied.class, new PgProjectModelPatcher(project,
                structuralSettings()).patch(model, routines.get(), paths(List.of(F)), List.of(),
                        new NullMonitor()));

        var newText = model.getSchema("app").getFunction("f(text)");
        assertTrue(newText != oldText);
        assertTrue(newText.getSQL(false, structuralSettings()).contains("octet_length"));
        assertNotNull(changed.routines().newCatalog(model).removeCandidate(RoutineIdentity.from(newText)));

        write(F, F_INTEGER).accept(project);
        var removed = assertInstanceOf(Applied.class, new PgProjectModelPatcher(project,
                structuralSettings()).patch(model, changed.routines(), paths(List.of(F)), List.of(),
                        new NullMonitor()));

        assertNull(model.getSchema("app").getFunction("f(text)"));
        assertNull(removed.routines().newCatalog(model).removeCandidate(RoutineIdentity.from(newText)));
        assertEquals(2, removed.statementsRemoved());
        assertEquals(1, removed.statementsAdded());
    }

    private Path baseProject() throws IOException, InterruptedException {
        Path project = dir.resolve("project");
        IntegrationTestUtils.createProjectFromDump(new PgDatabaseProvider(), project,
                "patch/patch_base.sql", PgProjectModelPatcherRefusalTest.class);
        return project;
    }

    private static Arguments edit(String name, Consumer<Path> edit, List<String> parse,
            List<String> delete) {
        return Arguments.of(name, edit, parse, delete);
    }

    private static Arguments item(String name, String from, String to) {
        if (!ITEM_SQL.contains(from)) {
            throw new IllegalArgumentException(from);
        }
        return edit("table " + name, write(ITEM, ITEM_SQL.replace(from, to)), List.of(ITEM), List.of());
    }

    private static Consumer<Path> delete(String path) {
        return project -> {
            try {
                Files.delete(project.resolve(path));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static List<ProjectInputFingerprint> fingerprintsOf(Path project, List<String> parse)
            throws Exception {
        var fingerprints = new java.util.ArrayList<ProjectInputFingerprint>();
        for (String path : parse) {
            byte[] bytes = Files.readAllBytes(project.resolve(path));
            fingerprints.add(new ProjectInputFingerprint(project.resolve(path), bytes.length,
                    MessageDigest.getInstance("SHA-256").digest(bytes)));
        }
        fingerprints.sort(Comparator.comparing(fingerprint -> fingerprint.path().toString()));
        return fingerprints;
    }
}
