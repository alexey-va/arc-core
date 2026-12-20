package ru.arc.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class CachedRepositoryTest {
    private lateinit var storage: InMemoryStorage<TestEntity>
    private lateinit var syncService: InMemorySyncService<TestEntity>
    private lateinit var config: RepoConfig<TestEntity>
    private lateinit var repo: CachedRepository<TestEntity>

    @BeforeEach
    fun setup() {
        storage = InMemoryStorage()
        syncService = InMemorySyncService()
        config =
            RepoConfig
                .builder<TestEntity>("test-repo")
                .storageKey("test_data")
                .updateChannel("test_updates")
                .saveInterval(100.milliseconds)
                .maxRetries(3)
                .retryBaseDelay(10.milliseconds)
                .build()

        repo =
            CachedRepository(
                config = config,
                storage = storage,
                syncService = syncService,
            )
    }

    @AfterEach
    fun teardown() =
        runTest {
            // Failure injection belongs to the test operation, not fixture disposal.
            storage.failOnSave = false
            repo.shutdown()
        }

    // =========================================================================
    // Basic CRUD Tests
    // =========================================================================

    @Nested
    @DisplayName("Basic CRUD Operations")
    inner class CrudTests {
        @Test
        fun `save puts entity in cache`() =
            runTest {
                val entity = TestEntity("id1", "value1")

                val result = repo.save(entity)

                assertTrue(result.isSuccess)
                assertEquals(entity, repo.get("id1").getOrNull())
            }

        @Test
        fun `markDirty records a mutated cached entity synchronously`() =
            runTest {
                val entity = TestEntity("id1", "initial")
                repo.save(entity)
                repo.saveDirty()
                entity.value = "updated"

                repo.markDirty(entity)

                assertEquals("updated", repo.getNow("id1")?.value)
                assertTrue(repo.getStats().dirtyCount > 0)
            }

        @Test
        fun `get returns null for missing entity`() =
            runTest {
                val result = repo.get("non_existent")

                assertTrue(result.isSuccess)
                assertNull(result.getOrNull())
            }

        @Test
        fun `get loads from storage if not in cache`() =
            runTest {
                storage.put(TestEntity("id1", "from_storage"))

                val result = repo.get("id1")

                assertTrue(result.isSuccess)
                assertEquals("from_storage", result.getOrNull()?.value)
            }

        @Test
        fun `getOrCreate returns existing entity`() =
            runTest {
                val existing = TestEntity("id1", "existing")
                repo.save(existing)

                val result = repo.getOrCreate("id1") { TestEntity("id1", "new") }

                assertTrue(result.isSuccess)
                assertEquals("existing", result.getOrNull()?.value)
            }

        @Test
        fun `getOrCreate creates new if not exists`() =
            runTest {
                val result = repo.getOrCreate("id1") { TestEntity("id1", "created") }

                assertTrue(result.isSuccess)
                assertEquals("created", result.getOrNull()?.value)
            }

        @Test
        fun `getOrCreate loads from storage before creating`() =
            runTest {
                storage.put(TestEntity("id1", "from_storage"))

                val result = repo.getOrCreate("id1") { TestEntity("id1", "new") }

                assertTrue(result.isSuccess)
                assertEquals("from_storage", result.getOrNull()?.value)
            }

        @Test
        fun `getOrCreate never creates during failed-load cooldown`() =
            runTest {
                storage.failOnLoad = true
                var factoryCalls = 0

                val first =
                    repo.getOrCreate("id1") {
                        factoryCalls++
                        TestEntity("id1", "invented")
                    }
                storage.failOnLoad = false
                val second =
                    repo.getOrCreate("id1") {
                        factoryCalls++
                        TestEntity("id1", "invented")
                    }

                assertTrue(first.isError)
                assertTrue(second.isError)
                assertEquals(0, factoryCalls)
                assertNull(repo.getNow("id1"))
            }

        @Test
        fun `delete removes entity from cache`() =
            runTest {
                repo.save(TestEntity("id1", "value"))

                val result = repo.delete("id1")

                assertTrue(result.isSuccess)
                assertNull(repo.get("id1").getOrNull())
            }

        @Test
        fun `durable delete preserves evidence and suppresses broadcast when storage fails`() =
            runTest {
                val evidence = TestEntity("audit-1", "evidence")
                repo.save(evidence)
                storage.failOnSave = true

                val result = repo.deleteDurably(evidence.id())

                assertTrue(result.isError)
                assertEquals(evidence, repo.getNow(evidence.id()))
                assertFalse(syncService.getBroadcastedDeletes().contains(evidence.id()))
            }

        @Test
        fun `durable delete removes evidence and broadcasts only after storage success`() =
            runTest {
                val evidence = TestEntity("audit-2", "evidence")
                storage.put(evidence)
                repo.save(evidence)

                val result = repo.deleteDurably(evidence.id())

                assertTrue(result.isSuccess)
                assertNull(repo.getNow(evidence.id()))
                assertTrue(syncService.getBroadcastedDeletes().contains(evidence.id()))
            }

        @Test
        fun `delete removes entity from storage`() =
            runTest {
                storage.put(TestEntity("id1", "value"))
                repo.save(TestEntity("id1", "value"))

                repo.delete("id1")

                assertEquals(1, storage.deleteCount)
            }

        @Test
        fun `all returns all cached entities`() =
            runTest {
                repo.save(TestEntity("id1", "value1"))
                repo.save(TestEntity("id2", "value2"))
                repo.save(TestEntity("id3", "value3"))

                val result = repo.all()

                assertTrue(result.isSuccess)
                assertEquals(3, result.getOrNull()?.size)
            }

        @Test
        fun `exists returns true for cached entity`() =
            runTest {
                repo.save(TestEntity("id1", "value"))

                val result = repo.exists("id1")

                assertTrue(result.isSuccess)
                assertTrue(result.getOrNull() == true)
            }

        @Test
        fun `exists checks storage if not in cache`() =
            runTest {
                storage.put(TestEntity("id1", "value"))

                val result = repo.exists("id1")

                assertTrue(result.isSuccess)
                assertTrue(result.getOrNull() == true)
            }
    }

    // =========================================================================
    // Dirty Tracking Tests
    // =========================================================================

    @Nested
    @DisplayName("Dirty Tracking")
    inner class DirtyTrackingTests {
        @Test
        fun `save marks entity as dirty`() =
            runTest {
                val entity = TestEntity("id1", "value")
                repo.save(entity)

                val stats = repo.getStats()

                assertEquals(1, stats.dirtyCount)
            }

        @Test
        fun `saveDirty saves dirty entities to storage`() =
            runTest {
                repo.save(TestEntity("id1", "value1"))
                repo.save(TestEntity("id2", "value2"))

                val result = repo.saveDirty()

                assertTrue(result.isSuccess)
                assertEquals(1, storage.saveCount)
                assertEquals(2, storage.size())
            }

        @Test
        fun `saveDirty clears dirty flags`() =
            runTest {
                repo.save(TestEntity("id1", "value"))

                repo.saveDirty()

                assertEquals(0, repo.getStats().dirtyCount)
            }

        @Test
        fun `saveDirty keeps dirty flag on failure`() =
            runTest {
                repo.save(TestEntity("id1", "value"))
                storage.failOnSave = true

                repo.saveDirty()

                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `changes made during save remain dirty for the next pass`() =
            runTest {
                val entity = TestEntity("id1", "initial")
                repo.save(entity)
                storage.saveDelay = 100

                val firstSave = launch { repo.saveDirty() }
                delay(20)
                entity.value = "changed-during-save"
                repo.markDirty(entity)
                firstSave.join()

                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `a newer record arriving between snapshot and acknowledgement reaches storage`() =
            runTest {
                var producer: Thread? = null
                val delegate = ConcurrentDirtyTrackingCache<TestEntity>()
                val cache = object : DirtyTrackingCache<TestEntity> by delegate {
                    override fun getDirtyEntities(): List<TestEntity> {
                        val snapshot = delegate.getDirtyEntities()
                        if (producer == null) {
                            val writer = Thread.ofPlatform().daemon().start {
                                repo.markDirty(TestEntity("order", "removal_started"))
                            }
                            producer = writer
                            // Force the write attempt in this gap. It may complete or
                            // block on the snapshot lock. Never await it while blocked.
                            val deadline = System.nanoTime() + 5_000_000_000L
                            while (writer.isAlive && writer.state != Thread.State.BLOCKED) {
                                check(System.nanoTime() < deadline)
                                writer.join(Duration.ofMillis(1))
                            }
                        }
                        return snapshot
                    }
                }
                repo.shutdown()
                repo = CachedRepository(config, storage, cache = cache)
                repo.markDirty(TestEntity("order", "prepared"))
                repo.saveDirty().getOrThrow()
                assertTrue(requireNotNull(producer).join(Duration.ofSeconds(5)))
                repo.saveDirty().getOrThrow()
                assertEquals("removal_started", storage.load("order").getOrThrow()?.value)
            }

        @Test
        fun `saveDirty broadcasts updates`() =
            runTest {
                repo.save(TestEntity("id1", "value"))

                repo.saveDirty()

                assertEquals(1, syncService.getBroadcastedUpdates().size)
            }
    }

    // =========================================================================
    // Context Management Tests
    // =========================================================================

    @Nested
    @DisplayName("Context Management")
    inner class ContextTests {
        @Test
        fun `addContext adds id to context set`() =
            runTest {
                repo.addContext("player1")

                assertTrue(repo.getContexts().contains("player1"))
            }

        @Test
        fun `removeContext removes id from context set`() =
            runTest {
                repo.addContext("player1")
                repo.removeContext("player1")

                assertFalse(repo.getContexts().contains("player1"))
            }

        @Test
        fun `addContext triggers preload from storage`() =
            runTest {
                storage.put(TestEntity("player1", "preloaded"))

                repo.addContext("player1")
                delay(50) // Allow async load to complete

                assertEquals("preloaded", repo.get("player1").getOrNull()?.value)
            }
    }

    // =========================================================================
    // Sync Service Tests
    // =========================================================================

    @Nested
    @DisplayName("Synchronization")
    inner class SyncTests {
        @Test
        fun `init starts sync service`() =
            runTest {
                repo.init()

                assertTrue(syncService.isRunning)
            }

        @Test
        fun `shutdown stops sync service`() =
            runTest {
                repo.init()
                repo.shutdown()

                assertFalse(syncService.isRunning)
            }

        @Test
        fun `delete broadcasts deletion`() =
            runTest {
                repo.init()
                repo.save(TestEntity("id1", "value"))

                repo.delete("id1")

                assertTrue(syncService.getBroadcastedDeletes().contains("id1"))
            }

        @Test
        fun `remote update updates cache`() =
            runTest {
                repo.init()
                val initial = TestEntity("id1", "initial")
                repo.save(initial)

                syncService.simulateRemoteUpdate(TestEntity("id1", "updated"))

                assertEquals("updated", repo.get("id1").getOrNull()?.value)
            }

        @Test
        fun `remote update does not clear a pending local dirty write`() =
            runTest {
                repo.init()
                val local = TestEntity("id1", "initial")
                repo.save(local)
                repo.saveDirty()
                local.value = "pending-local"
                repo.markDirty(local)

                syncService.simulateRemoteUpdate(TestEntity("id1", "remote-snapshot"))

                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `full mirror accepts remote update for entity not already cached`() =
            runTest {
                val fullMirrorRepo =
                    CachedRepository(
                        config =
                            config.copy(
                                id = "full-mirror",
                                loadAllOnStart = true,
                                enableCleanup = false,
                            ),
                        storage = storage,
                        syncService = syncService,
                    )
                fullMirrorRepo.init()

                syncService.simulateRemoteUpdate(TestEntity("remote", "created-elsewhere"))

                assertEquals("created-elsewhere", fullMirrorRepo.getNow("remote")?.value)
                fullMirrorRepo.shutdown()
            }

        @Test
        fun `startup load cannot overwrite a remote update received while loading`() =
            runTest {
                storage.put(TestEntity("shared", "startup-snapshot"))
                val snapshotStarted = CompletableDeferred<Unit>()
                val releaseSnapshot = CompletableDeferred<Unit>()
                val delayedSnapshotStorage =
                    object : Storage<TestEntity> by storage {
                        override suspend fun loadAll(): RepoResult<Map<String, TestEntity>> {
                            val snapshot = storage.all()
                            snapshotStarted.complete(Unit)
                            releaseSnapshot.await()
                            return RepoResult.success(snapshot)
                        }
                    }
                val fullMirrorRepo =
                    CachedRepository(
                        config =
                            config.copy(
                                id = "startup-sync",
                                loadAllOnStart = true,
                                enableCleanup = false,
                            ),
                        storage = delayedSnapshotStorage,
                        syncService = syncService,
                    )

                val initJob = launch { fullMirrorRepo.init() }
                snapshotStarted.await()
                val remote = TestEntity("shared", "remote-update")
                storage.put(remote)
                val updateJob = launch { syncService.simulateRemoteUpdate(remote) }
                releaseSnapshot.complete(Unit)
                initJob.join()
                updateJob.join()

                assertEquals("remote-update", fullMirrorRepo.getNow("shared")?.value)
                fullMirrorRepo.shutdown()
            }

        @Test
        fun `remote delete removes from cache`() =
            runTest {
                repo.init()
                repo.save(TestEntity("id1", "value"))

                syncService.simulateRemoteDelete("id1")

                assertNull(repo.get("id1").getOrNull())
            }
    }

    // =========================================================================
    // Retry Logic Tests
    // =========================================================================

    @Nested
    @DisplayName("Retry Logic")
    inner class RetryTests {
        @Test
        fun `saveDirty retries on failure`() =
            runTest {
                repo.save(TestEntity("id1", "value"))

                storage.failOnSave = true

                // Make it fail twice then succeed
                storage::saveMany

                repo.saveDirty() // Will fail after retries

                // Verify retries happened (3 attempts)
                assertEquals(3, storage.saveCount)
            }

        @Test
        fun `load retries on failure`() =
            runTest {
                storage.failOnLoad = true

                repo.get("id1")

                // Verify retries
                assertEquals(3, storage.loadCount)
            }
    }

    // =========================================================================
    // Observable Tests
    // =========================================================================

    @Nested
    @DisplayName("Observable")
    inner class ObservableTests {
        @Test
        fun `observe emits current value on subscribe`() =
            runTest {
                val entity = TestEntity("id1", "value")
                repo.save(entity)

                val first = repo.observe("id1").first()

                assertEquals(entity, first)
            }

        @Test
        fun `observe emits updates`() =
            runTest {
                repo.save(TestEntity("id1", "initial"))

                val values = mutableListOf<TestEntity?>()
                val job =
                    launch {
                        repo.observe("id1").take(3).toList(values)
                    }

                delay(10)
                repo.save(TestEntity("id1", "updated1"))
                delay(10)
                repo.save(TestEntity("id1", "updated2"))
                delay(10)

                job.cancel()

                assertTrue(values.size >= 1)
                assertEquals("initial", values[0]?.value)
            }

        @Test
        fun `observeAll emits all entities`() =
            runTest {
                repo.save(TestEntity("id1", "value1"))
                repo.save(TestEntity("id2", "value2"))

                val all = repo.observeAll().first()

                assertEquals(2, all.size)
            }
    }

    // =========================================================================
    // Error Handling Tests
    // =========================================================================

    @Nested
    @DisplayName("Error Handling")
    inner class ErrorHandlingTests {
        @Test
        fun `get handles storage error gracefully`() =
            runTest {
                storage.failOnLoad = true

                val result = repo.get("id1")

                assertTrue(result.isError)
            }

        @Test
        fun `loadAll handles storage error gracefully`() =
            runTest {
                storage.failOnLoad = true

                val result = repo.loadAll()

                assertTrue(result.isError)
            }

        @Test
        fun `delete continues on storage error`() =
            runTest {
                repo.save(TestEntity("id1", "value"))
                storage.failOnSave = true

                val result = repo.delete("id1")

                assertTrue(result.isError)
                // But cache should still be updated
                assertNull(repo.get("id1").getOrNull())
            }
    }

    // =========================================================================
    // Concurrent Access Tests
    // =========================================================================

    @Nested
    @DisplayName("Concurrent Access")
    inner class ConcurrencyTests {
        @Test
        fun `concurrent saves are handled safely`() =
            runTest {
                val jobs =
                    (1..100).map { i ->
                        launch {
                            repo.save(TestEntity("id$i", "value$i"))
                        }
                    }

                jobs.forEach { it.join() }

                assertEquals(100, repo.all().getOrNull()?.size)
            }

        @Test
        fun `concurrent reads and writes are safe`() =
            runTest {
                repo.save(TestEntity("id1", "initial"))

                val writeJob =
                    launch {
                        repeat(50) { i ->
                            repo.save(TestEntity("id1", "value$i"))
                            delay(1)
                        }
                    }

                val readJob =
                    launch {
                        repeat(50) {
                            repo.get("id1")
                            delay(1)
                        }
                    }

                writeJob.join()
                readJob.join()

                // Should not throw
                assertNotNull(repo.get("id1").getOrNull())
            }

        @Test
        fun `concurrent getOrCreate creates exactly one entity`() =
            runTest {
                var createCount = 0

                val jobs =
                    (1..10).map {
                        launch {
                            repo.getOrCreate("shared_id") {
                                createCount++
                                TestEntity("shared_id", "created")
                            }
                        }
                    }

                jobs.forEach { it.join() }

                // All should get the same entity
                val entities = repo.all().getOrNull()
                assertEquals(1, entities?.size)
            }
    }

    // =========================================================================
    // Statistics Tests
    // =========================================================================

    @Nested
    @DisplayName("Statistics")
    inner class StatisticsTests {
        @Test
        fun `getStats returns correct cache size`() =
            runTest {
                repo.save(TestEntity("id1", "value1"))
                repo.save(TestEntity("id2", "value2"))

                assertEquals(2, repo.getStats().cacheSize)
            }

        @Test
        fun `getStats returns correct dirty count`() =
            runTest {
                repo.save(TestEntity("id1", "value1"))
                repo.save(TestEntity("id2", "value2"))
                repo.saveDirty() // Clean id1 and id2
                repo.save(TestEntity("id3", "value3")) // Only id3 is dirty

                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `getStats returns correct context count`() =
            runTest {
                repo.addContext("player1")
                repo.addContext("player2")

                assertEquals(2, repo.getStats().contextCount)
            }
    }

    // =========================================================================
    // Load All Tests
    // =========================================================================

    @Nested
    @DisplayName("Load All")
    inner class LoadAllTests {
        @Test
        fun `loadAll populates cache from storage`() =
            runTest {
                storage.put(TestEntity("id1", "value1"))
                storage.put(TestEntity("id2", "value2"))
                storage.put(TestEntity("id3", "value3"))

                repo.loadAll()

                assertEquals(3, repo.all().getOrNull()?.size)
            }

        @Test
        fun `loadAll marks entities as clean`() =
            runTest {
                storage.put(TestEntity("id1", "value1"))

                repo.loadAll()

                assertEquals(0, repo.getStats().dirtyCount)
            }

        @Test
        fun `loadAll removes clean cached entities missing from storage`() =
            runTest {
                storage.put(TestEntity("stale", "old"))
                repo.loadAll()
                storage.clear()

                repo.loadAll()

                assertNull(repo.getNow("stale"))
            }

        @Test
        fun `loadAll preserves dirty local entities missing from storage`() =
            runTest {
                repo.save(TestEntity("local", "unsaved"))

                repo.loadAll()

                assertEquals("unsaved", repo.getNow("local")?.value)
                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `init with loadAllOnStart loads all entities`() =
            runTest {
                storage.put(TestEntity("id1", "value1"))
                storage.put(TestEntity("id2", "value2"))

                val loadAllConfig =
                    RepoConfig
                        .builder<TestEntity>("test-load-all")
                        .loadAllOnStart(true)
                        .build()

                val loadAllRepo =
                    CachedRepository(
                        config = loadAllConfig,
                        storage = storage,
                        syncService = syncService,
                    )

                loadAllRepo.init()

                assertEquals(2, loadAllRepo.all().getOrNull()?.size)

                loadAllRepo.shutdown()
            }
    }

    @Nested
    @DisplayName("Sync Cache Accessors")
    inner class SyncAccessorTests {

        @Test
        fun `getNow returns null when entity not in cache`() {
            assertNull(repo.getNow("missing"))
        }

        @Test
        fun `getNow returns entity after save`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `getNow does not trigger storage load`() =
            runTest {
                storage.put(TestEntity("id1", "in_storage"))

                assertNull(repo.getNow("id1"))
                assertEquals(0, storage.loadCount)
            }

        @Test
        fun `getNow refreshes access time and prevents cleanup eviction`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)
                repo.setLastAccessTime("id1", 0L)

                assertEquals(entity, repo.getNow("id1"))
                repo.cleanupNow()

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `all refreshes access time and prevents cleanup eviction`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)
                repo.setLastAccessTime("id1", 0L)

                assertEquals(listOf(entity), repo.all().getOrThrow())
                repo.cleanupNow()

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `exists refreshes access time and prevents cleanup eviction`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)
                repo.setLastAccessTime("id1", 0L)

                assertTrue(repo.exists("id1").getOrThrow())
                repo.cleanupNow()

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `observe initial value refreshes access time and prevents cleanup eviction`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)
                repo.setLastAccessTime("id1", 0L)

                assertEquals(entity, repo.observe("id1").first())
                repo.cleanupNow()

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `allNow returns empty list when cache is empty`() {
            assertTrue(repo.allNow().isEmpty())
        }

        @Test
        fun `allNow returns all cached entities`() =
            runTest {
                repo.save(TestEntity("a", "val-a"))
                repo.save(TestEntity("b", "val-b"))
                repo.save(TestEntity("c", "val-c"))

                val result = repo.allNow()

                assertEquals(3, result.size)
                assertTrue(result.any { it.id() == "a" })
                assertTrue(result.any { it.id() == "b" })
                assertTrue(result.any { it.id() == "c" })
            }

        @Test
        fun `allNow refreshes access time and prevents cleanup eviction`() =
            runTest {
                val entity = TestEntity("id1", "hello")
                repo.save(entity)
                repo.setLastAccessTime("id1", 0L)

                assertEquals(listOf(entity), repo.allNow())
                repo.cleanupNow()

                assertEquals(entity, repo.getNow("id1"))
            }

        @Test
        fun `markDirty puts entity in cache and marks dirty`() =
            runTest {
                val entity = TestEntity("id1", "val")
                repo.markDirty(entity)

                assertEquals(entity, repo.getNow("id1"))
                assertEquals(1, repo.getStats().dirtyCount)
            }

        @Test
        fun `markDirty mutated entity is persisted on saveDirty`() =
            runTest {
                val entity = TestEntity("id1", "original")
                repo.save(entity)
                repo.saveDirty()
                assertEquals(0, repo.getStats().dirtyCount)

                entity.value = "mutated"
                repo.markDirty(entity)
                assertEquals(1, repo.getStats().dirtyCount)

                repo.saveDirty()

                assertEquals("mutated", storage.get("id1")?.value)
                assertEquals(0, repo.getStats().dirtyCount)
            }
    }
}
