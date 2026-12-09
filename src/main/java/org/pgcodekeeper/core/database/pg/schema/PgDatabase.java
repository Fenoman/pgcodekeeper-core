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
 **
 * Copyright 2006 StartNet s.r.o.
 *
 * Distributed under MIT license
 *******************************************************************************/
package org.pgcodekeeper.core.database.pg.schema;

import java.util.ArrayList;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.pgcodekeeper.core.database.api.jdbc.ISupportedVersion;
import org.pgcodekeeper.core.database.api.launcher.AnalysisLauncherRedirect;
import org.pgcodekeeper.core.database.api.launcher.IAnalysisLauncher;
import org.pgcodekeeper.core.database.api.schema.DbObjType;
import org.pgcodekeeper.core.database.api.schema.IDatabase;
import org.pgcodekeeper.core.database.api.schema.IOperator;
import org.pgcodekeeper.core.database.api.schema.IStatement;
import org.pgcodekeeper.core.database.api.schema.ObjectLocation;
import org.pgcodekeeper.core.database.api.schema.ObjectOverride;
import org.pgcodekeeper.core.database.api.schema.ObjectReference;
import org.pgcodekeeper.core.database.base.schema.AbstractStatement;
import org.pgcodekeeper.core.database.pg.jdbc.PgSupportedVersion;
import org.pgcodekeeper.core.database.pg.routine.RoutineIdentity;
import org.pgcodekeeper.core.database.pg.utils.PgConsts;
import org.pgcodekeeper.core.hasher.Hasher;
import org.pgcodekeeper.core.localizations.Messages;
import org.pgcodekeeper.core.utils.Utils;

/**
 * PostgreSQL database implementation.
 * Manages database-level objects such as schemas, extensions, event triggers,
 * foreign data wrappers, servers, user mappings, and casts.
 *
 * @author fordfrog
 */
public class PgDatabase extends PgAbstractStatement implements IDatabase {

    private final List<ObjectOverride> overrides = new ArrayList<>();
    private final boolean collectObjectReferences;
    // Contains object references
    private final Map<String, Set<ObjectLocation>> objReferences;
    // Contains analysis launchers for all statements
    // (used for launch analyze and getting dependencies).
    private final ArrayList<IAnalysisLauncher> analysisLaunchers = new ArrayList<>();
    private final Map<String, PgExtension> extensions = new LinkedHashMap<>();
    private final Map<String, PgEventTrigger> eventTriggers = new LinkedHashMap<>();
    private final Map<String, PgForeignDataWrapper> fdws = new LinkedHashMap<>();
    private final Map<String, PgServer> servers = new LinkedHashMap<>();
    private final Map<String, PgUserMapping> userMappings = new LinkedHashMap<>();
    private final Map<String, PgCast> casts = new LinkedHashMap<>();
    private final Map<String, PgSchema> schemas = new LinkedHashMap<>();

    private PgSchema defaultSchema;
    private Set<RoutineIdentity> projectRoutineBodyDuplicates;
    private Set<String> directEditors;
    private Set<String> directEditOwners;
    private boolean unresolvedDirectEdit;

    /**
     * Creates a new PostgreSQL database.
     */
    public PgDatabase() {
        this(true);
    }

    /**
     * Creates a new PostgreSQL database.
     *
     * @param collectObjectReferences whether to build the file-to-object-location reverse index
     */
    public PgDatabase(boolean collectObjectReferences) {
        super("DB_name_placeholder");
        this.collectObjectReferences = collectObjectReferences;
        objReferences = collectObjectReferences ? new HashMap<>() : Collections.emptyMap();
    }

    @Override
    public void concat(IStatement st) {
        DbObjType type = st.getStatementType();
        String name = st.getName();
        if (type != DbObjType.SCHEMA || !PgConsts.DEFAULT_SCHEMA.equals(name) || st.hasChildren()) {
            // skip empty public schema
            IDatabase.super.concat(st);
        }
    }

    /**
     * Sorts columns in all tables within all schemas of this database.
     * This is used to ensure consistent column ordering in inherited tables.
     */
    public void sortColumns() {
        for (PgSchema schema : getSchemas()) {
            schema.getTables().forEach(t -> t.sortColumns());
        }
    }

