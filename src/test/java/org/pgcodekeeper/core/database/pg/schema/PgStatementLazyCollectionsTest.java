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
package org.pgcodekeeper.core.database.pg.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;
import org.pgcodekeeper.core.database.api.schema.DbObjType;
import org.pgcodekeeper.core.database.api.schema.ObjectReference;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;

/**
 * Privileges, dependencies and column options exist only once something is
 * added to them, and a statement without them compares and hashes like one
 * whose collections were emptied.
 */
class PgStatementLazyCollectionsTest {

    @Test
    void freshColumnHoldsNoCollections() throws ReflectiveOperationException {
        var column = new PgColumn("c");

        assertNull(field(AbstractStatement.class, "privileges", column));
        assertNull(field(AbstractStatement.class, "deps", column));
        assertNull(field(PgColumn.class, "options", column));
        assertNull(field(PgColumn.class, "fOptions", column));
    }

    @Test
    void clearedPrivilegesCompareAndHashLikeNone() throws ReflectiveOperationException {
        var fresh = new PgSimpleTable("t");
        var cleared = new PgSimpleTable("t");
        cleared.addPrivilege(new PgPrivilege("GRANT", "SELECT", "TABLE public.t", "reader", false));
        // a hash taken while the privilege is there must not survive the clear
        cleared.hashCode();

        cleared.clearPrivileges();

        assertTrue(fresh.compare(cleared));
        assertTrue(cleared.compare(fresh));
        assertEquals(fresh.hashCode(), cleared.hashCode());
        assertNull(field(AbstractStatement.class, "privileges", cleared));
    }

    @Test
    void removedLastOptionComparesLikeNone() throws ReflectiveOperationException {
        var fresh = new PgColumn("c");
        var emptied = new PgColumn("c");
        emptied.addOption("n_distinct", "1");
        // a hash taken while the option is there must not survive the removal
        emptied.hashCode();

        emptied.removeOption("n_distinct");

        assertTrue(fresh.compare(emptied));
        assertTrue(emptied.compare(fresh));
        assertEquals(fresh.hashCode(), emptied.hashCode());
        assertNull(field(PgColumn.class, "options", emptied));
    }

    @Test
    void privilegesOfFreshStatementAreEmptyAndReadOnly() {
        var column = new PgColumn("c");
        var privilege = new PgPrivilege("GRANT", "SELECT", "TABLE public.t", "reader", false);
        var reference = new ObjectReference("public", "t", DbObjType.TABLE);

        assertTrue(column.getPrivileges().isEmpty());
        assertTrue(column.getDependencies().isEmpty());
        assertTrue(column.getOptions().isEmpty());
        assertTrue(column.getForeignOptions().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> column.getPrivileges().add(privilege));
        assertThrows(UnsupportedOperationException.class, () -> column.getDependencies().add(reference));
        assertThrows(UnsupportedOperationException.class, () -> column.getOptions().put("k", "v"));
        assertThrows(UnsupportedOperationException.class, () -> column.getForeignOptions().put("k", "v"));
    }

    @Test
    void filledCollectionsAreReadOnly() {
        var column = new PgColumn("c");
        var privilege = new PgPrivilege("GRANT", "SELECT", "TABLE public.t", "reader", false);
        var reference = new ObjectReference("public", "t", DbObjType.TABLE);
        column.addPrivilege(privilege);
        column.addDependency(reference);
        column.addOption("n_distinct", "1");
        column.addForeignOption("column_name", "c");

        // a write through a getter would change the object without resetting its hash
        assertThrows(UnsupportedOperationException.class, () -> column.getPrivileges().clear());
        assertThrows(UnsupportedOperationException.class, () -> column.getDependencies().clear());
        assertThrows(UnsupportedOperationException.class, () -> column.getOptions().clear());
        assertThrows(UnsupportedOperationException.class, () -> column.getForeignOptions().clear());
    }

    private static Object field(Class<?> owner, String name, Object target) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
