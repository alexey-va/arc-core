package ru.arc.metrics.paper

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.doubles.shouldBeExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Server
import org.bukkit.ServerTickManager
import org.bukkit.World
import org.bukkit.entity.SpawnCategory
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.bukkit.scheduler.BukkitScheduler
import ru.arc.metrics.core.MetricPoint

class PaperMetricsCollectorTest :
    FreeSpec({
        "labels each Purpur TPS window" {
            val server = metricsServer(doubleArrayOf(16.0, 17.0, 18.0, 19.0))

            PaperMetricsCollector(server).fastSnapshot().tpsValues() shouldBe
                mapOf("5s" to 16.0, "1m" to 17.0, "5m" to 18.0, "15m" to 19.0)
        }

        "uses legacy TPS defaults for incomplete arrays" {
            PaperMetricsCollector(metricsServer(doubleArrayOf(19.9, 19.8))).fastSnapshot().tpsValues() shouldBe
                mapOf("1m" to 19.9, "5m" to 19.8, "15m" to 20.0)
            PaperMetricsCollector(metricsServer(doubleArrayOf())).fastSnapshot().tpsValues() shouldBe
                mapOf("1m" to 20.0, "5m" to 20.0, "15m" to 20.0)
        }

        "uses constant-time Paper counters and preserves compatibility metrics" {
            val world = mockk<World>()
            every { world.name } returns "survival"
            every { world.environment } returns World.Environment.NORMAL
            every { world.players } returns emptyList()
            every { world.entityCount } returns 321
            every { world.chunkCount } returns 44
            every { world.tileEntityCount } returns 12
            every { world.tickableTileEntityCount } returns 7
            every { world.forceLoadedChunks } returns emptySet()
            every { world.viewDistance } returns 10
            every { world.simulationDistance } returns 8
            every { world.getSpawnLimit(any<SpawnCategory>()) } returns 70

            val enabledPlugin = mockk<Plugin>()
            every { enabledPlugin.isEnabled } returns true
            val pluginManager = mockk<PluginManager>()
            every { pluginManager.plugins } returns arrayOf(enabledPlugin)
            val scheduler = mockk<BukkitScheduler>()
            every { scheduler.pendingTasks } returns emptyList()

            val server = metricsServer(doubleArrayOf(19.9, 19.8, 19.7))
            every { server.worlds } returns listOf(world)
            every { server.pluginManager } returns pluginManager
            every { server.scheduler } returns scheduler

            val collector = PaperMetricsCollector(server)
            val fast = collector.fastSnapshot()
            val heavy = collector.heavySnapshot()

            fast.tpsValues() shouldBe mapOf("1m" to 19.9, "5m" to 19.8, "15m" to 19.7)
            fast.point("arc_players_online") shouldBeExactly 0.0
            heavy.point("arc_paper_world_entities", "world", "survival") shouldBeExactly 321.0
            heavy.point("arc_paper_world_loaded_chunks", "world", "survival") shouldBeExactly 44.0
            heavy.point("arc_loaded_chunks_total") shouldBeExactly 44.0
            verify(exactly = 1) { world.chunkCount }
            verify(exactly = 1) { world.entityCount }
            verify(exactly = 1) { world.tileEntityCount }
            verify(exactly = 1) { world.tickableTileEntityCount }
        }
    })

private fun metricsServer(tps: DoubleArray): Server {
    val tickManager = mockk<ServerTickManager>()
    every { tickManager.tickRate } returns 20.0f
    every { tickManager.isRunningNormally } returns true
    every { tickManager.isFrozen } returns false
    every { tickManager.isStepping } returns false
    every { tickManager.isSprinting } returns false

    val server = mockk<Server>()
    every { server.tps } returns tps
    every { server.onlinePlayers } returns emptyList()
    every { server.maxPlayers } returns 100
    every { server.worlds } returns emptyList()
    every { server.minecraftVersion } returns "1.21.11"
    every { server.bukkitVersion } returns "1.21.11-R0.1"
    every { server.serverTickManager } returns tickManager
    every { server.tickTimes } returns LongArray(100) { 5_000_000L }
    every { server.averageTickTime } returns 5.5
    return server
}

private fun List<MetricPoint>.tpsValues(): Map<String, Double> =
    filter { it.name == "arc_tps" }.associate { it.tags.getValue("window") to it.value }

private fun List<MetricPoint>.point(
    name: String,
    tagName: String? = null,
    tagValue: String? = null,
): Double =
    first {
        it.name == name && (tagName == null || it.tags[tagName] == tagValue)
    }.value