    @Override
    public final AbstractStatement getStatement(ObjectReference reference) {
        DbObjType type = reference.type();
        if (type == DbObjType.DATABASE) {
            return this;
        }

        if (type.in(DbObjType.SCHEMA, DbObjType.EXTENSION, DbObjType.FOREIGN_DATA_WRAPPER, DbObjType.EVENT_TRIGGER,
                DbObjType.SERVER, DbObjType.USER_MAPPING, DbObjType.CAST)) {
            return getChild(reference.schema(), type);
        }

        PgSchema s = getSchema(reference.schema());
        if (s == null) {
            return null;
        }

        return switch (type) {
            case DOMAIN, SEQUENCE, VIEW, COLLATION, FTS_PARSER, FTS_TEMPLATE, FTS_DICTIONARY, FTS_CONFIGURATION,
                 STATISTICS ->
                    s.getChild(reference.table(), type);
            case TYPE -> (AbstractStatement) resolveTypeCall(s, reference.table());
            case FUNCTION, PROCEDURE, AGGREGATE -> s.getFunction(reference.table());
            case OPERATOR -> (AbstractStatement) resolveOperatorCall(s, reference.table());
            case TABLE -> (AbstractStatement) s.getRelation(reference.table());
            case INDEX -> s.getIndexByName(reference.table());
            // handled in getStatement, left here for consistency
            case COLUMN -> {
                PgAbstractTable t = s.getTable(reference.table());
                yield t == null ? null : t.getColumn(reference.column());
            }
            case CONSTRAINT, TRIGGER, RULE, POLICY -> {
                var sc = s.getStatementContainer(reference.table());
                yield sc == null ? null : sc.getChild(reference.column(), type);
            }
            default -> throw new IllegalStateException(Messages.Statement_Unhandled_DbObjType.formatted(type));
        };
    }

    private IStatement resolveTypeCall(PgSchema s, String table) {
        AbstractStatement st = s.getChild(table, DbObjType.TYPE);
        if (st != null) {
            return st;
        }
        st = s.getChild(table, DbObjType.DOMAIN);
        if (st != null) {
            return st;
        }
        // every "selectable" relation can be used as a type
        // getRelation should only look for "selectable" relations
        return s.getRelation(table);
    }

    private IOperator resolveOperatorCall(PgSchema abstractSchema, String table) {
        PgSchema schema = abstractSchema;
        IOperator oper = null;
        if (table.indexOf('(') != -1) {
            oper = schema.getOperator(table);
        }
        if (oper != null) {
            return oper;
        }

        int found = 0;
        for (IOperator o : schema.getOperators()) {
            if (o.getBareName().equals(table)) {
                ++found;
                oper = o;
            }
        }
        return found == 1 ? oper : null;
    }

    @Override
    public void fillDescendantsList(List<Collection<? extends AbstractStatement>> l) {
        fillChildrenList(l);
        for (var schema : schemas.values()) {
            schema.fillDescendantsList(l);
        }
    }

    @Override
    public void fillChildrenList(List<Collection<? extends AbstractStatement>> l) {
        l.add(schemas.values());
        l.add(extensions.values());
        l.add(eventTriggers.values());
        l.add(fdws.values());
        l.add(servers.values());
        l.add(userMappings.values());
        l.add(casts.values());
    }

    @Override
    public AbstractStatement getChild(String name, DbObjType type) {
        return switch (type) {
            case SCHEMA -> getSchema(name);
            case EXTENSION -> getExtension(name);
            case EVENT_TRIGGER -> getEventTrigger(name);
            case FOREIGN_DATA_WRAPPER -> getForeignDW(name);
            case SERVER -> getServer(name);
            case USER_MAPPING -> getChildByName(userMappings, name);
            case CAST -> getCast(name);
            default -> null;
        };
    }

    @Override
    public Collection<IStatement> getChildrenByType(DbObjType type) {
        return switch (type) {
            case SCHEMA -> Collections.unmodifiableCollection(schemas.values());
            case EXTENSION -> Collections.unmodifiableCollection(extensions.values());
            case EVENT_TRIGGER -> Collections.unmodifiableCollection(eventTriggers.values());
            case FOREIGN_DATA_WRAPPER -> Collections.unmodifiableCollection(fdws.values());
            case SERVER -> Collections.unmodifiableCollection(servers.values());
            case USER_MAPPING -> Collections.unmodifiableCollection(userMappings.values());
            case CAST -> Collections.unmodifiableCollection(casts.values());
            default -> List.of();
        };
    }

    /**
     * Returns schema of given name or null if the schema has not been found. If schema name is null then default schema
     * is returned.
     *
     * @param name schema name or null which means default schema
     * @return found schema or null
     */
    @Override
    public PgSchema getSchema(final String name) {
        if (name == null) {
            return getDefaultSchema();
        }

        return getChildByName(schemas, name);
    }

    @Override
    public PgSchema getDefaultSchema() {
        return defaultSchema;
    }

    @Override
    public void setDefaultSchema(final String name) {
        defaultSchema = getSchema(name);
    }

