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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.pgcodekeeper.core.Consts;
import org.pgcodekeeper.core.database.api.loader.ProjectInputFingerprint;
import org.pgcodekeeper.core.database.api.project.IWorkDirs;
import org.pgcodekeeper.core.database.api.schema.DbObjType;
import org.pgcodekeeper.core.database.api.schema.IColumn;
import org.pgcodekeeper.core.database.api.schema.IPartitionTable;
import org.pgcodekeeper.core.database.api.schema.ObjectLocation;
import org.pgcodekeeper.core.database.base.loader.AbstractProjectLoader;
import org.pgcodekeeper.core.database.base.project.AbstractWorkDirs;
import org.pgcodekeeper.core.database.base.project.DirRule;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Applied;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Reason;
import org.pgcodekeeper.core.database.pg.loader.PgProjectModelPatch.Refused;
import org.pgcodekeeper.core.database.pg.project.PgWorkDirs;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.routine.RoutineIdentity;
import org.pgcodekeeper.core.database.pg.schema.GpPartitionTable;
import org.pgcodekeeper.core.database.pg.schema.Inherits;
import org.pgcodekeeper.core.database.pg.schema.PgAbstractFunction;
import org.pgcodekeeper.core.database.pg.schema.PgAbstractRegularTable;
import org.pgcodekeeper.core.database.pg.schema.PgAbstractTable;
import org.pgcodekeeper.core.database.pg.schema.PgColumn;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.database.pg.schema.PgSchema;
import org.pgcodekeeper.core.database.pg.schema.PgSequence;
import org.pgcodekeeper.core.database.pg.schema.PgTypedTable;
import org.pgcodekeeper.core.monitor.IMonitor;
import org.pgcodekeeper.core.settings.ISettings;
import org.pgcodekeeper.core.utils.FileUtils;

/**
 * Replaces the objects of changed project files in a retained structural
 * project model instead of loading the whole project again.
 *
 * <p>What it does. Every changed file is parsed alone into a draft model
 * that holds empty copies of the project schemas, and the draft objects take
 * the place of the objects the file held before. The result equals a full
 * load of the project, including the order of schema children.</p>
 *
 * <p>When it refuses. Every check runs before the first change of the model,
 * so a refusal leaves the model and its routine-body snapshot untouched. It
 * refuses layouts and files whose objects depend on objects of other files
 * in ways a single-file parse cannot reproduce: flat layouts, overrides,
 * collected object references, schema and database level files, table
 * inheritance, partitions, typed tables, and statements of one file that
 * edit objects of another one.</p>
 */
public final class PgProjectModelPatcher {

    private final Path projectRoot;
    private final ISettings settings;
    private final PgWorkDirs workDirs;
    private final String schemaDirName;
    private final Map<String, Set<DbObjType>> typesByDir = new HashMap<>();
    private final Map<String, Integer> dirOrder = new HashMap<>();

    /**
     * @param projectRoot project directory, in the same form the project
     *        loader of the retained model received it
     * @param settings settings of the comparison the model was loaded for
     */
    public PgProjectModelPatcher(Path projectRoot, ISettings settings) {
        this.projectRoot = Objects.requireNonNull(projectRoot, "projectRoot");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.workDirs = new PgWorkDirs(AbstractWorkDirs.resolveAltDirsFile(projectRoot));
        this.schemaDirName = workDirs.getDirMapping().get(IWorkDirs.SCHEMA_KEY).getDirName();
        for (DirRule rule : workDirs.getDirMapping().values()) {
            if (rule.isSubElement()) {
                typesByDir.computeIfAbsent(rule.getDirName(), dir -> new HashSet<>())
                        .add(rule.getType());
                dirOrder.putIfAbsent(rule.getDirName(), dirOrder.size());
            }
        }
    }

