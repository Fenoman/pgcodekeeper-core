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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pgcodekeeper.core.api.ComparisonDepth;
import org.pgcodekeeper.core.api.LoadedComparison;
import org.pgcodekeeper.core.api.PgCodeKeeperApi;
import org.pgcodekeeper.core.database.api.loader.ComparisonLoaderFactories;
import org.pgcodekeeper.core.database.api.loader.ComparisonExtensionContext;
import org.pgcodekeeper.core.database.api.loader.ComparisonExtensionKey;
import org.pgcodekeeper.core.database.api.loader.ComparisonSide;
import org.pgcodekeeper.core.database.api.loader.IComparisonAnalysisLifecycle;
import org.pgcodekeeper.core.database.api.loader.IComparisonExtensionBinding;
import org.pgcodekeeper.core.database.api.loader.ILoader;
import org.pgcodekeeper.core.database.api.schema.IDatabase;
import org.pgcodekeeper.core.database.pg.PgDatabaseProvider;
import org.pgcodekeeper.core.database.pg.routine.DeferredRoutineBodySource;
import org.pgcodekeeper.core.database.pg.routine.PgRoutineBodyAnalysisStats;
import org.pgcodekeeper.core.database.pg.routine.ProjectRoutineBodyCatalog;
import org.pgcodekeeper.core.database.pg.routine.ReusableProjectRoutineBodySnapshot;
import org.pgcodekeeper.core.database.pg.schema.PgDatabase;
import org.pgcodekeeper.core.model.difftree.TreeElement;
import org.pgcodekeeper.core.settings.CoreSettings;
import org.pgcodekeeper.core.settings.ISettings;

@Isolated("reads and resets the process-wide routine body analysis counters")
class PreanalyzedProjectLoaderTest {

    private static final String PROJECT_FUNCTION = """
            CREATE FUNCTION public.answer(p integer)
            RETURNS integer
            LANGUAGE plpgsql
            AS $function$
            BEGIN
                RETURN p + 1;
            END
            $function$;
            """;

    private static final String DATABASE_FUNCTION = """
            CREATE FUNCTION public.answer(p integer)
            RETURNS integer
            LANGUAGE plpgsql
            AS $function$
            BEGIN
                RETURN p + 2;
            END
            $function$;
            """;

    private final PgDatabaseProvider provider = new PgDatabaseProvider();

    @Test
    void inputValidationStartsAfterExtensionsReceiveTheProject(@TempDir Path root)
            throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public;");
        var published = new AtomicBoolean();
        var validated = new AtomicInteger();
        var key = new ComparisonExtensionKey<>("input-validation-order", String.class,
                (oldEndpoint, newEndpoint) -> Optional.of(new IComparisonExtensionBinding() {
                    @Override
                    public void sideLoaded(ComparisonSide side, IDatabase database) {
                        if (side == ComparisonSide.OLD) {
                            published.set(true);
                        }
                    }
                }));
        var factories = new ComparisonLoaderFactories(settings -> {
            var loader = new PgProjectLoader(project, settings) {
                @Override
                public void registerComparisonExtensions(ComparisonExtensionContext context) {
                    super.registerComparisonExtensions(context);
                    context.register(key, "project");
                }
            };
            loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
            loader.setInputFingerprintValidator((inputs, sideSettings) -> {
                assertTrue(published.get(),
                        "Input validation must not delay the project catalog needed by NEW");
                validated.incrementAndGet();
            });
            return loader;
        }, settings -> new PgDumpLoader(remote, settings) {
            @Override
            public void registerComparisonExtensions(ComparisonExtensionContext context) {
                context.register(key, "remote");
            }
        });

