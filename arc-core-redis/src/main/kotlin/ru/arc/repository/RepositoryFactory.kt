package ru.arc.repository

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import ru.arc.redis.RedisOperations
import ru.arc.repository.redis.RedisStorage
import ru.arc.repository.redis.RedisInvalidationSyncService
import ru.arc.repository.redis.RedisSyncMode
import ru.arc.repository.redis.RedisSyncService
import kotlin.time.Duration

/**
 * Creates and initializes a [CachedRepository] backed by Redis.
 * [localSyncOrigin] must match the publisher's unique Redis server identity.
 * Omit it to receive the publisher's own updates and deletes.
 */
inline fun <reified T : Entity> redisRepo(
    redis: RedisOperations,
    gson: Gson,
    id: String,
    storageKey: String,
    updateChannel: String,
    scope: CoroutineScope,
    syncMode: RedisSyncMode = RedisSyncMode.ENTITY,
    localSyncOrigin: String? = null,
    invalidationCoalesceWindow: Duration = Duration.ZERO,
    configure: RepoConfig.Builder<T>.() -> Unit = {},
): CachedRepository<T> {
    val entityType = object : TypeToken<T>() {}.type

    val config = RepoConfig.builder<T>(id)
        .storageKey(storageKey)
        .updateChannel(updateChannel)
        .apply(configure)
        .build()

    val storage = RedisStorage<T>(
        redis = redis,
        storageKey = storageKey,
        entityType = entityType,
        gson = gson,
    )

    val syncService =
        when (syncMode) {
            RedisSyncMode.ENTITY ->
                RedisSyncService<T>(
                    redis = redis,
                    channel = updateChannel,
                    entityType = entityType,
                    gson = gson,
                    localOrigin = localSyncOrigin,
                )

            RedisSyncMode.INVALIDATION ->
                RedisInvalidationSyncService(
                    redis = redis,
                    channel = updateChannel,
                    loadEntity = storage::load,
                    gson = gson,
                    localOrigin = localSyncOrigin,
                    invalidationCoalesceMillis = invalidationCoalesceWindow.inWholeMilliseconds,
                )
        }

    val repo = CachedRepository(
        config = config,
        storage = storage,
        syncService = syncService,
        scope = scope,
    )

    runBlocking { repo.init().getOrThrow() }
    return repo
}
