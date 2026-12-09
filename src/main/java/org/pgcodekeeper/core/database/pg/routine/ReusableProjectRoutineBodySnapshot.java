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
package org.pgcodekeeper.core.database.pg.routine;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.pgcodekeeper.core.api.ComparisonDepth;
import org.pgcodekeeper.core.database.api.launcher.IAnalysisLauncher;
import org.pgcodekeeper.core.database.pg.parser.launcher.PgFuncProcAnalysisLauncher;
import org.pgcodekeeper.core.database.pg.schema.PgAbstractFunction;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.database.pg.schema.PgSchema;

/**
 * Immutable routine-body payload retained with one completed project
 * model. Each comparison creates a fresh one-shot catalog from this snapshot.
 * The owner must hold the same exclusive generation lease as the associated
 * model while a catalog is in use.
 */
public final class ReusableProjectRoutineBodySnapshot {

    private final PgDatabase sourceDatabase;
    private final ComparisonDepth depth;
    private final Map<RoutineIdentity, Entry> entries;
    private final Set<RoutineIdentity> ambiguous;

    private ReusableProjectRoutineBodySnapshot(PgDatabase sourceDatabase,
            ComparisonDepth depth,
            Map<RoutineIdentity, Entry> entries,
            Set<RoutineIdentity> ambiguous) {
        this.sourceDatabase = Objects.requireNonNull(
                sourceDatabase, "sourceDatabase");
        this.depth = Objects.requireNonNull(depth, "depth");
        this.entries = Map.copyOf(entries);
        this.ambiguous = Set.copyOf(ambiguous);
    }

    /**
     * Captures exact final-model identities and immutable body payloads before
     * the comparison releases the project launchers.
     */
    public static ReusableProjectRoutineBodySnapshot capture(PgDatabase database) {
        return capture(database, ComparisonDepth.FULL);
    }

    /**
     * Captures a model for one comparison depth. Structural snapshots retain
     * the canonical body and fingerprint but release the raw analysis input.
     */
    public static ReusableProjectRoutineBodySnapshot capture(PgDatabase database,
            ComparisonDepth depth) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(depth, "depth");
        var entries = new LinkedHashMap<RoutineIdentity, Entry>();
        var ambiguous = new HashSet<>(
                database.copyProjectRoutineBodyDuplicates());

