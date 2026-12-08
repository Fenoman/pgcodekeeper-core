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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pgcodekeeper.core.api.PgCodeKeeperApi;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.jdbc.PgJdbcConnector;
import org.pgcodekeeper.core.database.pg.jdbc.PgJdbcUtils;
import org.pgcodekeeper.core.database.pg.jdbc.PgTablesReader;
import org.pgcodekeeper.core.database.pg.loader.PgJdbcLoader;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.settings.CoreSettings;
import org.pgcodekeeper.core.utils.testcontainer.TestContainerType;

@ResourceLock(AbstractPgGpJdbcLoaderTest.SHARED_PG_TEST_DATABASE)
class PgTableColumnOptionsJdbcTest {

    private static final String SCHEMA = "pgck_column_options";

    @TempDir
    private Path cacheDirectory;

    @ParameterizedTest(name = "sparse column options {0}")
    @EnumSource(value = TestContainerType.class, names = {"PG_16", "PG_18"})
    void emptyArraysAreOmittedAndPopulatedArraysKeepColumnPositions(TestContainerType type) throws Exception {
        String url = type.getUrl();
        try (Connection connection = new PgJdbcConnector(url).getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
            try {
                statement.execute("""
                        CREATE TABLE pgck_column_options.plain (id integer NOT NULL, caption text DEFAULT 'kept');
                        CREATE TABLE pgck_column_options.mixed (
                            first_col integer, dropped integer, configured text, last_col integer);
                        ALTER TABLE pgck_column_options.mixed DROP COLUMN dropped;
                        ALTER TABLE pgck_column_options.mixed ALTER COLUMN configured SET (n_distinct = 0.25);
                        CREATE TABLE pgck_column_options.inherited (extra integer)
                            INHERITS (pgck_column_options.mixed);
                        ALTER TABLE pgck_column_options.inherited ALTER COLUMN configured
                            SET (n_distinct_inherited = 0.5);
                        CREATE FOREIGN DATA WRAPPER pgck_column_options_fdw NO HANDLER;
                        CREATE SERVER pgck_column_options_server FOREIGN DATA WRAPPER pgck_column_options_fdw;
                        CREATE FOREIGN TABLE pgck_column_options.foreign_record (
                            first_col integer, configured text OPTIONS (remote_name 'value'), last_col integer)
                            SERVER pgck_column_options_server;
                        """);
                assertServerWritesAttver(connection);
                assertCatalogArrays(connection);

                PgDatabase plain = load(url, false);
                assertModelOptions(plain);
                assertSameSchema(plain, load(url, true));
                assertSameSchema(plain, load(url, true));

                statement.execute("""
                        ALTER TABLE pgck_column_options.plain ALTER COLUMN id SET (n_distinct = 0.125);
                        ALTER FOREIGN TABLE pgck_column_options.foreign_record
                            ALTER COLUMN configured OPTIONS (DROP remote_name);
                        """);
                PgDatabase changed = load(url, true);
                assertSameSchema(load(url, false), changed);
                assertEquals(Map.of("n_distinct", "'0.125'"),
                        changed.getSchema(SCHEMA).getTable("plain").getColumn("id").getOptions());
                assertTrue(changed.getSchema(SCHEMA).getTable("foreign_record")
                        .getColumn("configured").getForeignOptions().isEmpty());
                String migration = PgCodeKeeperApi.diff(new PgDatabaseProvider(), plain, changed, settings());
                assertTrue(migration.contains("n_distinct='0.125'"), migration);
                assertTrue(migration.contains("DROP remote_name"), migration);
                assertSameSchema(changed, load(url, true));

                statement.execute("""
                        ALTER TABLE pgck_column_options.plain ALTER COLUMN id RESET (n_distinct);
                        ALTER FOREIGN TABLE pgck_column_options.foreign_record
                            ALTER COLUMN configured OPTIONS (ADD remote_name 'value');
                        """);
                assertSameSchema(plain, load(url, true));
                assertCatalogArrays(connection);
            } finally {
                statement.execute("DROP SCHEMA pgck_column_options CASCADE");
                statement.execute("DROP FOREIGN DATA WRAPPER IF EXISTS pgck_column_options_fdw CASCADE");
            }
        }
    }