    /**
     * Replaces the objects of the given files in the model.
     *
     * @param model retained structural project model without analysis launchers
     * @param routines routine-body snapshot captured with the model
     * @param parse project-relative paths of changed or added input files
     * @param delete project-relative paths of removed input files
     * @param monitor cancellation monitor of the comparison
     * @return the applied change or the refusal
     */
    public PgProjectModelPatch patch(PgDatabase model,
            ReusableProjectRoutineBodySnapshot routines,
            List<Path> parse, List<Path> delete, IMonitor monitor)
            throws IOException, InterruptedException {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(routines, "routines");
        Objects.requireNonNull(parse, "parse");
        Objects.requireNonNull(delete, "delete");

        Refused refused = checkProject(model);
        if (refused != null) {
            return refused;
        }

        Set<Path> touched = new LinkedHashSet<>(parse);
        touched.addAll(delete);
        List<Target> targets = new ArrayList<>();
        for (Path path : touched) {
            Target target = classify(path);
            if (target.refusal() != null) {
                return new Refused(target.refusal(), path);
            }
            targets.add(target);
        }

        for (Target target : targets) {
            if (model.isTouchedByDirectEdit(target.path())) {
                return new Refused(Reason.FOREIGN_EDIT, target.path());
            }
        }

        var inheritance = new InheritanceIndex(model);
        Map<AbstractStatement, Path> oldObjects = new IdentityHashMap<>();
        refused = collectOldObjects(model, targets, inheritance, oldObjects);
        if (refused != null) {
            return refused;
        }

        List<Draft> drafts = new ArrayList<>();
        for (Path path : parse) {
            IMonitor.checkCancelled(monitor);
            var draft = new Draft(path);
            refused = parseDraft(model, routines, draft, inheritance, monitor);
            if (refused != null) {
                return refused;
            }
            drafts.add(draft);
        }

        refused = checkPlacement(model, drafts, oldObjects);
        if (refused != null) {
            return refused;
        }

        return apply(model, routines, oldObjects.keySet(), drafts);
    }

    /**
     * Moves the draft objects into the model in place of the old ones and
     * restores the order a full load gives each touched schema map. Nothing
     * here checks cancellation: once the first object leaves, the model is
     * either patched completely or discarded by the caller.
     */
    private Applied apply(PgDatabase model, ReusableProjectRoutineBodySnapshot routines,
            Set<AbstractStatement> oldObjects, List<Draft> drafts) {
        Set<RoutineIdentity> removedRoutines = new HashSet<>();
        for (AbstractStatement old : oldObjects) {
            DbObjType kind = old.getStatementType();
            if (kind == DbObjType.FUNCTION || kind == DbObjType.PROCEDURE) {
                removedRoutines.add(RoutineIdentity.from((PgAbstractFunction) old));
            }
            ((PgSchema) old.getParent()).removeChild(old);
        }

        Map<PgSchema, Set<DbObjType>> touchedGroups = new IdentityHashMap<>();
        List<ReusableProjectRoutineBodySnapshot> addedRoutines = new ArrayList<>();
        List<ProjectInputFingerprint> fingerprints = new ArrayList<>();
        int added = 0;
        for (Draft draft : drafts) {
            for (PgSchema stub : draft.model.getSchemas()) {
                PgSchema schema = model.getSchema(stub.getName());
                for (AbstractStatement child : stub.getChildren().toList()) {
                    child.setParent(null);
                    schema.addChild(child);
                    if (child instanceof PgAbstractTable table) {
                        table.sortColumns();
                        adoptIdentitySequences(table, schema);
                    }
                    touchedGroups.computeIfAbsent(schema, key -> new LinkedHashSet<>())
                            .add(group(child.getStatementType()));
                    added++;
                }
            }
            addedRoutines.add(draft.routines);
            fingerprints.addAll(draft.fingerprints);
        }

        Comparator<AbstractStatement> loadOrder = Comparator
                .comparingInt((AbstractStatement child) -> dirOrder.get(
                        workDirs.getRelativeFilePath(child).getName(2).toString()))
                .thenComparing(child -> Path.of(child.getLocation().getFilePath()))
                .thenComparingInt(child -> child.getLocation().getOffset());
        touchedGroups.forEach((schema, groups) -> groups.forEach(
                type -> schema.reorderChildren(type, loadOrder)));

        fingerprints.sort(Comparator.comparing(fingerprint -> fingerprint.path().toString()));
        return new Applied(routines.withReplacedRoutines(model, removedRoutines, addedRoutines),
                fingerprints, oldObjects.size(), added);
    }

