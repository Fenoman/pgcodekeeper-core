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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class RoutineTextTest {

    private static final String CYRILLIC = "$$SELECT 'Привет'$$";

    @ParameterizedTest
    @ValueSource(strings = {"SELECT 1", CYRILLIC, "-- 😀\nSELECT 1", ""})
    void asciiCyrillicEmojiAndEmptyRoundTrip(String text) {
        assertEquals(text, RoutineText.of(text).toString());
    }

    @Test
    void unpairedSurrogateRoundTripsLosslessly() {
        String malformed = "x\uD800y";

        assertEquals(malformed, RoutineText.of(malformed).toString());
        assertNotEquals(RoutineText.of("x?y"), RoutineText.of(malformed));
    }

    @Test
    void equalTextFromDifferentStringsIsEqualWithSameHash() {
        var first = RoutineText.of(new String(CYRILLIC));
        var second = RoutineText.of(new String(CYRILLIC));

        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertNotEquals(RoutineText.of("a"), RoutineText.of("b"));
    }

    @Test
    void nullTextIsRejected() {
        assertThrows(NullPointerException.class, () -> RoutineText.of(null));
    }

    @Test
    void cyrillicTextIsStoredAsUtf8Bytes() throws ReflectiveOperationException {
        var text = RoutineText.of(CYRILLIC);

        List<Object> stored = new ArrayList<>();
        for (Field field : RoutineText.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                field.setAccessible(true);
                stored.add(field.get(text));
            }
        }

        assertEquals(1, stored.size());
        byte[] bytes = assertInstanceOf(byte[].class, stored.get(0));
        assertEquals(CYRILLIC.getBytes(StandardCharsets.UTF_8).length, bytes.length);
    }
}