    @Override
    public void addChild(IStatement st) {
        DbObjType type = st.getStatementType();
        switch (type) {
            case SCHEMA:
                addSchema((PgSchema) st);
                break;
            case EXTENSION:
                addExtension((PgExtension) st);
                break;
            case EVENT_TRIGGER:
                addEventTrigger((PgEventTrigger) st);
                break;
            case FOREIGN_DATA_WRAPPER:
                addForeignDW((PgForeignDataWrapper) st);
                break;
            case SERVER:
                addServer((PgServer) st);
                break;
            case CAST:
                addCast((PgCast) st);
                break;
            case USER_MAPPING:
                addUserMapping((PgUserMapping) st);
                break;
            default:
                throw new IllegalArgumentException(Messages.Statement_unsupported_child_type.formatted(type));
        }
    }

    /**
     * Adds a schema to this database.
     *
     * @param schema the schema to add
     */
    private void addSchema(final PgSchema schema) {
        addUnique(schemas, schema);
    }

    /**
     * Returns extension of given name or null if the extension has not been found.
     *
     * @param name extension name
     * @return found extension or null
     */
    public PgExtension getExtension(final String name) {
        return getChildByName(extensions, name);
    }

    private void addExtension(final PgExtension extension) {
        addUnique(extensions, extension);
    }

    public PgEventTrigger getEventTrigger(final String name) {
        return getChildByName(eventTriggers, name);
    }

    private void addEventTrigger(final PgEventTrigger et) {
        addUnique(eventTriggers, et);
    }

    /**
     * Returns foreign data wrapper of given name or null if the foreign data wrapper has not been found.
     *
     * @param name foreign data wrapper name
     * @return found foreign data wrapper or null
     */
    public PgForeignDataWrapper getForeignDW(final String name) {
        return getChildByName(fdws, name);
    }

    private void addForeignDW(final PgForeignDataWrapper fDW) {
        addUnique(fdws, fDW);
    }

    public PgServer getServer(final String name) {
        return getChildByName(servers, name);
    }

    private void addServer(final PgServer server) {
        addUnique(servers, server);
    }

    private void addUserMapping(final PgUserMapping userMapping) {
        addUnique(userMappings, userMapping);
    }

    /**
     * Returns cast of given name or null if the cast has not been found.
     *
     * @param name cast name
     * @return found cast or null
     */
    public PgCast getCast(final String name) {
        return casts.get(name);
    }

    private void addCast(final PgCast cast) {
        addUnique(casts, cast);
    }

    /**
     * Getter for {@link #schemas}. The list cannot be modified.
     *
     * @return {@link #schemas}
     */
    @Override
    public Collection<PgSchema> getSchemas() {
        return Collections.unmodifiableCollection(schemas.values());
    }

    @Override
    public ISupportedVersion getVersion() {
        return PgSupportedVersion.getDefaultVersion();
    }

    @Override
    public void addOverride(ObjectOverride override) {
        overrides.add(override);
    }

    @Override
    public List<ObjectOverride> getOverrides() {
        return overrides;
    }

    @Override
    public Map<String, Set<ObjectLocation>> getObjReferences() {
        return objReferences;
    }

    @Override
    public boolean isCollectObjectReferences() {
        return collectObjectReferences;
    }

    @Override
    public List<IAnalysisLauncher> getAnalysisLaunchers() {
        return analysisLaunchers;
    }

    @Override
    public void addAnalysisLauncher(IAnalysisLauncher launcher) {
        List<IAnalysisLauncher> redirect = AnalysisLauncherRedirect.active();
        if (redirect != null) {
            // lane-parallel catalog readers buffer launchers per reader and
            // publish them later in the canonical serial reader order
            redirect.add(launcher);
            return;
        }
        analysisLaunchers.add(launcher);
    }

    /**
     * Records a parser-rejected routine identity independently of whether the
     * rejected definition had an exchange-eligible body. The set is allocated
     * only for invalid projects that actually contain a duplicate.
     */
    public synchronized void recordProjectRoutineBodyDuplicate(RoutineIdentity identity) {
        if (projectRoutineBodyDuplicates == null) {
            projectRoutineBodyDuplicates = new HashSet<>();
        }
        projectRoutineBodyDuplicates.add(Objects.requireNonNull(identity, "identity"));
    }

    /**
     * Records a statement that edits an object found without the location
     * check, when the object belongs to another project file. The sets are
     * allocated only for projects that contain such an edit.
     *
     * @param editorFile file of the editing statement, as the parser names it
     * @param ownerFile  canonical project-relative file of the edited object
     */
    public synchronized void recordForeignEdit(String editorFile, String ownerFile) {
        if (directEditors == null) {
            directEditors = new HashSet<>();
            directEditOwners = new HashSet<>();
        }
        directEditors.add(Objects.requireNonNull(editorFile, "editorFile"));
        directEditOwners.add(Objects.requireNonNull(ownerFile, "ownerFile"));
    }