    /**
     * Moves the identity sequences of a table that left its draft. A column
     * holds its sequence, and the sequence names the schema as its parent
     * without being one of its children, so moving the table leaves it bound
     * to the draft model.
     */
    private static void adoptIdentitySequences(PgAbstractTable table, PgSchema schema) {
        for (IColumn column : table.getColumns()) {
            PgSequence sequence = ((PgColumn) column).getSequence();
            if (sequence != null) {
                sequence.setParent(null);
                sequence.setParent(schema);
            }
        }
    }

    private Refused checkProject(PgDatabase model) throws IOException {
        if (!workDirs.isSplitBySchema()) {
            return new Refused(Reason.FLAT_LAYOUT, null);
        }
        if (model.isCollectObjectReferences()) {
            return new Refused(Reason.OBJECT_REFERENCES, null);
        }
        Path overrides = projectRoot.resolve(AbstractProjectLoader.OVERRIDES_DIR);
        if (Files.isDirectory(overrides)) {
            try (Stream<Path> files = Files.walk(overrides)) {
                if (files.anyMatch(Files::isRegularFile)) {
                    return new Refused(Reason.OVERRIDES, null);
                }
            }
        }
        return null;
    }

    /**
     * Accepts only files of schema object directories,
     * {@code <schemas>/<schema>/<object dir>/<file>.sql}, with the directory
     * names the project loader resolves.
     */
    private Target classify(Path path) {
        if (path.isAbsolute() || !path.normalize().equals(path)) {
            return Target.refused(path, Reason.NOT_SCHEMA_OBJECT_FILE);
        }
        String fileName = path.getFileName().toString();
        boolean sqlFile = fileName.toLowerCase(Locale.ROOT).endsWith(Consts.SQL_POSTFIX);
        boolean inSchemas = path.getNameCount() >= 3
                && path.getName(0).toString().equals(schemaDirName);
        if (sqlFile && inSchemas && path.getNameCount() == 3) {
            return Target.refused(path, Reason.SCHEMA_FILE);
        }
        if (!sqlFile || !inSchemas || path.getNameCount() != 4) {
            return Target.refused(path, Reason.NOT_SCHEMA_OBJECT_FILE);
        }
        Set<DbObjType> types = typesByDir.get(path.getName(2).toString());
        if (types == null) {
            return Target.refused(path, Reason.NOT_SCHEMA_OBJECT_FILE);
        }
        return new Target(path, path.getName(1).toString(), types, null);
    }

    /**
     * Finds the objects each file holds now: the children whose canonical
     * file is the target, compared without case like the loader's placement
     * check. Each of them has to be located in exactly that file.
     */
    private Refused collectOldObjects(PgDatabase model, List<Target> targets,
            InheritanceIndex inheritance, Map<AbstractStatement, Path> oldObjects) {
        Map<String, List<AbstractStatement>> byPath = new HashMap<>();
        Set<String> scanned = new HashSet<>();
        for (Target target : targets) {
            String group = target.schemaDir().toLowerCase(Locale.ROOT) + '/' + target.path().getName(2);
            if (!scanned.add(group)) {
                continue;
            }
            for (PgSchema schema : model.getSchemas()) {
                if (!FileUtils.getValidFilename(schema.getBareName())
                        .equalsIgnoreCase(target.schemaDir())) {
                    continue;
                }
                schema.getChildren()
                        .filter(child -> target.types().contains(child.getStatementType()))
                        .forEach(child -> byPath.computeIfAbsent(
                                pathKey(workDirs.getRelativeFilePath(child)),
                                key -> new ArrayList<>()).add(child));
            }
        }

        for (Target target : targets) {
            String file = projectRoot.resolve(target.path()).toString();
            for (AbstractStatement old : byPath.getOrDefault(pathKey(target.path()), List.of())) {
                ObjectLocation location = old.getLocation();
                if (location == null) {
                    return new Refused(Reason.UNLOCATED, target.path());
                }
                if (!file.equals(location.getFilePath())) {
                    return new Refused(Reason.OUTSIDE_FILE, target.path());
                }
                if (inheritance.isBound(old)) {
                    return new Refused(Reason.INHERITANCE, target.path());
                }
                oldObjects.put(old, target.path());
            }
        }
        return null;
    }

