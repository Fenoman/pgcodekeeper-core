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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.assertSameModel;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.retainedStructuralModel;
import static org.pgcodekeeper.core.it.loader.pg.PgModelParity.structuralSettings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Reason;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Refused;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatcher;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.it.IntegrationTestUtils;
import org.pgcodekeeper.core.monitor.NullMonitor;
import org.pgcodekeeper.core.settings.CoreSettings;

class PgProjectModelPatcherRefusalTest {

    static final String FUNCTION = "SCHEMA/app/FUNCTION/";
    static final String TABLE = "SCHEMA/app/TABLE/";
    static final String ITEM = TABLE + "item.sql";

    @TempDir
    Path dir;

    static Stream<Arguments> refusals() {
        Consumer<Path> none = project -> { };
        return Stream.of(
                Arguments.of("schema file", none, List.of("SCHEMA/app/app.sql"), List.of(),
                        Reason.SCHEMA_FILE),
                Arguments.of("database level file",
                        write("EXTENSION/x.sql", "CREATE EXTENSION x;\n"),
                        List.of("EXTENSION/x.sql"), List.of(), Reason.NOT_SCHEMA_OBJECT_FILE),
                Arguments.of("deleted database level file", none, List.of(),
                        List.of("CAST/c.sql"), Reason.NOT_SCHEMA_OBJECT_FILE),
                Arguments.of("partitioned table", none, List.of(TABLE + "part.sql"), List.of(),
                        Reason.INHERITANCE),
                Arguments.of("partition", none, List.of(TABLE + "part_1.sql"), List.of(),
                        Reason.INHERITANCE),
                Arguments.of("inheriting table", none, List.of(TABLE + "heir.sql"), List.of(),
                        Reason.INHERITANCE),
                Arguments.of("inherited table", none, List.of(TABLE + "base.sql"), List.of(),
                        Reason.INHERITANCE),
                Arguments.of("deleted inherited table", none, List.of(),
                        List.of(TABLE + "base.sql"), Reason.INHERITANCE),
                Arguments.of("typed table", none, List.of(TABLE + "typed.sql"), List.of(),
                        Reason.INHERITANCE),
                Arguments.of("type of a typed table", none, List.of("SCHEMA/app/TYPE/comp_t.sql"),
                        List.of(), Reason.INHERITANCE),
                Arguments.of("syntax error", append(FUNCTION + "f.sql", "CREATE FUNCTION app.broken(;\n"),
                        List.of(FUNCTION + "f.sql"), List.of(), Reason.PARSE_ERROR),
                Arguments.of("alter of a table of another file",
                        append(ITEM, "ALTER TABLE app.ref ADD COLUMN x integer;\n"),
                        List.of(ITEM), List.of(), Reason.PARSE_ERROR),
                Arguments.of("column comment of a table of another file",
                        append(ITEM, "COMMENT ON COLUMN app.ref.id IS 'x';\n"),
                        List.of(ITEM), List.of(), Reason.PARSE_ERROR),
                Arguments.of("index option of a table of another file if the index exists",
                        append(TABLE + "ref.sql",
                                "ALTER INDEX IF EXISTS app.item_qty_idx SET (fillfactor=70);\n"),
                        List.of(TABLE + "ref.sql"), List.of(), Reason.FOREIGN_EDIT),
                Arguments.of("schema comment in a table file",
                        append(ITEM, "COMMENT ON SCHEMA app IS 'x';\n"),
                        List.of(ITEM), List.of(), Reason.PARSE_ERROR),
                Arguments.of("routine of another kind under a taken signature",
                        write(FUNCTION + "p.sql",
                                "CREATE FUNCTION app.p(integer) RETURNS integer\n"
                                        + "    LANGUAGE sql AS $$SELECT 1$$;\n"),
                        List.of(FUNCTION + "p.sql"), List.of(), Reason.DUPLICATE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void refusalLeavesTheModelUntouched(String name, Consumer<Path> edit, List<String> parse,
            List<String> delete, Reason expected) throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());
        edit.accept(project);

        var result = new PgProjectModelPatcher(project, structuralSettings())
                .patch(model, routines.get(), paths(parse), paths(delete), new NullMonitor());

        assertEquals(expected, assertInstanceOf(Refused.class, result).reason());
        assertSameModel(before, model);
        assertTrue(routines.get().isCompatibleWith(model));
    }

    @Test
    void flatLayoutIsRefused() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());
        Files.writeString(project.resolve("structure.properties"), "is_split_by_schema=false\n");