    /**
     * Records a statement that skips an edit because it does not find its
     * object. Any project file may define that object later and so change
     * what the statement does, which is why the mark ties every file.
     *
     * @param editorFile file of the editing statement, as the parser names it
     */
    public synchronized void recordUnresolvedDirectEdit(String editorFile) {
        if (directEditors == null) {
            directEditors = new HashSet<>();
            directEditOwners = new HashSet<>();
        }
        directEditors.add(Objects.requireNonNull(editorFile, "editorFile"));
        unresolvedDirectEdit = true;
    }

    /**
     * @return {@code true} when some statement edits an object of another file
     */
    public synchronized boolean hasDirectEditMarks() {
        return directEditors != null;
    }

    /**
     * Tells whether a project file takes part in a cross-file edit, either as
     * the file of the editing statement or as the file of the edited object.
     * Paths compare the way the location check compares them: the editor by
     * suffix, both ignoring case. After an unresolved edit every file takes
     * part.
     *
     * @param relativePath project-relative file path
     * @return {@code true} when the file edits or is edited by another file
     */
    public synchronized boolean isTouchedByDirectEdit(Path relativePath) {
        if (directEditors == null) {
            return false;
        }
        if (unresolvedDirectEdit) {
            return true;
        }
        String path = relativePath.toString();
        for (String editor : directEditors) {
            if (Utils.endsWithIgnoreCase(editor, path)) {
                return true;
            }
        }
        for (String owner : directEditOwners) {
            if (owner.equalsIgnoreCase(path)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Transfers parser-rejected routine identities to the one-shot final
     * catalog, clearing the database reference before returning.
     */
    public synchronized Set<RoutineIdentity> takeProjectRoutineBodyDuplicates() {
        Set<RoutineIdentity> current = projectRoutineBodyDuplicates;
        projectRoutineBodyDuplicates = null;
        return current == null ? new HashSet<>() : current;
    }

    /**
     * Copies parser-rejected routine identities without consuming the markers.
     */
    public synchronized Set<RoutineIdentity> copyProjectRoutineBodyDuplicates() {
        return projectRoutineBodyDuplicates == null
                ? Set.of() : Set.copyOf(projectRoutineBodyDuplicates);
    }

    @Override
    public void addReference(String fileName, ObjectLocation loc) {
        if (collectObjectReferences) {
            objReferences.computeIfAbsent(fileName, k -> new LinkedHashSet<>()).add(loc);
        }
    }

    @Override
    public void addReferencesIfAbsent(String fileName, Set<ObjectLocation> locations) {
        if (collectObjectReferences) {
            objReferences.putIfAbsent(fileName, locations);
        }
    }

    /**
     * Clears all analysis launchers and trims the internal list to size.
     */
    @Override
    public void clearAnalysisLaunchers() {
        analysisLaunchers.clear();
        analysisLaunchers.trimToSize();
    }

    @Override
    public void computeHash(Hasher hasher) {
        // has only child objects
    }

    @Override
    public void computeChildrenHash(Hasher hasher) {
        hasher.putUnordered(extensions);
        hasher.putUnordered(eventTriggers);
        hasher.putUnordered(fdws);
        hasher.putUnordered(servers);
        hasher.putUnordered(userMappings);
        hasher.putUnordered(casts);
    }

    @Override
    public boolean compare(IStatement obj) {
        return this == obj || super.compare(obj);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Every database level child {@link #fillChildrenList(List)} publishes is
     * covered here, and by {@link #computeChildrenHash(Hasher)} beside it, so
     * that a database holding a user mapping is never called equal to one that
     * holds none. A collection left out of both would make an incomplete
     * database compare equal to an honestly empty one; leaving it out of one of
     * the two would break the guard the hash gives the comparison.
     * <p>
     * Schemas are the deliberate exception: they are not compared here and not
     * hashed, which is why {@code PgAntlrLoaderTest} takes its hashes per schema
     * rather than on the database.
     */
    @Override
    public boolean compareChildren(AbstractStatement obj) {
        return obj instanceof PgDatabase db && super.compareChildren(obj)
                && extensions.equals(db.extensions)
                && eventTriggers.equals(db.eventTriggers)
                && fdws.equals(db.fdws)
                && servers.equals(db.servers)
                && userMappings.equals(db.userMappings)
                && casts.equals(db.casts);
    }

    @Override
    protected PgDatabase getCopy() {
        return new PgDatabase(collectObjectReferences);
    }
}