    private Refused parseDraft(PgDatabase model, ReusableProjectRoutineBodySnapshot routines,
            Draft draft, InheritanceIndex inheritance, IMonitor monitor)
            throws IOException, InterruptedException {
        Path path = draft.path;
        for (PgSchema schema : model.getSchemas()) {
            var stub = new PgSchema(schema.getName());
            draft.model.addChild(stub);
            draft.stubs.add(stub);
        }

        ISettings draftSettings = settings.copy();
        draftSettings.clearErrors();
        draftSettings.setMonitor(monitor);
        try (var loader = new DraftLoader(projectRoot, draftSettings)) {
            draft.fingerprints = loader.loadDraft(draft.model,
                    List.of(projectRoot.resolve(path)));
        }
        if (!draftSettings.getErrors().isEmpty()) {
            return new Refused(Reason.PARSE_ERROR, path);
        }

        Set<AbstractStatement> stubs = draft.stubs;
        boolean stubsIntact = draft.model.getChildren()
                .allMatch(child -> stubs.contains(child)
                        && child.compare(new PgSchema(child.getName())));
        if (!stubsIntact) {
            return new Refused(Reason.STUB_CHANGED, path);
        }
        if (draft.model.hasDirectEditMarks()) {
            return new Refused(Reason.FOREIGN_EDIT, path);
        }
        String key = pathKey(path);
        for (PgSchema stub : draft.model.getSchemas()) {
            for (AbstractStatement child : stub.getChildren().toList()) {
                if (!key.equals(pathKey(workDirs.getRelativeFilePath(child)))) {
                    return new Refused(Reason.OUTSIDE_FILE, path);
                }
                if (inheritance.isBound(child)) {
                    return new Refused(Reason.INHERITANCE, path);
                }
            }
        }

        draft.routines = ReusableProjectRoutineBodySnapshot.capture(
                draft.model, routines.depth());
        draft.model.clearAnalysisLaunchers();
        return null;
    }

    /**
     * Every draft object has to take a place that is free once the old
     * objects leave, and every sibling it is ordered against has to carry
     * the location that orders it.
     */
    private Refused checkPlacement(PgDatabase model, List<Draft> drafts,
            Map<AbstractStatement, Path> oldObjects) {
        Set<String> placed = new HashSet<>();
        Set<String> orderedGroups = new HashSet<>();
        for (Draft draft : drafts) {
            for (PgSchema stub : draft.model.getSchemas()) {
                PgSchema schema = model.getSchema(stub.getName());
                for (AbstractStatement child : stub.getChildren().toList()) {
                    DbObjType childGroup = group(child.getStatementType());
                    AbstractStatement occupant = occupant(schema, child);
                    String slot = stub.getName() + '\0' + childGroup + '\0' + child.getName();
                    if ((occupant != null && !oldObjects.containsKey(occupant))
                            || !placed.add(slot)) {
                        return new Refused(Reason.DUPLICATE, draft.path);
                    }
                    if (orderedGroups.add(stub.getName() + '\0' + childGroup)
                            && schema.getChildren().anyMatch(sibling ->
                                    group(sibling.getStatementType()) == childGroup
                                    && sibling.getLocation() == null)) {
                        return new Refused(Reason.UNLOCATED, draft.path);
                    }
                }
            }
        }
        return null;
    }