        for (IAnalysisLauncher launcher : database.getAnalysisLaunchers()) {
            if (!(launcher instanceof PgFuncProcAnalysisLauncher routineLauncher)) {
                continue;
            }
            ProjectRoutineBodyCandidate candidate =
                    routineLauncher.projectRoutineBodyCandidate(database);
            if (candidate == null) {
                continue;
            }
            Entry entry = candidate.snapshotEntry();
            if (depth == ComparisonDepth.STRUCTURAL_ONLY) {
                entry = new Entry(entry.identity(), entry.body().withoutRaw(), entry.authorization());
            }
            RoutineIdentity identity = entry.identity();
            if (ambiguous.contains(identity)) {
                continue;
            }
            Entry previous = entries.putIfAbsent(identity, entry);
            if (previous != null) {
                entries.remove(identity);
                ambiguous.add(identity);
            }
        }
        return new ReusableProjectRoutineBodySnapshot(
                database, depth, entries, ambiguous);
    }

    /**
     * Derives the snapshot of a model whose routines were partly replaced in
     * place. Entries of removed routines leave the snapshot, and entries of
     * snapshots captured on draft models join it once their routines moved
     * into the model.
     *
     * @param database the model this snapshot was captured on
     * @param removed identities of routines that left the model
     * @param added snapshots of draft models whose routines joined it
     * @return snapshot bound to the same model
     * @throws IllegalArgumentException if the model or a depth differs, or an
     *         added identity is still provided by a remaining routine
     */
    public ReusableProjectRoutineBodySnapshot withReplacedRoutines(
            PgDatabase database, Set<RoutineIdentity> removed,
            List<ReusableProjectRoutineBodySnapshot> added) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(removed, "removed");
        Objects.requireNonNull(added, "added");
        if (database != sourceDatabase) {
            throw new IllegalArgumentException(
                    "Routine snapshot belongs to another model");
        }
        var mergedEntries = new LinkedHashMap<>(entries);
        mergedEntries.keySet().removeAll(removed);
        var mergedAmbiguous = new HashSet<>(ambiguous);
        mergedAmbiguous.removeAll(removed);
        for (ReusableProjectRoutineBodySnapshot draft : added) {
            if (draft.depth != depth) {
                throw new IllegalArgumentException(
                        "Routine snapshot depths differ: " + depth + ", " + draft.depth);
            }
            for (Entry entry : draft.entries.values()) {
                RoutineIdentity identity = entry.identity();
                if (mergedAmbiguous.contains(identity)
                        || mergedEntries.putIfAbsent(identity, entry) != null) {
                    throw new IllegalArgumentException(
                            "Routine is already provided: " + identity);
                }
            }
            for (RoutineIdentity identity : draft.ambiguous) {
                if (mergedEntries.containsKey(identity)) {
                    throw new IllegalArgumentException(
                            "Routine is already provided: " + identity);
                }
                mergedAmbiguous.add(identity);
            }
        }
        return new ReusableProjectRoutineBodySnapshot(
                database, depth, mergedEntries, mergedAmbiguous);
    }

    /**
     * Returns the comparison depth this capture was made for. A model that
     * released its launchers looks exactly like an analyzed one, so this is
     * the only witness a consumer requiring full analysis can check.
     */
    public ComparisonDepth depth() {
        return depth;
    }

    /**
     * Creates an independent catalog whose candidates may be consumed once.
     * Entries no longer attached to the exact model object are omitted so the
     * JDBC side falls back to residual body fetching.
     */
    public ProjectRoutineBodyCatalog newCatalog(PgDatabase database) {
        Objects.requireNonNull(database, "database");
        if (database != sourceDatabase) {
            return ProjectRoutineBodyCatalog.fromSnapshot(
                    new HashMap<>(), new HashSet<>(ambiguous));
        }
        var candidates = new HashMap<RoutineIdentity, ProjectRoutineBodyCandidate>(
                ProjectRoutineBodyCatalog.hashCapacity(entries.size()));
        for (Entry entry : entries.values()) {
            if (!entry.isAttachedTo(database)) {
                continue;
            }
            var source = OwnedRoutineBodySource.exchangeCandidate(
                    entry.body(), entry.authorization());
            candidates.put(entry.identity(),
                    new ProjectRoutineBodyCandidate(entry.identity(), source));
        }
        return ProjectRoutineBodyCatalog.fromSnapshot(
                candidates, new HashSet<>(ambiguous));
    }

    /**
     * Verifies that every reusable candidate still belongs to the exact model.
     */
    public boolean isCompatibleWith(PgDatabase database) {
        Objects.requireNonNull(database, "database");
        if (database != sourceDatabase) {
            return false;
        }
        for (Entry entry : entries.values()) {
            if (!entry.isAttachedTo(database)) {
                return false;
            }
        }
        return true;
    }

    record Entry(RoutineIdentity identity, RoutineBody body,
                 RoutineBodyAuthorization authorization) {

        Entry {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(authorization, "authorization");
            if (!body.measure().equals(authorization.fingerprint())) {
                throw new IllegalArgumentException(
                        "Routine body and authorization fingerprints differ");
            }
        }

        private boolean isAttachedTo(PgDatabase database) {
            PgSchema schema = database.getSchema(identity.schemaName());
            if (schema == null) {
                return false;
            }
            Object statement = schema.getChild(
                    identity.signature(), identity.kind());
            return statement instanceof PgAbstractFunction routine
                    && routine.hasBodyReference(body.canonical());
        }
    }
}