        PgCodeKeeperApi.loadForComparison(factories, new CoreSettings(),
                ComparisonDepth.STRUCTURAL_ONLY);
        assertEquals(1, validated.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inputValidationFailureNeverPublishesStructuralSnapshot(boolean cancelled, @TempDir Path root)
            throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public;");
        var projectLoader = new AtomicReference<PgProjectLoader>();
        var callbackCalls = new AtomicInteger();
        var fileDigest = MessageDigest.getInstance("SHA-256");
        var validationFailure = new IOException("input validation failed");
        var cancellation = new InterruptedException("input validation cancelled");
        var factories = new ComparisonLoaderFactories(settings -> {
            var loader = provider.getProjectLoader(project, settings);
            loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
            loader.setInputFingerprintValidator((inputs, sideSettings) -> {
                callbackCalls.incrementAndGet();
                assertSame(settings, sideSettings);
                assertEquals(3, inputs.size());
                assertTrue(loader.takeReusableProjectRoutineBodySnapshot().isEmpty());
                for (var input : inputs) {
                    assertArrayEquals(fileDigest.digest(Files.readAllBytes(input.path())),
                            input.sha256());
                }
                if (cancelled) {
                    throw cancellation;
                }
                throw validationFailure;
            });
            projectLoader.set(loader);
            return loader;
        }, settings -> provider.getDumpLoader(remote, settings));

        if (cancelled) {
            assertSame(cancellation, assertThrows(InterruptedException.class, () ->
                    PgCodeKeeperApi.loadForComparison(factories, new CoreSettings(),
                            ComparisonDepth.STRUCTURAL_ONLY)));
        } else {
            assertSame(validationFailure, assertThrows(IOException.class, () ->
                    PgCodeKeeperApi.loadForComparison(factories, new CoreSettings(),
                            ComparisonDepth.STRUCTURAL_ONLY)));
        }
        assertEquals(1, callbackCalls.get());
        assertTrue(projectLoader.get().takeReusableProjectRoutineBodySnapshot().isEmpty());
        assertThrows(IllegalStateException.class, () ->
                projectLoader.get().setInputFingerprintValidator((inputs, settings) -> { }));
    }

