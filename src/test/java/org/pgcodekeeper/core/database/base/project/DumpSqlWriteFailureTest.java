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
package org.pgcodekeeper.core.database.base.project;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pgcodekeeper.core.Consts;
import org.pgcodekeeper.core.database.pg.project.PgModelExporter;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.settings.CoreSettings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * A SQL file whose bytes do not reach the disk must fail the export.
 * <p>
 * An exporter that reports success over a short write leaves a truncated
 * file in the project, and a partial update then drops its snapshot instead
 * of rolling back. The disk filling up, a quota or a network file system
 * failing on close all look like this: the file opens, and the write or the
 * close fails.
 */
class DumpSqlWriteFailureTest {

    private static final String SQL = "CREATE TABLE public.t1 (\n\tc1 integer\n);";

    @Test
    void testFailedWriteFailsTheDump(@TempDir Path projectDir) {
        IOException diskFull = new IOException("No space left on device");
        OutputStream stream = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw diskFull;
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                throw diskFull;
            }
        };

        IOException thrown = Assertions.assertThrows(IOException.class,
                () -> exporterWriting(projectDir, stream).dumpSQL(SQL, projectDir.resolve("t1.sql")),
                "a write that did not reach the disk must fail the export, or the project keeps "
                        + "a truncated file and the rollback never runs");
        Assertions.assertSame(diskFull, thrown, "the failure must keep its own cause");
    }

    @Test
    void testFailedCloseFailsTheDump(@TempDir Path projectDir) {
        IOException closeFailure = new IOException("Input/output error");
        var written = new ByteArrayOutputStream();
        OutputStream stream = new OutputStream() {
            @Override
            public void write(int b) {
                written.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                written.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                throw closeFailure;
            }
        };

        IOException thrown = Assertions.assertThrows(IOException.class,
                () -> exporterWriting(projectDir, stream).dumpSQL(SQL, projectDir.resolve("t1.sql")),
                "a close that failed may have lost the tail of the file, so it must fail the export");
        Assertions.assertSame(closeFailure, thrown, "the failure must keep its own cause");
        Assertions.assertEquals(SQL + "\n", written.toString(StandardCharsets.UTF_8),
                "the bytes handed to the stream are the statement and one line feed");
    }

    private static AbstractModelExporter exporterWriting(Path projectDir, OutputStream stream) {
        return new PgModelExporter(projectDir, new PgDatabase(false), Consts.UTF_8, new CoreSettings()) {
            @Override
            protected OutputStream openSqlFile(Path path) {
                return stream;
            }
        };
    }
}