    /**
     * Checks that the server wrote {@code pg_attver} into the options of a new
     * column. The catalog query drops that entry, and the assertions on the
     * column options below only show it does when the entry is there to drop:
     * on a server that does not write it they pass without exercising the
     * filter at all.
     */
    private static void assertServerWritesAttver(Connection connection) throws SQLException {
        String version = connection.getMetaData().getDatabaseProductVersion();
        try (var statement = connection.createStatement();
                ResultSet result = statement.executeQuery("""
                        SELECT pg_catalog.array_to_string(a.attoptions, ',')
                        FROM pg_catalog.pg_attribute a
                        WHERE a.attrelid = 'pgck_column_options.plain'::pg_catalog.regclass
                            AND a.attname = 'id'""")) {
            assertTrue(result.next());
            String raw = result.getString(1);
            assertTrue(raw != null && raw.startsWith("pg_attver="),
                    "PostgreSQL " + version + " must store pg_attver in the options of a new column, "
                            + "or this test does not exercise the filter at all. attoptions: " + raw);
        }
    }

    private static void assertCatalogArrays(Connection connection) throws Exception {
        var loader = mock(PgJdbcLoader.class);
        when(loader.getSettings()).thenReturn(settings());
        when(loader.getSchemas()).thenReturn("'pgck_column_options'::pg_catalog.regnamespace::oid");
        when(loader.getVersion()).thenReturn(connection.getMetaData().getDatabaseMajorVersion() * 10000);
        String query = new PgTablesReader(loader).makeQuery().build();
        int rows = 0;
        try (var statement = connection.createStatement()) {
            statement.execute("SET search_path TO pg_catalog");
            try (ResultSet result = statement.executeQuery(query)) {
                while (result.next()) {
                    rows++;
                    String name = result.getString("relname");
                    String[] options = PgJdbcUtils.getColArray(result, "col_options", true);
                    String[] foreign = PgJdbcUtils.getColArray(result, "col_foptions", true);
                    switch (name) {
                        case "plain" -> {
                            assertNull(options);
                            assertNull(foreign);
                        }
                        case "mixed" -> {
                            assertArrayEquals(new String[] {null, "n_distinct=0.25", null}, options);
                            assertNull(foreign);
                        }
                        case "inherited" -> {
                            assertArrayEquals(new String[] {null, "n_distinct_inherited=0.5", null, null}, options);
                            assertNull(foreign);
                        }
                        case "foreign_record" -> {
                            assertNull(options);
                            assertArrayEquals(new String[] {null, "remote_name=value", null}, foreign);
                        }
                        default -> throw new AssertionError(name);
                    }
                }
            }
        }
        assertEquals(4, rows);
    }

    private static void assertModelOptions(PgDatabase database) {
        var schema = database.getSchema(SCHEMA);
        assertEquals(Map.of("n_distinct", "'0.25'"), schema.getTable("mixed").getColumn("configured").getOptions());
        var inherited = schema.getTable("inherited").getColumn("configured");
        assertTrue(inherited.isInherit());
        assertEquals(Map.of("n_distinct_inherited", "'0.5'"), inherited.getOptions());
        assertEquals(Map.of("remote_name", "'value'"),
                schema.getTable("foreign_record").getColumn("configured").getForeignOptions());
    }

    private static CoreSettings settings() {
        var settings = new CoreSettings();
        settings.setIgnorePrivileges(true);
        return settings;
    }

    private PgDatabase load(String url, boolean cached) throws Exception {
        var settings = settings();
        settings.setPgCatalogCacheRows(cached);
        settings.setPgCatalogCacheDir(cacheDirectory.toString());
        settings.setPgCatalogCacheFingerprintProbe(true);
        return (PgDatabase) new PgDatabaseProvider().getJdbcLoader(url, settings).loadAndAnalyze();
    }

    private static void assertSameSchema(PgDatabase expected, PgDatabase actual) throws Exception {
        assertEquals("", PgCodeKeeperApi.diff(new PgDatabaseProvider(), expected, actual, settings()));
        assertEquals("", PgCodeKeeperApi.diff(new PgDatabaseProvider(), actual, expected, settings()));
    }
}
