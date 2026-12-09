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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pgcodekeeper.core.database.api.schema.DbObjType;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;

class PgSchemaChildMutationTest {

    @Test
    void removeChildDropsTheTableFromLookupsAndChildren() {
        var schema = new PgSchema("app");
        var table = new PgSimpleTable("item");
        var index = new PgIndex("item_idx");
        table.addChild(index);
        schema.addChild(table);
        assertNotNull(schema.getRelation("item"));
        assertSame(index, schema.getIndexByName("item_idx"));

        schema.removeChild(table);

        assertNull(schema.getTable("item"));
        assertNull(schema.getRelation("item"));
        assertNull(schema.getIndexByName("item_idx"));
        assertTrue(schema.getChildren().noneMatch(c -> c == table));
    }

    @Test
    void removeChildRejectsAnotherInstanceUnderTheSameName() {
        var schema = new PgSchema("app");
        var table = new PgSimpleTable("item");
        schema.addChild(table);

        assertThrows(IllegalArgumentException.class,
                () -> schema.removeChild(new PgSimpleTable("item")));
        assertSame(table, schema.getTable("item"));
    }

    @Test
    void removeChildRejectsAMissingChild() {
        var schema = new PgSchema("app");
        assertThrows(IllegalArgumentException.class,
                () -> schema.removeChild(new PgSequence("absent")));
    }

    static Stream<Arguments> patchableKinds() {
        return Stream.of(
                Arguments.of(DbObjType.FUNCTION, (Supplier<AbstractStatement>) () -> new PgFunction("f")),
                Arguments.of(DbObjType.PROCEDURE, (Supplier<AbstractStatement>) () -> new PgProcedure("p")),
                Arguments.of(DbObjType.SEQUENCE, (Supplier<AbstractStatement>) () -> new PgSequence("s")),
                Arguments.of(DbObjType.VIEW, (Supplier<AbstractStatement>) () -> new PgView("v")),
                Arguments.of(DbObjType.DOMAIN, (Supplier<AbstractStatement>) () -> new PgDomain("d")),
                Arguments.of(DbObjType.TYPE, (Supplier<AbstractStatement>) () -> new PgEnumType("e")));
    }

    @ParameterizedTest
    @MethodSource("patchableKinds")
    void removeChildWorksForEveryKindPatchingReplaces(DbObjType type,
            Supplier<AbstractStatement> factory) {
        var schema = new PgSchema("app");
        AbstractStatement child = factory.get();
        schema.addChild(child);
        assertSame(child, schema.getChild(child.getName(), type));

        schema.removeChild(child);

        assertNull(schema.getChild(child.getName(), type));
        assertEquals(0, schema.getChildren().count());
    }

    @Test
    void reorderChildrenFollowsTheComparatorAndKeepsLookups() {
        var schema = new PgSchema("app");
        schema.addChild(new PgFunction("b"));
        schema.addChild(new PgProcedure("c"));
        schema.addChild(new PgFunction("a"));

        schema.reorderChildren(DbObjType.FUNCTION,
                Comparator.comparing(AbstractStatement::getName));

        assertEquals(List.of("a()", "b()", "c()"),
                schema.getChildren().map(AbstractStatement::getName).toList());
        assertNotNull(schema.getFunction("a()"));
        assertNotNull(schema.getChild("c()", DbObjType.PROCEDURE));
    }

    @Test
    void reorderChildrenLeavesOtherKindsAlone() {
        var schema = new PgSchema("app");
        schema.addChild(new PgSequence("s2"));
        schema.addChild(new PgSequence("s1"));
        schema.addChild(new PgFunction("b"));
        schema.addChild(new PgFunction("a"));

        schema.reorderChildren(DbObjType.FUNCTION,
                Comparator.comparing(AbstractStatement::getName));

        assertEquals(List.of("a()", "b()", "s2", "s1"),
                schema.getChildren().map(AbstractStatement::getName).toList());
    }
}