    @Test
    void structuralModelKeepsRoutineExchangeAndRejectsFullAnalysis(@TempDir Path root)
            throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public; CREATE TABLE public.items (id int, label text);");
        var seedLoader = new AtomicReference<PgProjectLoader>();
        LoadedComparison seed = PgCodeKeeperApi.loadForComparison(
                new ComparisonLoaderFactories(settings -> {
                    var loader = provider.getProjectLoader(project, settings);
                    loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
                    seedLoader.set(loader);
                    return loader;
                }, settings -> provider.getDumpLoader(remote, settings)),
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        var snapshot = seedLoader.get().takeReusableProjectRoutineBodySnapshot().orElseThrow();
        var database = (PgDatabase) seed.oldDatabase();
        assertTrue(database.getAnalysisLaunchers().isEmpty());
        try (var catalog = snapshot.newCatalog(database)) {
            assertEquals(1, catalog.candidateCount(),
                    "releasing structural launchers must not discard the reusable routine body");
            var function = database.getSchema("public").getFunction("answer(integer)");
            var candidate = catalog.removeCandidate(
                    org.pgcodekeeper.core.database.pg.routine.RoutineIdentity.from(function));
            var body = candidate.shareTo(new DeferredRoutineBodySource(candidate.authorization()));
            assertFalse(body.canonical().toString().isBlank());
            assertEquals(candidate.authorization().fingerprint(), body.measure());
            assertThrows(UnsupportedOperationException.class, body::raw,
                    "a structural snapshot must not retain raw text used only by full analysis");
        }
        var factories = new ComparisonLoaderFactories(settings ->
                new PreloadedStructuralProjectLoader(database, snapshot, settings, "project"),
                settings -> provider.getDumpLoader(remote, settings));
        PgRoutineBodyAnalysisStats.reset();
        var warm = PgCodeKeeperApi.loadForComparison(factories,
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        assertSame(database, warm.oldDatabase());
        assertEquals(0, PgRoutineBodyAnalysisStats.getParsedBodies());
        var fresh = PgCodeKeeperApi.loadForComparison(
                factories(project, remote, new AtomicReference<>(), false),
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        assertEquals(treeSnapshot(PgCodeKeeperApi.createTree(fresh)),
                treeSnapshot(PgCodeKeeperApi.createTree(warm)));
        assertThrows(UnsupportedOperationException.class, () ->
                PgCodeKeeperApi.loadForComparison(factories, new CoreSettings(), ComparisonDepth.FULL));
    }

    @Test
    void preanalyzedLoaderRejectsAStructuralSnapshot(@TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public;");
        var seedLoader = new AtomicReference<PgProjectLoader>();
        LoadedComparison seed = PgCodeKeeperApi.loadForComparison(
                structuralCapture(project, remote, seedLoader),
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        var snapshot = seedLoader.get().takeReusableProjectRoutineBodySnapshot().orElseThrow();
        var database = (PgDatabase) seed.oldDatabase();
        assertTrue(database.getAnalysisLaunchers().isEmpty(),
                "launchers alone cannot separate a structural model from an analyzed one");

        var settings = new CoreSettings();
        var rejection = assertThrows(IllegalArgumentException.class, () ->
                new PreanalyzedProjectLoader(database, snapshot, settings, "project"));
        assertTrue(rejection.getMessage().contains("structural comparison"),
                rejection.getMessage());
        assertTrue(rejection.getMessage().contains("fully analyzed model"),
                rejection.getMessage());
    }

    @Test
    void structuralExchangeRefusesARoutineBodyThatDiffersFromTheComparedDatabase(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public;");
        var seedLoader = new AtomicReference<PgProjectLoader>();
        LoadedComparison seed = PgCodeKeeperApi.loadForComparison(
                structuralCapture(project, remote, seedLoader),
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        var snapshot = seedLoader.get().takeReusableProjectRoutineBodySnapshot().orElseThrow();
        var database = (PgDatabase) seed.oldDatabase();
        var identity = org.pgcodekeeper.core.database.pg.routine.RoutineIdentity.from(
                database.getSchema("public").getFunction("answer(integer)"));

        // same signature, different body: the compared side authorizes reuse
        // only for its own fingerprint, so the exchange must refuse the project
        // payload instead of handing it over as if the bodies were equal
        Path compared = root.resolve("compared");
        writeProject(compared, DATABASE_FUNCTION);
        var comparedLoader = provider.getProjectLoader(compared, new CoreSettings());
        comparedLoader.enableReusableModelCapture();
        try (var comparedCatalog = ProjectRoutineBodyCatalog.build(comparedLoader.load());
                var catalog = snapshot.newCatalog(database)) {
            var comparedAuthorization =
                    comparedCatalog.removeCandidate(identity).authorization();
            var candidate = catalog.removeCandidate(identity);
            assertFalse(comparedAuthorization.matches(candidate.authorization()),
                    "a differing body must never authorize exact reuse");
            var mismatch = assertThrows(IllegalArgumentException.class, () ->
                    candidate.shareTo(new DeferredRoutineBodySource(comparedAuthorization)));
            assertEquals("Routine body authorization mismatch", mismatch.getMessage());
        } finally {
            comparedLoader.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void structuralSnapshotWaitsForSuccessfulPeerClose(boolean failClose, @TempDir Path root)
            throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var peer = new BlockingAnalysisLoader(false);
        IOException closeFailure = failClose ? new IOException("peer close rejected") : null;
        peer.blockClose(closeFailure);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        ExecutorService owner = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = owner.submit(() ->
                PgCodeKeeperApi.loadForComparison(new ComparisonLoaderFactories(settings -> {
                    var loader = provider.getProjectLoader(project, settings);
                    loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
                    projectLoader.set(loader);
                    return loader;
                }, settings -> peer.withSettings(settings)), new CoreSettings(),
                        ComparisonDepth.STRUCTURAL_ONLY));
        try {
            assertTrue(peer.closeEntered.await(5, TimeUnit.SECONDS));
            assertTrue(projectLoader.get().takeReusableProjectRoutineBodySnapshot().isEmpty());
            assertEquals(1, peer.analysisEntered.getCount(), "structural loading must not run analysis");
            peer.releaseClose.countDown();
            if (failClose) {
                var failure = assertThrows(ExecutionException.class, () -> comparison.get(5, TimeUnit.SECONDS));
                assertSame(closeFailure, failure.getCause());
                assertTrue(projectLoader.get().takeReusableProjectRoutineBodySnapshot().isEmpty());
            } else {
                comparison.get(5, TimeUnit.SECONDS);
                assertTrue(projectLoader.get().takeReusableProjectRoutineBodySnapshot().isPresent());
                assertTrue(projectLoader.get().takeReusableProjectRoutineBodySnapshot().isEmpty());
            }
        } finally {
            peer.releaseClose.countDown();
            comparison.cancel(true);
            owner.shutdownNow();
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void defaultCaptureStillRequiresFullAnalysis(@TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        Path remote = root.resolve("remote.sql");
        writeProject(project);
        Files.writeString(remote, "CREATE SCHEMA public;");
        var loader = new AtomicReference<PgProjectLoader>();
        PgCodeKeeperApi.loadForComparison(factories(project, remote, loader, true),
                new CoreSettings(), ComparisonDepth.STRUCTURAL_ONLY);
        assertTrue(loader.get().takeReusableProjectRoutineBodySnapshot().isEmpty(),
                "the existing capture API must never publish a structural result as analyzed");
    }

    @Test
    void preanalyzedOldModelUsesBothCoordinatorPhasesWithoutReparseAndMatchesFreshTree(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        Path originalDatabase = root.resolve("original.sql");
        Path changedDatabase = root.resolve("changed.sql");
        writeProject(project);
        Files.writeString(originalDatabase, """
                CREATE SCHEMA public;
                CREATE TABLE public.items (id integer);
                """ + PROJECT_FUNCTION);
        Files.writeString(changedDatabase, """
                CREATE SCHEMA public;
                CREATE TABLE public.items (id integer, label text);
                """);

        AtomicReference<PgProjectLoader> seedLoader = new AtomicReference<>();
        LoadedComparison seed = PgCodeKeeperApi.loadForComparison(
                factories(project, originalDatabase, seedLoader, true),
                new CoreSettings());
        ReusableProjectRoutineBodySnapshot snapshot = seedLoader.get()
                .takeReusableProjectRoutineBodySnapshot().orElseThrow();
        assertTrue(seed.oldDatabase().getAnalysisLaunchers().isEmpty());

        PgRoutineBodyAnalysisStats.reset();
        AtomicReference<PreanalyzedProjectLoader> warmLoader = new AtomicReference<>();
        LoadedComparison warm = PgCodeKeeperApi.loadForComparison(
                new ComparisonLoaderFactories(settings -> {
                    var loader = new PreanalyzedProjectLoader(
                            (PgDatabase) seed.oldDatabase(), snapshot,
                            settings, "project");
                    warmLoader.set(loader);
                    return loader;
                }, settings -> provider.getDumpLoader(changedDatabase, settings)),
                new CoreSettings());
        TreeElement warmTree = PgCodeKeeperApi.createTree(warm);

        assertSame(seed.oldDatabase(), warm.oldDatabase());
        assertSame(seed.oldDatabase(), warmLoader.get().getDatabase());
        assertEquals(0, PgRoutineBodyAnalysisStats.getParsedBodies(),
                "the preanalyzed project side must not reparse routine bodies");

        LoadedComparison fresh = PgCodeKeeperApi.loadForComparison(
                factories(project, changedDatabase, new AtomicReference<>(), false),
                new CoreSettings());
        TreeElement freshTree = PgCodeKeeperApi.createTree(fresh);

        assertEquals(treeSnapshot(freshTree), treeSnapshot(warmTree));
    }

    @Test
    void snapshotStaysUnavailableUntilBothAnalysisPhasesFinishAndIsOneShot(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var peer = new BlockingAnalysisLoader(false);
        peer.blockClose(null);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = executor.submit(() ->
                PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = provider.getProjectLoader(project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        new CoreSettings()));

        try {
            assertTrue(peer.analysisEntered.await(5, TimeUnit.SECONDS));
            awaitCondition(() -> {
                PgProjectLoader loader = projectLoader.get();
                return loader != null && loader.getDatabase() != null
                        && loader.getDatabase().getAnalysisLaunchers().isEmpty();
            });
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());

            peer.releaseAnalysis.countDown();
            assertTrue(peer.closeEntered.await(5, TimeUnit.SECONDS));
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty(),
                    "snapshot must remain pending until peer close succeeds");
            peer.releaseClose.countDown();
            comparison.get(5, TimeUnit.SECONDS);

            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isPresent());
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());
        } finally {
            peer.releaseAnalysis.countDown();
            peer.releaseClose.countDown();
            comparison.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedPeerCloseNeverPublishesReusableSnapshot(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        IOException closeFailure =
                new IOException("controlled peer close failure");
        var peer = new BlockingAnalysisLoader(false);
        peer.blockClose(closeFailure);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = executor.submit(() ->
                PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = provider.getProjectLoader(
                                    project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        new CoreSettings()));

        try {
            assertTrue(peer.analysisEntered.await(5, TimeUnit.SECONDS));
            peer.releaseAnalysis.countDown();
            assertTrue(peer.closeEntered.await(5, TimeUnit.SECONDS));
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());

            peer.releaseClose.countDown();
            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> comparison.get(5, TimeUnit.SECONDS));
            assertSame(closeFailure, failure.getCause());
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());
        } finally {
            peer.releaseAnalysis.countDown();
            peer.releaseClose.countDown();
            comparison.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void cancellationWhilePeerCloseIsBlockedNeverPublishesReusableSnapshot(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var peer = new BlockingAnalysisLoader(false);
        peer.blockClose(null);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        var caller = new CoreSettings();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = executor.submit(() ->
                PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = provider.getProjectLoader(
                                    project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        caller));

        try {
            assertTrue(peer.analysisEntered.await(5, TimeUnit.SECONDS));
            peer.releaseAnalysis.countDown();
            assertTrue(peer.closeEntered.await(5, TimeUnit.SECONDS));

            caller.getMonitor().setCancelled(true);
            peer.releaseClose.countDown();

            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> comparison.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());
        } finally {
            peer.releaseAnalysis.countDown();
            peer.releaseClose.countDown();
            comparison.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void interruptWhilePeerCloseIsBlockedNeverPublishesReusableSnapshot(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var peer = new BlockingAnalysisLoader(false);
        peer.blockClose(null);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        var coordinatorThread = new AtomicReference<Thread>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = executor.submit(() -> {
            coordinatorThread.set(Thread.currentThread());
            return PgCodeKeeperApi.loadForComparison(
                    new ComparisonLoaderFactories(settings -> {
                        var loader = provider.getProjectLoader(
                                project, settings);
                        loader.enableReusableModelCapture();
                        projectLoader.set(loader);
                        return loader;
                    }, settings -> peer.withSettings(settings)),
                    new CoreSettings());
        });

        try {
            assertTrue(peer.analysisEntered.await(5, TimeUnit.SECONDS));
            peer.releaseAnalysis.countDown();
            assertTrue(peer.closeEntered.await(5, TimeUnit.SECONDS));

            coordinatorThread.get().interrupt();
            peer.releaseClose.countDown();

            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> comparison.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());
        } finally {
            peer.releaseAnalysis.countDown();
            peer.releaseClose.countDown();
            comparison.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedFinalErrorMergeNeverPublishesReusableSnapshot(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        var caller = new FinalMergeFailingSettings();
        var peer = new BlockingAnalysisLoader(false);
        peer.releaseAnalysis.countDown();

        RuntimeException failure = assertThrows(
                RuntimeException.class,
                () -> PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = provider.getProjectLoader(
                                    project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        caller));

        assertSame(caller.failure, failure);
        assertTrue(projectLoader.get()
                .takeReusableProjectRoutineBodySnapshot().isEmpty());
    }

    @Test
    void failedPeerAnalysisSuccessCallbackRevokesBothSides(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        var peer = new BlockingAnalysisLoader(false);
        peer.analysisSuccessFailure =
                new IllegalStateException("controlled lifecycle failure");
        peer.releaseAnalysis.countDown();

        RuntimeException failure = assertThrows(
                RuntimeException.class,
                () -> PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = new FailureRecordingProjectLoader(
                                    project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        new CoreSettings()));

        assertSame(peer.analysisSuccessFailure, failure);
        assertEquals(1, peer.failedCalls);
        assertTrue(((FailureRecordingProjectLoader) projectLoader.get())
                .failedCalls > 0);
        assertTrue(projectLoader.get()
                .takeReusableProjectRoutineBodySnapshot().isEmpty());
    }

    @Test
    void failedPeerAnalysisDiscardsPendingSnapshot(@TempDir Path root)
            throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var peer = new BlockingAnalysisLoader(true);
        var projectLoader = new AtomicReference<PgProjectLoader>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<LoadedComparison> comparison = executor.submit(() ->
                PgCodeKeeperApi.loadForComparison(
                        new ComparisonLoaderFactories(settings -> {
                            var loader = provider.getProjectLoader(project, settings);
                            loader.enableReusableModelCapture();
                            projectLoader.set(loader);
                            return loader;
                        }, settings -> peer.withSettings(settings)),
                        new CoreSettings()));

        try {
            assertTrue(peer.analysisEntered.await(5, TimeUnit.SECONDS));
            awaitCondition(() -> {
                PgProjectLoader loader = projectLoader.get();
                return loader != null && loader.getDatabase() != null
                        && loader.getDatabase().getAnalysisLaunchers().isEmpty();
            });
            peer.releaseAnalysis.countDown();

            ExecutionException failure = assertThrows(
                    ExecutionException.class, () -> comparison.get(5, TimeUnit.SECONDS));
            assertSame(peer.failure, failure.getCause());
            assertTrue(projectLoader.get()
                    .takeReusableProjectRoutineBodySnapshot().isEmpty());
        } finally {
            peer.releaseAnalysis.countDown();
            comparison.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void captureKeepsProjectFullBodyAnalysisButDoesNotMutateSharedSetting(
            @TempDir Path root) throws Exception {
        Path project = root.resolve("project");
        writeProject(project);
        var settings = new CoreSettings();
        var loader = provider.getProjectLoader(project, settings);
        loader.enableReusableModelCapture();

        PgDatabase database = loader.load();
        ProjectRoutineBodyCatalog catalog = ProjectRoutineBodyCatalog.build(database);
        var function = database.getSchema("public").getFunction("answer(integer)");
        var candidate = catalog.removeCandidate(
                org.pgcodekeeper.core.database.pg.routine.RoutineIdentity.from(function));
        candidate.shareTo(new DeferredRoutineBodySource(candidate.authorization()));

        PgRoutineBodyAnalysisStats.reset();
        loader.loadAndAnalyze();

        assertTrue(settings.isPgRoutineBodySkipMatchedAnalysis(),
                "capture must not disable the setting inherited by the NEW side");
        assertEquals(1, PgRoutineBodyAnalysisStats.getParsedBodies());
        assertEquals(0, PgRoutineBodyAnalysisStats.getSkippedBodies());
        assertTrue(loader.takeReusableProjectRoutineBodySnapshot().isEmpty(),
                "standalone analysis is not a successful coordinated comparison");
        loader.close();
    }

    @Test
    void captureCannotBeEnabledAfterLoadingStartsBeforeDatabaseIsPublished(
            @TempDir Path root) throws Exception {
        var loader = new BlockingProjectLoader(root, new CoreSettings());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<PgDatabase> load = executor.submit(loader::load);

        try {
            assertTrue(loader.loadEntered.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class,
                    loader::enableReusableModelCapture);
        } finally {
            loader.releaseLoad.countDown();
            load.get(5, TimeUnit.SECONDS);
            loader.close();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private ComparisonLoaderFactories factories(Path project, Path database,
            AtomicReference<PgProjectLoader> loaderRef, boolean capture) {
        return new ComparisonLoaderFactories(settings -> {
            var loader = provider.getProjectLoader(project, settings);
            if (capture) {
                loader.enableReusableModelCapture();
            }
            loaderRef.set(loader);
            return loader;
        }, settings -> provider.getDumpLoader(database, settings));
    }

    private ComparisonLoaderFactories structuralCapture(Path project, Path database,
            AtomicReference<PgProjectLoader> loaderRef) {
        return new ComparisonLoaderFactories(settings -> {
            var loader = provider.getProjectLoader(project, settings);
            loader.enableReusableModelCapture(ComparisonDepth.STRUCTURAL_ONLY);
            loaderRef.set(loader);
            return loader;
        }, settings -> provider.getDumpLoader(database, settings));
    }

    private static void writeProject(Path project) throws IOException {
        writeProject(project, PROJECT_FUNCTION);
    }

    private static void writeProject(Path project, String function) throws IOException {
        write(project.resolve("SCHEMA/public/public.sql"),
                "CREATE SCHEMA public;");
        write(project.resolve("SCHEMA/public/TABLE/items.sql"),
                "CREATE TABLE public.items (id integer);");
        write(project.resolve("SCHEMA/public/FUNCTION/answer.sql"),
                function);
    }

    private static void write(Path path, String sql) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, sql + '\n');
    }

    private static List<String> treeSnapshot(TreeElement root) {
        var result = new ArrayList<String>();
        appendTree(root, "", result);
        return result;
    }

    private static void appendTree(
            TreeElement element, String parent, List<String> result) {
        String path = parent + '/' + element.getName();
        result.add(path + '|' + element.getType() + '|' + element.getSide());
        for (TreeElement child : element.getChildren()) {
            appendTree(child, path, result);
        }
    }

    private static void awaitCondition(BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("condition was not met before timeout");
            }
            Thread.sleep(10);
        }
    }

    private static final class BlockingAnalysisLoader
            implements ILoader, IComparisonAnalysisLifecycle {

        private final CountDownLatch analysisEntered = new CountDownLatch(1);
        private final CountDownLatch releaseAnalysis = new CountDownLatch(1);
        private CountDownLatch closeEntered = new CountDownLatch(0);
        private CountDownLatch releaseClose = new CountDownLatch(0);
        private final IOException failure = new IOException("controlled peer failure");
        private final boolean fail;
        private final PgDatabase database = new PgDatabase();
        private int failedCalls;
        private RuntimeException analysisSuccessFailure;
        private IOException closeFailure;
        private ISettings settings;

        private BlockingAnalysisLoader(boolean fail) {
            this.fail = fail;
        }

        private BlockingAnalysisLoader withSettings(ISettings supplied) {
            settings = supplied;
            return this;
        }

        private void blockClose(IOException failure) {
            closeEntered = new CountDownLatch(1);
            releaseClose = new CountDownLatch(1);
            closeFailure = failure;
        }

        @Override
        public IDatabase load() {
            return database;
        }

        @Override
        public IDatabase loadAndAnalyze() throws IOException, InterruptedException {
            analysisEntered.countDown();
            releaseAnalysis.await();
            if (fail) {
                throw failure;
            }
            return database;
        }

        @Override
        public IDatabase getDatabase() {
            return database;
        }

        @Override
        public String getDatabaseName() {
            return "blocking-peer";
        }

        @Override
        public ISettings getSettings() {
            return settings;
        }

        @Override
        public List<Object> getErrors() {
            return settings == null
                    ? List.of() : Collections.unmodifiableList(settings.getErrors());
        }

        @Override
        public void cancel() {
            releaseAnalysis.countDown();
            releaseClose.countDown();
        }

        @Override
        public void close() throws IOException {
            closeEntered.countDown();
            awaitUninterruptibly(releaseClose);
            if (closeFailure != null) {
                throw closeFailure;
            }
        }

        @Override
        public void comparisonAnalysisSucceeded() {
            if (analysisSuccessFailure != null) {
                throw analysisSuccessFailure;
            }
        }

        @Override
        public void comparisonFailed() {
            failedCalls++;
        }
    }

    private static final class FinalMergeFailingSettings
            extends CoreSettings {

        private final RuntimeException failure =
                new IllegalStateException("controlled final merge failure");

        @Override
        public void addErrors(Collection<Object> errors) {
            throw failure;
        }
    }

    private static final class FailureRecordingProjectLoader
            extends PgProjectLoader {

        private int failedCalls;

        private FailureRecordingProjectLoader(
                Path project, ISettings settings) {
            super(project, settings);
        }

        @Override
        public synchronized void comparisonFailed() {
            failedCalls++;
            super.comparisonFailed();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class BlockingProjectLoader extends PgProjectLoader {

        private final CountDownLatch loadEntered = new CountDownLatch(1);
        private final CountDownLatch releaseLoad = new CountDownLatch(1);

        private BlockingProjectLoader(Path path, ISettings settings) {
            super(path, settings);
        }

        @Override
        public PgDatabase loadInternal() throws InterruptedException {
            loadEntered.countDown();
            releaseLoad.await();
            return new PgDatabase();
        }
    }
}
