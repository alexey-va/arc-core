package ru.arc.redis.network

import ru.arc.network.BackendServerId
import ru.arc.redis.RedisOperations
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * One observed or prepared player transfer in a consumer-owned Redis hash. [encoded] is the
 * exact wire value. New writers include a unique attempt nonce. Keep the original bytes on read.
 * A lost CAS never retries against a later attempt. Redis completions have no thread affinity.
 */
class RedisArrivalTicket(
    private val redis: RedisOperations,
    private val hashKey: String,
    private val playerId: UUID,
    val destination: BackendServerId,
    private val issuedAtMillis: Long,
    private val expiresAtMillis: Long,
    val encoded: String,
) {
    init {
        require(hashKey.isNotBlank() && encoded.isNotEmpty()) { "Missing arrival ticket key or payload" }
        require(issuedAtMillis >= 0 && expiresAtMillis >= issuedAtMillis) { "Invalid arrival ticket lifetime" }
    }

    fun isFresh(nowMillis: Long): Boolean = nowMillis in issuedAtMillis..expiresAtMillis

    fun issue(previous: String?): CompletableFuture<Boolean> =
        redis.compareAndSetMapEntry(hashKey, playerId.toString(), previous, encoded)

    private fun remove(): CompletableFuture<Boolean> =
        redis.compareAndSetMapEntry(hashKey, playerId.toString(), encoded, null)

    /** A successful dispatch leaves the ticket for the receiver. Only use with a unique wire attempt. */
    fun send(dispatch: () -> CompletableFuture<Boolean>): CompletableFuture<Boolean> {
        val result = try {
            dispatch()
        } catch (failure: Exception) {
            CompletableFuture.failedFuture(failure)
        }
        return result.handle { sent, failure ->
            if (sent == true && failure == null) CompletableFuture.completedFuture(true)
            else remove().handle { _, cleanupFailure ->
                if (failure != null) {
                    if (cleanupFailure != null && cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    throw failure
                }
                if (cleanupFailure != null) throw cleanupFailure
                false
            }
        }.thenCompose { it }
    }

    /**
     * The receiving backend verifies its current native connection before claiming the exact row.
     * An expired row at its destination is retired. A lost race cannot claim the replacement.
     * A successful claim records arrival only. Admission and recovery belong to the consumer.
     */
    fun consume(
        arrivingPlayer: UUID,
        localBackend: BackendServerId,
        clockMillis: () -> Long,
        currentConnection: () -> CompletableFuture<Boolean>,
    ): CompletableFuture<Boolean> {
        if (arrivingPlayer != playerId || localBackend != destination) return CompletableFuture.completedFuture(false)
        return currentConnection().thenCompose { present ->
            val now = clockMillis()
            if (!present || now < issuedAtMillis) CompletableFuture.completedFuture(false)
            else {
                remove().thenApply { removed -> removed && now <= expiresAtMillis && isFresh(clockMillis()) }
            }
        }
    }
}
