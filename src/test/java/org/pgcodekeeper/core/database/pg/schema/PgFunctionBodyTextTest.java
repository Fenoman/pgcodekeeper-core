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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;
import org.pgcodekeeper.core.script.SQLScript;
import org.pgcodekeeper.core.settings.CoreSettings;

/**
 * A PostgreSQL routine keeps its body as {@link RoutineText}: the generated
 * SQL carries the exact text, and a copy shares the same body object.
 */
class PgFunctionBodyTextTest {

    private static final String BODY = "$$SELECT 'Привет'$$";

    @Test
    void functionStoresBodyAsRoutineText() throws ReflectiveOperationException {
        var function = function("f");
        function.setBody(BODY);

        Field body = PgAbstractFunction.class.getDeclaredField("body");
        body.setAccessible(true);
        assertInstanceOf(RoutineText.class, body.get(function));
    }

    @Test
    void functionSqlIsUnchangedForCyrillicBody() {
        var function = function("f");
        function.setBody(BODY);

        var script = new SQLScript(new CoreSettings(), function.getSeparator());
        function.getCreationSQL(script);

        assertTrue(script.getFullScript().contains("AS " + BODY + ";"),
                () -> "unexpected SQL: " + script.getFullScript());
    }

    @Test
    void copySharesTheBodyObject() {
        var function = function("f");
        var body = RoutineText.of(BODY);
        function.setBody(body);

        var copy = (PgAbstractFunction) function.shallowCopy();

        assertTrue(copy.hasBodyReference(body));
        assertFalse(copy.hasBodyReference(RoutineText.of(BODY)));
    }

    private static PgFunction function(String name) {
        var schema = new PgSchema("public");
        var function = new PgFunction(name);
        function.setReturns("text");
        function.setLanguageCost("sql", null);
        schema.addChild(function);
        return function;
    }
}
