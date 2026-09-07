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
class PgIndexTriggerSnapshotCacheJdbcTest {

    @TempDir
    private Path cacheDirectory;

    @ParameterizedTest(name = "index and trigger snapshot replay {0}")
    @EnumSource(value = TestContainerType.class, names = {"PG_16", "PG_18"})
    void unchangedReadersSkipHashesAndChangedSnapshotsKeepDdlCurrent(
            TestContainerType type) throws Exception {
        String url = type.getUrl();
        var provider = new PgDatabaseProvider();
        try (Connection connection = new PgJdbcConnector(url).getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA pgck_index_trigger_snapshot");
            try {
                statement.execute("""
                        CREATE TABLE pgck_index_trigger_snapshot.records (id integer, value text);
                        CREATE INDEX z_value ON pgck_index_trigger_snapshot.records (lower(value))
                            INCLUDE (id) WHERE value IS NOT NULL;
                        CREATE UNIQUE INDEX a_id ON pgck_index_trigger_snapshot.records (id);
                        CREATE TABLE pgck_index_trigger_snapshot.partitioned (id integer, value text)
                            PARTITION BY RANGE (id);
                        CREATE TABLE pgck_index_trigger_snapshot.part
                            PARTITION OF pgck_index_trigger_snapshot.partitioned FOR VALUES FROM (0) TO (100);
                        CREATE INDEX parent_value ON pgck_index_trigger_snapshot.partitioned (value);
                        CREATE FUNCTION pgck_index_trigger_snapshot.keep_row() RETURNS trigger
                            LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END $$;
                        CREATE TRIGGER z_before BEFORE UPDATE OF value
                            ON pgck_index_trigger_snapshot.records FOR EACH ROW
                            WHEN (OLD.value IS DISTINCT FROM NEW.value)
                            EXECUTE FUNCTION pgck_index_trigger_snapshot.keep_row();
                        CREATE TRIGGER a_after AFTER INSERT
                            ON pgck_index_trigger_snapshot.partitioned FOR EACH ROW
                            EXECUTE FUNCTION pgck_index_trigger_snapshot.keep_row();
                        """);
                Load plain = load(provider, url, null);
                Load cold = load(provider, url, cacheDirectory);
                Load warm = load(provider, url, cacheDirectory);
                assertSameSchema(provider, plain.database(), cold.database());
                assertSameSchema(provider, plain.database(), warm.database());
                assertReplay(warm);

                statement.execute("INSERT INTO pgck_index_trigger_snapshot.records VALUES (1, 'data')");
                Load afterDml = load(provider, url, cacheDirectory);
                assertSameSchema(provider, plain.database(), afterDml.database());
                for (var reader : afterDml.readers()) {
                    assertTrue(reader.fingerprintProbeUsed(), reader.readerName());
                    assertFalse(reader.fingerprintMatched(), reader.readerName());
                    assertEquals(16L, reader.hashPayloadBytes(), reader.readerName());
                    assertEquals(0L, reader.misses(), reader.readerName());
                }
                assertReplay(load(provider, url, cacheDirectory));

                statement.execute("""
                        DROP INDEX pgck_index_trigger_snapshot.z_value;
                        CREATE INDEX z_value ON pgck_index_trigger_snapshot.records (upper(value))
                            INCLUDE (id) WHERE value IS NOT NULL;
                        ALTER TABLE pgck_index_trigger_snapshot.records DISABLE TRIGGER z_before;
                        """);
                Load changed = load(provider, url, cacheDirectory);
                assertSameSchema(provider, load(provider, url, null).database(), changed.database());
                for (var reader : changed.readers()) {
                    assertFalse(reader.fingerprintMatched(), reader.readerName());
                    assertEquals(PgCatalogCacheMode.WARM_CHANGED, reader.mode(), reader.readerName());
                    assertTrue(reader.misses() > 0, reader.readerName());
                }
                String migration = PgCodeKeeperApi.diff(provider, plain.database(),
                        changed.database(), new CoreSettings());
                assertTrue(migration.contains("upper(value)"), migration);
                assertTrue(migration.contains("DISABLE TRIGGER z_before"), migration);
                assertReplay(load(provider, url, cacheDirectory));
            } finally {
                statement.execute("DROP SCHEMA pgck_index_trigger_snapshot CASCADE");
            }
        }
    }

    private static void assertReplay(Load load) {
        assertEquals(2, load.readers().size());
        for (var reader : load.readers()) {
            assertTrue(reader.rows() >= 3, reader.readerName());
            assertEquals(PgCatalogCacheMode.WARM_EXACT, reader.mode(), reader.readerName());
            assertTrue(reader.fingerprintProbeUsed(), reader.readerName());
            assertTrue(reader.fingerprintMatched(), reader.readerName());
            assertEquals(reader.rows(), reader.hits(), reader.readerName());
            assertEquals(0L, reader.misses(), reader.readerName());
            assertEquals(0L, reader.fetchedRows(), reader.readerName());
            assertEquals(0L, reader.hashPayloadBytes(), reader.readerName());
        }
    }

    private static void assertSameSchema(PgDatabaseProvider provider,
            IDatabase expected, IDatabase actual) throws Exception {
        assertEquals("", PgCodeKeeperApi.diff(provider, expected, actual, new CoreSettings()));
        assertEquals("", PgCodeKeeperApi.diff(provider, actual, expected, new CoreSettings()));
    }

    private static Load load(PgDatabaseProvider provider, String url, Path cache) throws Exception {
        var settings = new CoreSettings();
        var events = new ArrayList<PgCatalogReaderCacheTelemetry>();
        settings.setComparisonTelemetry(new IComparisonTelemetry() {
            @Override
            public synchronized void pgCatalogReaderFinished(PgCatalogReaderCacheTelemetry event) {
                if ("PgIndicesReader".equals(event.readerName())
                        || "PgTriggersReader".equals(event.readerName())) {
                    events.add(event);
                }
            }
        });
        settings.setPgParallelCatalogReaders(3);
        settings.setPgCatalogCacheFingerprintProbe(true);
        if (cache != null) {
            settings.setPgCatalogCacheRows(true);
            settings.setPgCatalogCacheDir(cache.toString());
        }
        IDatabase database = provider.getJdbcLoader(url, settings).loadAndAnalyze();
        return new Load(database, List.copyOf(events));
    }

    private record Load(IDatabase database, List<PgCatalogReaderCacheTelemetry> readers) {
    }
}
