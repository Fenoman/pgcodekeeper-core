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
package org.pgcodekeeper.core.it.jdbc.pg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pgcodekeeper.core.api.PgCodeKeeperApi;
import org.pgcodekeeper.core.database.api.schema.IDatabase;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.jdbc.PgJdbcConnector;
import org.pgcodekeeper.core.settings.CoreSettings;
import org.pgcodekeeper.core.telemetry.IComparisonTelemetry;
import org.pgcodekeeper.core.telemetry.PgCatalogCacheMode;
import org.pgcodekeeper.core.telemetry.PgCatalogReaderCacheTelemetry;
import org.pgcodekeeper.core.utils.testcontainer.TestContainerType;

@ResourceLock(AbstractPgGpJdbcLoaderTest.SHARED_PG_TEST_DATABASE)
class PgTablesSnapshotCacheJdbcTest {

    @TempDir
    private Path cacheDirectory;

    @ParameterizedTest(name = "table snapshot replay {0}")
    @EnumSource(value = TestContainerType.class, names = {"PG_16", "PG_18"})
    void unchangedTablesSkipTheHashQueryAndChangedSnapshotsStayCurrent(
            TestContainerType type) throws Exception {
        String url = type.getUrl();
        var provider = new PgDatabaseProvider();
        try (Connection connection = new PgJdbcConnector(url).getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA pgck_table_snapshot");
            try {
                statement.execute("""
                        CREATE TABLE pgck_table_snapshot.z_parent (
                            id integer NOT NULL, label text DEFAULT 'initial');
                        CREATE TABLE pgck_table_snapshot.a_child (extra integer)
                            INHERITS (pgck_table_snapshot.z_parent);
                        CREATE TABLE pgck_table_snapshot.p_root (id integer)
                            PARTITION BY RANGE (id);
                        CREATE TABLE pgck_table_snapshot.p_leaf
                            PARTITION OF pgck_table_snapshot.p_root
                            FOR VALUES FROM (0) TO (100);
                        CREATE TYPE pgck_table_snapshot.row_type AS (value integer);
                        CREATE TABLE pgck_table_snapshot.typed OF pgck_table_snapshot.row_type;
                        COMMENT ON COLUMN pgck_table_snapshot.z_parent.label IS 'kept in cache';
                        GRANT SELECT ON pgck_table_snapshot.z_parent TO PUBLIC;
                        """);

                Load plain = load(provider, url, null);
                Load cold = load(provider, url, cacheDirectory);
                Load warm = load(provider, url, cacheDirectory);
                assertSameSchema(provider, plain.database(), cold.database());
                assertSameSchema(provider, plain.database(), warm.database());
                assertTrue(cold.tables().rows() >= 5,
                        "the fixture must exercise multiple table kinds");
                assertEquals(PgCatalogCacheMode.COLD, cold.tables().mode());
                assertSnapshotReplay(warm.tables());

                // Row data changes the transaction snapshot without changing DDL.
                statement.execute("INSERT INTO pgck_table_snapshot.z_parent VALUES (1, 'data only')");
                Load afterDml = load(provider, url, cacheDirectory);
                assertSameSchema(provider, plain.database(), afterDml.database());
                assertTrue(afterDml.tables().fingerprintProbeUsed());
                assertFalse(afterDml.tables().fingerprintMatched());
                assertEquals(16L, afterDml.tables().hashPayloadBytes(),
                        "a different snapshot must validate the table rows on the server");
                assertEquals(0L, afterDml.tables().misses());
                assertSnapshotReplay(load(provider, url, cacheDirectory).tables());

                statement.execute("ALTER TABLE pgck_table_snapshot.z_parent ADD COLUMN note text");
                Load afterDdl = load(provider, url, cacheDirectory);
                assertSameSchema(provider, load(provider, url, null).database(), afterDdl.database());
                assertFalse(afterDdl.tables().fingerprintMatched());
                assertEquals(PgCatalogCacheMode.WARM_CHANGED, afterDdl.tables().mode());
                assertTrue(afterDdl.tables().misses() >= 2,
                        "the parent and its inherited child must both refresh");
                String migration = PgCodeKeeperApi.diff(provider, plain.database(),
                        afterDdl.database(), new CoreSettings());
                assertTrue(migration.contains("ADD COLUMN note text"), migration);
                assertSnapshotReplay(load(provider, url, cacheDirectory).tables());
            } finally {
                statement.execute("DROP SCHEMA pgck_table_snapshot CASCADE");
            }
        }
    }

    private static void assertSnapshotReplay(PgCatalogReaderCacheTelemetry tables) {
        assertEquals(PgCatalogCacheMode.WARM_EXACT, tables.mode());
        assertTrue(tables.fingerprintProbeUsed(),
                "the real Tables reader must opt into snapshot replay");
        assertTrue(tables.fingerprintMatched());
        assertEquals(tables.rows(), tables.hits());
        assertEquals(0L, tables.misses());
        assertEquals(0L, tables.fetchedRows());
        assertEquals(0L, tables.hashPayloadBytes(),
                "the same snapshot must not run another table hash query");
    }

    private static void assertSameSchema(PgDatabaseProvider provider,
            IDatabase expected, IDatabase actual) throws Exception {
        var settings = new CoreSettings();
        assertEquals("", PgCodeKeeperApi.diff(provider, expected, actual, settings));
        assertEquals("", PgCodeKeeperApi.diff(provider, actual, expected, settings));
    }

    private static Load load(PgDatabaseProvider provider, String url, Path cache)
            throws Exception {
        var settings = new CoreSettings();
        var telemetry = new RecordingTelemetry();
        settings.setComparisonTelemetry(telemetry);
        settings.setIgnorePrivileges(false);
        settings.setPgParallelCatalogReaders(3);
        settings.setPgCatalogCacheFingerprintProbe(true);
        if (cache != null) {
            settings.setPgCatalogCacheRows(true);
            settings.setPgCatalogCacheDir(cache.toString());
        }
        IDatabase database = provider.getJdbcLoader(url, settings).loadAndAnalyze();
        PgCatalogReaderCacheTelemetry tables = cache == null ? null : telemetry.events.stream()
                .filter(event -> "PgTablesReader".equals(event.readerName()))
                .findFirst().orElseThrow();
        return new Load(database, tables);
    }

    private record Load(IDatabase database, PgCatalogReaderCacheTelemetry tables) {
    }

    private static final class RecordingTelemetry implements IComparisonTelemetry {
        private final List<PgCatalogReaderCacheTelemetry> events = new ArrayList<>();

        @Override
        public synchronized void pgCatalogReaderFinished(PgCatalogReaderCacheTelemetry event) {
            events.add(event);
        }
    }
}
