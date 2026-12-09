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
package org.pgcodekeeper.core.database.pg.loader;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.pgcodekeeper.core.database.api.loader.ProjectInputFingerprint;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;

/**
 * Outcome of replacing the objects of changed project files in a retained
 * structural project model.
 */
public sealed interface PgProjectModelPatch {

    /**
     * The model now holds the objects of the changed files.
     *
     * @param routines routine-body snapshot bound to the patched model
     * @param fingerprints fingerprints of the parsed files, sorted by path
     * @param statementsRemoved top-level objects that left the model
     * @param statementsAdded top-level objects that joined the model
     */
    record Applied(ReusableProjectRoutineBodySnapshot routines,
            List<ProjectInputFingerprint> fingerprints,
            int statementsRemoved, int statementsAdded) implements PgProjectModelPatch {

        public Applied {
            Objects.requireNonNull(routines, "routines");
            fingerprints = List.copyOf(fingerprints);
        }
    }

    /**
     * The model and its routine-body snapshot are untouched, the caller has to
     * load the project in full.
     *
     * @param reason why the change cannot be applied in place
     * @param path project-relative file that caused the refusal, or null for
     *        a property of the whole project
     */
    record Refused(Reason reason, Path path) implements PgProjectModelPatch {

        public Refused {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * Why a change cannot be applied in place.
     */
    enum Reason {
        FLAT_LAYOUT,
        OVERRIDES,
        OBJECT_REFERENCES,
        NOT_SCHEMA_OBJECT_FILE,
        SCHEMA_FILE,
        INHERITANCE,
        PARSE_ERROR,
        OUTSIDE_FILE,
        STUB_CHANGED,
        FOREIGN_EDIT,
        DUPLICATE,
        UNLOCATED;

        /**
         * @return the reason as written to telemetry
         */
        public String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
