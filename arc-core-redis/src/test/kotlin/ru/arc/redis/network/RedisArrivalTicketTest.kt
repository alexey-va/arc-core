package ru.arc.redis.network

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.network.BackendServerId
import ru.arc.redis.InMemoryRedis
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RedisArrivalTicketTest : StringSpec({
    val player = UUID(0, 1)
    val host = BackendServerId.of("survival")
    val key = "test:arrivals"
    fun ticket(redis: InMemoryRedis, attempt: String) = RedisArrivalTicket(redis, key, player, host, 100, 200, attempt)

    "dispatch, wrong backend and retired connections preserve the pending attempt until one matching arrival" {
        val redis = InMemoryRedis()
        val issued = ticket(redis, "first")
        issued.issue(null).join() shouldBe true
        issued.send { CompletableFuture.completedFuture(true) }.join() shouldBe true
        issued.consume(UUID(0, 2), host, { 100 }) { error("Wrong player") }.join() shouldBe false
        issued.consume(player, BackendServerId.of("spawn"), { 100 }) { error("Wrong backend") }.join() shouldBe false
        issued.consume(player, host, { 100 }) { CompletableFuture.completedFuture(false) }.join() shouldBe false
        redis.loadMapEntries(key, player.toString()).join().single() shouldBe "first"

        val arrivals = List(8) { issued.consume(player, host, { 200 }) { CompletableFuture.completedFuture(true) } }
        arrivals.count { it.join() } shouldBe 1
        redis.loadMapEntries(key, player.toString()).join().single() shouldBe null
    }

    "a delayed arrival and a failed send cannot delete a replacement in the same slot" {
        val redis = InMemoryRedis()
        val first = ticket(redis, "first")
        val second = ticket(redis, "second")
        first.issue(null).join() shouldBe true
        val sent = CompletableFuture<Boolean>()
        val present = CompletableFuture<Boolean>()
        val sending = first.send { sent }
        val arriving = first.consume(player, host, { 150 }) { present }
        second.issue(first.encoded).join() shouldBe true
        sent.complete(false)
        present.complete(true)
        sending.join() shouldBe false
        arriving.join() shouldBe false
        redis.loadMapEntries(key, player.toString()).join().single() shouldBe "second"
    }

    "an early or expired receipt never authorizes gameplay even if the Redis acknowledgement was delayed" {
        for ((claimTime, completionTime) in listOf(99L to 99L, 201L to 201L, 200L to 201L)) {
            val redis = InMemoryRedis()
            val issued = ticket(redis, "first")
            issued.issue(null).join() shouldBe true
            var now = claimTime
            issued.consume(player, host, { now.also { now = completionTime } }) {
                CompletableFuture.completedFuture(true)
            }.join() shouldBe false
            redis.loadMapEntries(key, player.toString()).join().single() shouldBe (if (claimTime < 100) "first" else null)
        }
    }
})
