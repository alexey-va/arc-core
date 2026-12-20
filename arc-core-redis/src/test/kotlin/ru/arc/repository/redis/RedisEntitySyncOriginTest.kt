package ru.arc.repository.redis

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.ServerIdentity
import ru.arc.repository.CachedRepository
import ru.arc.repository.Entity
import ru.arc.repository.RepoConfig
import kotlin.time.Duration.Companion.hours

class RedisEntitySyncOriginTest : FunSpec({
    test("a delayed local snapshot cannot roll back a dirty journal before its durable write") {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val storage = RedisStorage<Journal>(redis, "journal", Journal::class.java)
        // Run each delivery synchronously, including the stale one between markDirty and saveDirty.
        val sync = RedisSyncService<Journal>(redis, "change", Journal::class.java, Gson(), "spawn") {
            CoroutineScope(Dispatchers.Unconfined)
        }
        val config = RepoConfig.builder<Journal>("journal")
            .storageKey("journal").updateChannel("change")
            .loadAllOnStart(true).enableCleanup(false).saveInterval(1.hours).build()
        val repo = CachedRepository(config, storage, sync)
        val prepared = Journal("PREPARED")
        val removing = Journal("ITEM_REMOVAL_STARTED")
        try {
            repo.init().getOrThrow()
            repo.markDirty(prepared)
            repo.saveDirty().getOrThrow()
            val oldUpdate = redis.getPublishedMessages().single().message
            repo.markDirty(removing)
            redis.simulateExternalMessage("change", oldUpdate, "SPAWN")
            repo.saveDirty().getOrThrow()
            storage.load(removing.id()).getOrThrow() shouldBe removing
            redis.simulateExternalMessage("change", oldUpdate, "spawn")
            repo.getNow(removing.id()) shouldBe removing

            sync.broadcastDelete(removing.id()).getOrThrow()
            val delete = redis.getPublishedMessages().last().message
            repo.getNow(removing.id()) shouldBe removing
            redis.simulateExternalMessage("change", oldUpdate, "survival")
            repo.getNow(prepared.id()) shouldBe prepared
            redis.simulateExternalMessage("change", delete, "survival")
            repo.getNow(prepared.id()).shouldBeNull()
        } finally {
            repo.shutdown()
        }
        redis.listenerCount("change") shouldBe 0
    }

    test("existing entity subscribers without a local origin still receive their own messages") {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val sync = RedisSyncService<Journal>(redis, "change", Journal::class.java) {
            CoroutineScope(Dispatchers.Unconfined)
        }
        val events = mutableListOf<String>()
        sync.onUpdate { events += it.stage }
        sync.onDelete { events += it }
        sync.start()
        try {
            sync.broadcastUpdate(Journal("PREPARED")).getOrThrow()
            sync.broadcastDelete("submission").getOrThrow()
            events shouldBe listOf("PREPARED", "submission")
        } finally {
            sync.stop()
        }
        redis.listenerCount("change") shouldBe 0
    }
}) {
    private data class Journal(val stage: String) : Entity {
        override fun id() = "submission"
    }
}
