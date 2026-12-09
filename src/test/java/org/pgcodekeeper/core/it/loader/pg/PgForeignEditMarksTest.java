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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pgcodekeeper.core.database.pg.loader.PgProjectLoader;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.settings.CoreSettings;

/**
 * Statements that edit an object found without the location check leave a
 * mark naming both files, so a later per-file model patch can refuse them.
 */
class PgForeignEditMarksTest {

    private static final String OTHER = "SCHEMA/app/TABLE/other.sql";

    @Test
    void commentOnAnotherFilesViewColumnLoadsAndIsMarked(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                "SCHEMA/app/VIEW/v.sql", "CREATE VIEW app.v AS SELECT 1 AS id;\n",
                // views load after tables, and w.sql after v.sql
                "SCHEMA/app/VIEW/w.sql", "CREATE VIEW app.w AS SELECT 2 AS id;\n"
                        + "COMMENT ON COLUMN app.v.id IS 'x';\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.hasDirectEditMarks());
        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/VIEW/v.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/VIEW/w.sql")));
        assertFalse(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/third.sql")));
    }

    @Test
    void commentOnAnotherFilesInheritedColumnLoadsAndIsMarked(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                "SCHEMA/app/TABLE/base.sql", "CREATE TABLE app.base (id integer);\n",
                "SCHEMA/app/TABLE/heir.sql", "CREATE TABLE app.heir (x integer) INHERITS (app.base);\n",
                OTHER, "CREATE TABLE app.other (id integer);\n"
                        + "COMMENT ON COLUMN app.heir.x IS 'x';\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/heir.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of(OTHER)));
        assertFalse(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/base.sql")));
    }

    @Test
    void grantOnAnotherFilesTypeLoadsAndIsMarked(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                "SCHEMA/app/TYPE/t.sql", "CREATE TYPE app.t AS (a integer);\n",
                OTHER, "CREATE TABLE app.other (id integer);\n"
                        + "GRANT USAGE ON TYPE app.t TO PUBLIC;\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TYPE/t.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of(OTHER)));
    }

    @Test
    void alterSequenceLoggedFromAnotherFileLoadsAndIsMarked(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                "SCHEMA/app/SEQUENCE/s.sql", "CREATE SEQUENCE app.s;\n",
                OTHER, "CREATE TABLE app.other (id integer);\n"
                        + "ALTER SEQUENCE app.s SET UNLOGGED;\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/SEQUENCE/s.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of(OTHER)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER INDEX app.base_id_idx SET (fillfactor=70);",
            "ALTER INDEX app.base_id_idx RESET (fillfactor);",
            "ALTER INDEX app.base_id_idx SET TABLESPACE pg_default;",
            "ALTER INDEX IF EXISTS app.base_id_idx SET (fillfactor=70);"})
    void alterIndexOfAnotherFileLoadsAndIsMarked(String statement, @TempDir Path dir)
            throws Exception {
        Path project = project(dir,
                "SCHEMA/app/TABLE/base.sql", "CREATE TABLE app.base (id integer);\n"
                        + "CREATE INDEX base_id_idx ON app.base USING btree (id);\n",
                OTHER, "CREATE TABLE app.other (id integer);\n" + statement + "\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/base.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of(OTHER)));
        assertFalse(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/third.sql")));
    }

    @Test
    void attachOfAnotherFilesIndexLoadsAndIsMarked(@TempDir Path dir) throws Exception {
        String last = "SCHEMA/app/TABLE/z.sql";
        Path project = project(dir,
                "SCHEMA/app/TABLE/p.sql", "CREATE TABLE app.p (id integer) PARTITION BY RANGE (id);\n"
                        + "CREATE INDEX p_id_idx ON ONLY app.p USING btree (id);\n",
                "SCHEMA/app/TABLE/p_1.sql", "CREATE TABLE app.p_1 PARTITION OF app.p"
                        + " FOR VALUES FROM (0) TO (10);\n"
                        + "CREATE INDEX p_1_id_idx ON app.p_1 USING btree (id);\n",
                last, "CREATE TABLE app.z (id integer);\n"
                        + "ALTER INDEX app.p_id_idx ATTACH PARTITION app.p_1_id_idx;\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/p_1.sql")));
        assertTrue(db.isTouchedByDirectEdit(Path.of(last)));
        assertFalse(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/third.sql")));
    }

    /**
     * {@code IF EXISTS} skips a missing index without an error. The index may
     * appear in any file later, and that file then changes what this
     * statement does, so the skip ties every file.
     */
    @Test
    void alterIndexIfExistsOfAMissingIndexTiesEveryFile(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                OTHER, "CREATE TABLE app.other (id integer);\n"
                        + "ALTER INDEX IF EXISTS app.absent_idx SET (fillfactor=70);\n");

        PgDatabase db = loadWithoutErrors(project);

        assertTrue(db.hasDirectEditMarks());
        assertTrue(db.isTouchedByDirectEdit(Path.of(OTHER)));
        assertTrue(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/TABLE/third.sql")));
    }

    @Test
    void sameFileEditsLeaveNoMarks(@TempDir Path dir) throws Exception {
        Path project = project(dir,
                "SCHEMA/app/VIEW/v.sql", "CREATE VIEW app.v AS SELECT 1 AS id;\n"
                        + "COMMENT ON COLUMN app.v.id IS 'x';\n",
                "SCHEMA/app/TYPE/t.sql", "CREATE TYPE app.t AS (a integer);\n"
                        + "GRANT USAGE ON TYPE app.t TO PUBLIC;\n",
                "SCHEMA/app/SEQUENCE/s.sql", "CREATE SEQUENCE app.s;\n"
                        + "ALTER SEQUENCE app.s SET UNLOGGED;\n",
                "SCHEMA/app/TABLE/base.sql", "CREATE TABLE app.base (id integer);\n"
                        + "CREATE INDEX base_id_idx ON app.base USING btree (id);\n"
                        + "ALTER INDEX app.base_id_idx SET (fillfactor=70);\n");

        PgDatabase db = loadWithoutErrors(project);

        assertFalse(db.hasDirectEditMarks());
        assertFalse(db.isTouchedByDirectEdit(Path.of("SCHEMA/app/VIEW/v.sql")));
    }

    /**
     * A per-file draft model holds only the objects of the parsed file, so it
     * relies on these statements failing when their target is missing.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "COMMENT ON COLUMN app.absent.id IS 'x';",
            "GRANT USAGE ON TYPE app.absent TO PUBLIC;",
            "ALTER SEQUENCE app.absent SET UNLOGGED;"})
    void aDirectEditOfAMissingObjectIsALoadError(String statement, @TempDir Path dir)
            throws Exception {
        Path project = project(dir,
                OTHER, "CREATE TABLE app.other (id integer);\n" + statement + "\n");

        try (var loader = new PgProjectLoader(project, new CoreSettings())) {
            loader.load();
            assertEquals(1, loader.getErrors().size(), () -> loader.getErrors().toString());
        }
    }

    private static PgDatabase loadWithoutErrors(Path project) throws Exception {
        try (var loader = new PgProjectLoader(project, new CoreSettings())) {
            PgDatabase db = loader.load();
            assertEquals(List.of(), loader.getErrors());
            return db;
        }
    }

    private static Path project(Path dir, String... pathsAndSql) throws IOException {
        Path project = dir.resolve("project");
        write(project, "SCHEMA/app/app.sql", "CREATE SCHEMA app;\n");
        for (int i = 0; i < pathsAndSql.length; i += 2) {
            write(project, pathsAndSql[i], pathsAndSql[i + 1]);
        }
        return project;
    }

    private static void write(Path project, String path, String sql) throws IOException {
        Path file = project.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, sql);
    }
}