    /**
     * Returns the child that holds the schema map entry the given object
     * would take. Functions, procedures and aggregates share one map.
     */
    private static AbstractStatement occupant(PgSchema schema, AbstractStatement child) {
        return switch (child.getStatementType()) {
            case FUNCTION, PROCEDURE, AGGREGATE -> schema.getFunction(child.getName());
            default -> schema.getChild(child.getName(), child.getStatementType());
        };
    }

    private static DbObjType group(DbObjType type) {
        return switch (type) {
            case PROCEDURE, AGGREGATE -> DbObjType.FUNCTION;
            default -> type;
        };
    }

    private static String pathKey(Path path) {
        return path.toString().toLowerCase(Locale.ROOT);
    }

    private record Target(Path path, String schemaDir, Set<DbObjType> types, Reason refusal) {

        static Target refused(Path path, Reason reason) {
            return new Target(path, null, Set.of(), reason);
        }
    }

    private static final class Draft {

        private final Path path;
        private final PgDatabase model = new PgDatabase(false);
        private final Set<AbstractStatement> stubs =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private List<ProjectInputFingerprint> fingerprints = List.of();
        private ReusableProjectRoutineBodySnapshot routines;

        private Draft(Path path) {
            this.path = path;
        }
    }

    /**
     * Tables that take part in inheritance, partitioning or typing, and
     * types that typed tables are built from. Their columns and constraints
     * depend on other objects, which a single-file parse does not see.
     */
    private static final class InheritanceIndex {

        private final Set<String> qualifiedParents = new HashSet<>();
        private final Set<String> unqualifiedParents = new HashSet<>();
        private final Set<String> qualifiedTypes = new HashSet<>();
        private final Set<String> unqualifiedTypes = new HashSet<>();
        private boolean quotedTypes;

        private InheritanceIndex(PgDatabase model) {
            for (PgSchema schema : model.getSchemas()) {
                schema.getChildren().forEach(child -> {
                    if (child instanceof PgTypedTable typed) {
                        addTypeOf(typed.getOfType());
                    }
                    if (child instanceof PgAbstractTable table && table.hasInherits()) {
                        for (Inherits parent : table.getInherits()) {
                            if (parent.key() == null) {
                                unqualifiedParents.add(parent.value());
                            } else {
                                qualifiedParents.add(parent.key() + '\0' + parent.value());
                            }
                        }
                    }
                });
            }
        }

        /**
         * Records the type a typed table is built from. The reference is the
         * source text, so a quoted one binds every type.
         */
        private void addTypeOf(String ofType) {
            if (ofType.indexOf('"') >= 0) {
                quotedTypes = true;
                return;
            }
            String name = ofType.strip().toLowerCase(Locale.ROOT);
            int dot = name.lastIndexOf('.');
            if (dot < 0) {
                unqualifiedTypes.add(name);
            } else {
                qualifiedTypes.add(name.substring(0, dot) + '\0' + name.substring(dot + 1));
            }
        }

        private boolean isBound(AbstractStatement statement) {
            if (statement.getStatementType() == DbObjType.TYPE) {
                String schema = statement.getParent().getName();
                return quotedTypes
                        || qualifiedTypes.contains(schema + '\0' + statement.getName())
                        || unqualifiedTypes.contains(statement.getName());
            }
            if (!(statement instanceof PgAbstractTable table)) {
                return false;
            }
            String schema = table.getParent().getName();
            return table.hasInherits()
                    || table instanceof IPartitionTable
                    || table instanceof PgTypedTable
                    || table instanceof GpPartitionTable
                    || (table instanceof PgAbstractRegularTable regular
                            && regular.getPartitionBy() != null)
                    || qualifiedParents.contains(schema + '\0' + table.getName())
                    || unqualifiedParents.contains(table.getName());
        }
    }

    private static final class DraftLoader extends PgProjectLoader {

        private DraftLoader(Path projectRoot, ISettings settings) {
            super(projectRoot, settings);
        }

        private List<ProjectInputFingerprint> loadDraft(PgDatabase draft, List<Path> files)
                throws IOException, InterruptedException {
            return loadDraftFiles(draft, files);
        }
    }
}
