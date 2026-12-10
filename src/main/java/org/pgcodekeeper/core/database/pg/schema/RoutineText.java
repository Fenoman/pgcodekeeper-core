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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable text of a routine body, kept as UTF-8.
 * <p>
 * Why. A routine body with a single character outside Latin-1, a Cyrillic
 * comment for instance, makes a {@link String} store the whole body in
 * UTF-16 at two bytes per character. UTF-8 keeps the ASCII part, usually
 * most of the body, at one byte per character.
 * <p>
 * Text that UTF-8 cannot carry losslessly, a string with an unpaired
 * surrogate, stays a {@link String}, so {@link #toString()} always returns
 * the original text.
 * <p>
 * Equality. Two texts are equal exactly when their strings are equal. One
 * object is meant to be shared by reference between the project and the
 * database model, the way the routine body exchange shares it.
 */
public final class RoutineText {

    /** Either UTF-8 bytes or, for text UTF-8 cannot carry, the string itself. */
    private final Object value;
    private final int hash;

    private RoutineText(Object value, int hash) {
        this.value = value;
        this.hash = hash;
    }

    /**
     * Creates the text of a routine body.
     *
     * @param text the body text
     * @return the immutable text
     */
    public static RoutineText of(String text) {
        Objects.requireNonNull(text, "text");
        if (hasUnpairedSurrogate(text)) {
            return new RoutineText(text, text.hashCode());
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new RoutineText(bytes, Arrays.hashCode(bytes));
    }

    private static boolean hasUnpairedSurrogate(String text) {
        for (int i = 0, length = text.length(); i < length; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)
                    && i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return value instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8)
                : (String) value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof RoutineText other) || hash != other.hash) {
            return false;
        }
        if (value instanceof byte[] bytes) {
            return other.value instanceof byte[] otherBytes && Arrays.equals(bytes, otherBytes);
        }
        return value.equals(other.value);
    }

    @Override
    public int hashCode() {
        return hash;
    }
}
