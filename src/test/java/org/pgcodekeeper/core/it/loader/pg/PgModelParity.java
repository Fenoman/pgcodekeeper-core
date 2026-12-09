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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.pgcodekeeper.core.api.ComparisonDepth;
import org.pgcodekeeper.core.api.PgCodeKeeperApi;
import org.pgcodekeeper.core.database.api.schema.ObjectLocation;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.loader.PgProjectLoader;
import org.pgcodekeeper.core.database.pg.project.PgWorkDirs;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.schema.PgAbstractTable;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.database.pg.schema.PgSchema;
import org.pgcodekeeper.core.settings.CoreSettings;
import org.pgcodekeeper.core.settings.ISettings;

/**
 * Builds project models the way a structural comparison retains them and
 * compares two models down to the order of their children.
 */
final class PgModelParity {

    private PgModelParity() {
    }

    /**
     * @return settings of a structural comparison, which does not collect
     *         object references
     */
    static CoreSettings structuralSettings() {
        return new CoreSettings() {
            @Override
            public boolean isCollectObjectReferences() {
                return false;
            }
        };
    }

    /**
     * Loads a project, captures its routine bodies and releases the analysis
     * launchers, as the plugin does with a model it retains.
     */
    static PgDatabase retainedStructuralModel(Path root, ISettings settings,
            AtomicReference<ReusableProjectRoutineBodySnapshot> routines)
            throws IOException, InterruptedException {
        try (var loader = new PgProjectLoader(root, settings)) {
            loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
            PgDatabase db = loader.load();
            assertEquals(List.of(), loader.getErrors(), "the project must load cleanly");
            loader.comparisonSucceeded();
            routines.set(loader.takeReusableProjectRoutineBodySnapshot().orElseThrow());
            db.clearAnalysisLaunchers();
            return db;
        }
    }

    /**
     * Asserts that two models produce no migration in either direction and
     * hold their objects in the same order.
     */
    static void assertSameModel(PgDatabase expected, PgDatabase actual)
            throws IOException, InterruptedException {
        var provider = new PgDatabaseProvider();
        assertEquals("", PgCodeKeeperApi.diff(provider, expected, actual, new CoreSettings()).trim(),
                "expected -> actual");
        assertEquals("", PgCodeKeeperApi.diff(provider, actual, expected, new CoreSettings()).trim(),
                "actual -> expected");
        assertEquals(layout(expected), layout(actual));
    }

    private static List<String> layout(PgDatabase db) {
        var workDirs = new PgWorkDirs();
        List<String> lines = new ArrayList<>();
        for (PgSchema schema : db.getSchemas()) {
            lines.add("schema " + schema.getName());
            schema.getChildren().forEach(child -> {
                lines.add(describe(child, workDirs));
                if (child instanceof PgAbstractTable table) {
                    lines.add("  columns " + table.getColumns().stream()
                            .map(column -> column.getName()).toList());
                }
            });
        }
        return lines;
    }

    private static String describe(AbstractStatement child, PgWorkDirs workDirs) {
        ObjectLocation location = child.getLocation();
        return child.getStatementType() + " " + child.getName() + " "
                + workDirs.getRelativeFilePath(child) + " "
                + (location == null ? null : location.getFilePath());
    }
}