        assertRefused(Reason.FLAT_LAYOUT, project, before, model, routines.get(), ITEM);
    }

    @Test
    void overridesAreRefused() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());
        write("OVERRIDES/SCHEMA/app/TABLE/item.sql", "ALTER TABLE app.item OWNER TO x;\n")
                .accept(project);

        assertRefused(Reason.OVERRIDES, project, before, model, routines.get(), ITEM);
    }

    @Test
    void objectReferencesAreRefused() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, new CoreSettings(), routines);
        PgDatabase before = coldCopy(project, new CoreSettings());

        assertRefused(Reason.OBJECT_REFERENCES, project, before, model, routines.get(), ITEM);
    }

    @Test
    void filesTiedByAForeignEditAreRefused() throws Exception {
        Path project = baseProject();
        write("SCHEMA/app/VIEW/w.sql", "CREATE VIEW app.w AS\n\tSELECT 1 AS one;\n\n"
                + "COMMENT ON COLUMN app.v.id IS 'from w';\n").accept(project);
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());

        assertRefused(Reason.FOREIGN_EDIT, project, before, model, routines.get(),
                "SCHEMA/app/VIEW/v.sql");
        assertRefused(Reason.FOREIGN_EDIT, project, before, model, routines.get(),
                "SCHEMA/app/VIEW/w.sql");
    }

    @Test
    void filesTiedByAnIndexOptionAreRefused() throws Exception {
        Path project = baseProject();
        append(TABLE + "ref.sql", "ALTER INDEX app.item_qty_idx SET (fillfactor=70);\n")
                .accept(project);
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());

        assertRefused(Reason.FOREIGN_EDIT, project, before, model, routines.get(), ITEM);
        assertRefused(Reason.FOREIGN_EDIT, project, before, model, routines.get(),
                TABLE + "ref.sql");
    }

    @Test
    void rootInAnotherFormThanTheLoadersIsRefused() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        PgDatabase model = retainedStructuralModel(project, structuralSettings(), routines);
        PgDatabase before = coldCopy(project, structuralSettings());

        var result = new PgProjectModelPatcher(project.resolve("."), structuralSettings())
                .patch(model, routines.get(), paths(List.of(ITEM)), List.of(), new NullMonitor());

        assertEquals(Reason.OUTSIDE_FILE, assertInstanceOf(Refused.class, result).reason());
        assertSameModel(before, model);
    }

    @Test
    void parseErrorStaysOutOfTheComparisonSettings() throws Exception {
        Path project = baseProject();
        var routines = new AtomicReference<ReusableProjectRoutineBodySnapshot>();
        CoreSettings settings = structuralSettings();
        PgDatabase model = retainedStructuralModel(project, settings, routines);
        append(FUNCTION + "f.sql", "CREATE FUNCTION app.broken(;\n").accept(project);

        var result = new PgProjectModelPatcher(project, settings).patch(model, routines.get(),
                paths(List.of(FUNCTION + "f.sql")), List.of(), new NullMonitor());

        assertEquals(Reason.PARSE_ERROR, assertInstanceOf(Refused.class, result).reason());
        assertEquals(Path.of(FUNCTION + "f.sql"), ((Refused) result).path());
        assertEquals(List.of(), settings.getErrors());
    }

    private static void assertRefused(Reason expected, Path project, PgDatabase before,
            PgDatabase model, ReusableProjectRoutineBodySnapshot routines, String path)
            throws Exception {
        var result = new PgProjectModelPatcher(project, structuralSettings())
                .patch(model, routines, paths(List.of(path)), List.of(), new NullMonitor());

        assertEquals(expected, assertInstanceOf(Refused.class, result).reason());
        assertSameModel(before, model);
        assertTrue(routines.isCompatibleWith(model));
    }

    private static PgDatabase coldCopy(Path project, CoreSettings settings) throws Exception {
        return retainedStructuralModel(project, settings, new AtomicReference<>());
    }

    private Path baseProject() throws IOException, InterruptedException {
        Path project = dir.resolve("project");
        IntegrationTestUtils.createProjectFromDump(new PgDatabaseProvider(), project,
                "patch/patch_base.sql", PgProjectModelPatcherRefusalTest.class);
        return project;
    }

    static List<Path> paths(List<String> paths) {
        return paths.stream().map(Path::of).toList();
    }

    static Consumer<Path> write(String path, String sql) {
        return project -> {
            try {
                Path file = project.resolve(path);
                Files.createDirectories(file.getParent());
                Files.writeString(file, sql);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    static Consumer<Path> append(String path, String sql) {
        return project -> {
            try {
                Files.writeString(project.resolve(path), sql, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }
}
