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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pgcodekeeper.core.api.ComparisonDepth;
import org.pgcodekeeper.core.database.api.loader.ProjectInputFingerprint;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;
import org.pgcodekeeper.core.database.pg.loader.PgProjectLoader;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.routine.RoutineIdentity;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.database.pg.schema.PgSchema;
import org.pgcodekeeper.core.settings.CoreSettings;

class PgDraftLoadAndRoutineMergeTest {

    private static final String F_SQL = "CREATE FUNCTION app.f(integer) RETURNS integer\n"
            + "    LANGUAGE sql AS $$SELECT 1$$;\n"
            + "CREATE FUNCTION app.f(text) RETURNS integer\n"
            + "    LANGUAGE sql AS $$SELECT 2$$;\n";

    @Test
    void draftFilesLoadInTheGivenOrderWithTheirFingerprints(@TempDir Path dir) throws Exception {
        Path project = project(dir);
        Path a = write(project, "SCHEMA/app/FUNCTION/a.sql",
                "CREATE FUNCTION app.a() RETURNS integer LANGUAGE sql AS $$SELECT 1$$;\n");
        Path b = write(project, "SCHEMA/app/FUNCTION/b.sql",
                "CREATE FUNCTION app.b() RETURNS integer LANGUAGE sql AS $$SELECT 2$$;\n");
        PgDatabase draft = draftWith("app");
        var settings = new CoreSettings();

        List<ProjectInputFingerprint> fingerprints;
        try (var loader = new DraftProbe(project, settings)) {
            fingerprints = loader.loadDraft(draft, List.of(b, a));
        }

        assertEquals(List.of(), settings.getErrors());
        assertEquals(List.of("b()", "a()"), draft.getSchema("app").getChildren()
                .map(AbstractStatement::getName).toList());
        assertEquals(List.of(a.toAbsolutePath().normalize(), b.toAbsolutePath().normalize()),
                fingerprints.stream().map(ProjectInputFingerprint::path).toList());
        assertEquals(Files.size(a), fingerprints.get(0).byteCount());
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(a)),
                fingerprints.get(0).sha256());
    }

    @Test
    void removedOverloadLeavesTheRoutineCatalog(@TempDir Path dir) throws Exception {
        Path project = project(dir);
        write(project, "SCHEMA/app/FUNCTION/f.sql", F_SQL);
        var retained = retained(project);
        PgSchema app = retained.db().getSchema("app");
        var text = app.getFunction("f(text)");
        var integer = app.getFunction("f(integer)");
        assertNotNull(retained.routines().newCatalog(retained.db())
                .removeCandidate(RoutineIdentity.from(text)), "the fixture must offer bodies");

        app.removeChild(text);
        var merged = retained.routines().withReplacedRoutines(retained.db(),
                Set.of(RoutineIdentity.from(text)), List.of());

        assertTrue(merged.isCompatibleWith(retained.db()));
        var catalog = merged.newCatalog(retained.db());
        assertNull(catalog.removeCandidate(RoutineIdentity.from(text)));
        assertNotNull(catalog.removeCandidate(RoutineIdentity.from(integer)));
    }

    @Test
    void mergedSnapshotAcceptsRoutinesMovedFromADraft(@TempDir Path dir) throws Exception {
        Path project = project(dir);
        write(project, "SCHEMA/app/FUNCTION/f.sql", F_SQL);
        var retained = retained(project);
        Path g = write(project, "SCHEMA/app/FUNCTION/g.sql",
                "CREATE FUNCTION app.g() RETURNS integer LANGUAGE sql AS $$SELECT 3$$;\n");
        PgDatabase draft = draftWith("app");
        try (var loader = new DraftProbe(project, new CoreSettings())) {
            loader.loadDraft(draft, List.of(g));
        }
        var draftRoutines = ReusableProjectRoutineBodySnapshot.capture(draft,
                ComparisonDepth.STRUCTURAL_ONLY);
        var moved = draft.getSchema("app").getFunction("g()");

        moved.setParent(null);
        retained.db().getSchema("app").addChild(moved);
        var merged = retained.routines().withReplacedRoutines(retained.db(), Set.of(),
                List.of(draftRoutines));

        assertTrue(merged.isCompatibleWith(retained.db()));
        var catalog = merged.newCatalog(retained.db());
        assertNotNull(catalog.removeCandidate(RoutineIdentity.from(moved)));
        assertNotNull(catalog.removeCandidate(RoutineIdentity.from(
                retained.db().getSchema("app").getFunction("f(integer)"))));
    }

    @Test
    void mergeRejectsACollisionWithARemainingRoutine(@TempDir Path dir) throws Exception {
        Path project = project(dir);
        write(project, "SCHEMA/app/FUNCTION/f.sql", F_SQL);
        var retained = retained(project);
        PgDatabase draft = draftWith("app");
        try (var loader = new DraftProbe(project, new CoreSettings())) {
            loader.loadDraft(draft, List.of(project.resolve("SCHEMA/app/FUNCTION/f.sql")));
        }
        var draftRoutines = ReusableProjectRoutineBodySnapshot.capture(draft,
                ComparisonDepth.STRUCTURAL_ONLY);

        assertThrows(IllegalArgumentException.class,
                () -> retained.routines().withReplacedRoutines(retained.db(), Set.of(),
                        List.of(draftRoutines)));
    }

    @Test
    void mergeRejectsAnotherDatabase(@TempDir Path dir) throws Exception {
        Path project = project(dir);
        write(project, "SCHEMA/app/FUNCTION/f.sql", F_SQL);
        var retained = retained(project);

        assertThrows(IllegalArgumentException.class,
                () -> retained.routines().withReplacedRoutines(new PgDatabase(false), Set.of(),
                        List.of()));
    }

    record Retained(PgDatabase db, ReusableProjectRoutineBodySnapshot routines) { }

    /** Loads a project the way a structural comparison retains it. */
    static Retained retained(Path project) throws Exception {
        try (var loader = new PgProjectLoader(project, new CoreSettings())) {
            loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
            PgDatabase db = loader.load();
            assertEquals(List.of(), loader.getErrors());
            loader.comparisonSucceeded();
            var routines = loader.takeReusableProjectRoutineBodySnapshot().orElseThrow();
            db.clearAnalysisLaunchers();
            return new Retained(db, routines);
        }
    }

    static final class DraftProbe extends PgProjectLoader {

        DraftProbe(Path project, CoreSettings settings) {
            super(project, settings);
        }

        List<ProjectInputFingerprint> loadDraft(PgDatabase draft, List<Path> files)
                throws IOException, InterruptedException {
            return loadDraftFiles(draft, files);
        }
    }

    private static PgDatabase draftWith(String schema) {
        var draft = new PgDatabase(false);
        if (draft.getSchema(schema) == null) {
            draft.addChild(new PgSchema(schema));
        }
        return draft;
    }

    private static Path project(Path dir) throws IOException {
        Path project = dir.resolve("project");
        write(project, "SCHEMA/app/app.sql", "CREATE SCHEMA app;\n");
        return project;
    }

    private static Path write(Path project, String path, String sql) throws IOException {
        Path file = project.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, sql);
    }
}
