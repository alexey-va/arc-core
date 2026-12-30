package ru.arc.paper.display

import com.github.retrooper.packetevents.protocol.item.ItemStack as PacketItemStack
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.papermc.paper.event.packet.PlayerChunkLoadEvent
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Chunk
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.ItemStack
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcNativeCleanupService
import ru.arc.paper.player.TestPaperPlugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.loadPlugin
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.function.BooleanSupplier
import java.util.logging.Filter
import java.util.logging.LogRecord
import java.util.logging.Level

class PaperPacketDisplayBudgetTest : FreeSpec({
    "a large scene in another world costs no viewer slices and remains ready after a transfer" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val lobby = paper.addSimpleWorld("lobby")
            val tables = paper.addSimpleWorld("tables")
            val player = paper.addPlayer("Visitor")
            var world = lobby.uid
            val audience = object : TestPacketDisplayAudience() {
                override fun capture() = fixedAudience(player, world).capture()
                override fun checkThread() = Unit
            }
            val scheduler = TestTaskScheduler()
            // Enough for 33 capture batches and one local batch, but not another 32 foreign batches.
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 48, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            fun sweep(): List<PacketDisplayFrame> {
                val done = displays.refresh()
                scheduler.tick()
                done.isDone shouldBe true
                done.join()
                return transport.frames.last()
            }
            try {
                val sign = displays.spawnText(Location(lobby, 1.0, 64.0, 1.0), Component.empty())
                repeat(512) { displays.spawnText(Location(tables, 1.0, 64.0, 1.0), Component.empty()) }
                sweep().single().entityId shouldBe sign.entityId
                world = tables.uid
                val visible = sweep()
                visible.size shouldBe 512
                visible.all { it.worldId == tables.uid } shouldBe true
                world = UUID.randomUUID()
                sweep().isEmpty() shouldBe true
                world = lobby.uid
                sweep().single().entityId shouldBe sign.entityId
            } finally {
                cleanup.drain(displays.closeAsync())
                work.close()
            }
        }
    }

    "a pose crosses capture slices as a unit without bypassing audience, membership or cleanup" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("pose-yield")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            val pose = displays.createPoseGroup()
            val point = Location(world, 1.0, 64.0, 1.0)
            fun display() = displays.spawnText(point, Component.empty())
            val hand = display().apply { poseGroup = pose }
            repeat(39) { display() }
            val tool = display().apply { poseGroup = pose }
            val blocked = display().apply { poseGroup = pose; hideFrom(player) }
            val capture = displays.refresh()
            for (step in 1..40) {
                if (capture.isDone) break
                val next = point.clone().add(step * .1, 0.0, 0.0)
                hand.teleport(next)
                tool.teleport(next)
                scheduler.tick()
            }
            capture.isDone shouldBe true
            capture.join()
            val frames = transport.frames.single().filter { it.poseKey != null }
            frames.map { it.entityId }.toSet() shouldBe setOf(hand.entityId, tool.entityId)
            frames.first().poseKey shouldBe frames.last().poseKey
            frames.first().x shouldBe frames.last().x
            shouldThrow<IllegalStateException> { hand.attachTo(player) }
            repeat(5) { display().poseGroup = pose }
            val extra = display()
            shouldThrow<IllegalArgumentException> { extra.poseGroup = pose }
            extra.poseGroup shouldBe null
            blocked.remove()
            extra.poseGroup = pose
            hand.poseGroup = null
            hand.attachTo(player)
            shouldThrow<IllegalStateException> { hand.poseGroup = pose }
            val closing = displays.closeAsync()
            cleanup.drain(closing)
            work.close()
            pose.members.size shouldBe 0
        }
    }

    "a chunk lost during the yield before a group predicate cannot spawn a stale display" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("group-yield")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val east = Chunk.getChunkKey(1, 0)
            val sent = mutableSetOf(0L, east)
            val snapshot = fixedAudience(player, world.uid).capture().single().copy(sentChunks = sent::contains)
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = listOf(snapshot)
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            var calls = 0
            val group = displays.createAudienceGroup { calls++; true }
            val plain = displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty())
            val grouped = displays.spawnText(Location(world, 16.0, 64.0, 0.0), Component.empty()).apply { audienceGroup = group }
            val interrupted = displays.refresh()
            scheduler.tick(3) // Audience, frame batch, plain display, then yield before the first group predicate.
            calls shouldBe 0
            sent.remove(east) // No event: the point query itself must be current when the group runs.
            scheduler.tick(10)
            interrupted.join()
            transport.frames.single().map { it.entityId } shouldBe listOf(plain.entityId)
            calls shouldBe 0
            sent.add(east)
            val replay = displays.refresh()
            scheduler.tick(10)
            replay.join()
            transport.frames.last().map { it.entityId } shouldBe listOf(plain.entityId, grouped.entityId)
            calls shouldBe 1
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "same-world teleport and removal fence work already captured for the old position" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("teleport-fence")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val start = Location(world, 0.0, 64.0, 0.0)
            val end = Location(world, 100.0, 64.0, 0.0)
            val viewer = fixedAudience(player, world.uid).capture().single()
            var x = start.x
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = listOf(viewer.copy(x = x))
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            val marker = displays.spawnText(start, Component.text("near"))
            fun done() = displays.refresh().also { scheduler.tick(12) }.join()
            done()
            val warm = displays.refresh()
            scheduler.tick(2)
            x = end.x
            plugin.server.pluginManager.callEvent(PlayerTeleportEvent(player, start, end, PlayerTeleportEvent.TeleportCause.PLUGIN))
            scheduler.tick(12)
            warm.join()
            transport.frames.size shouldBe 1
            done()
            transport.frames.last() shouldBe emptyList()
            x = start.x
            val returning = displays.refresh()
            scheduler.tick(3)
            marker.remove()
            scheduler.tick(12)
            returning.join()
            transport.frames.size shouldBe 2
            done()
            transport.frames.last() shouldBe emptyList()
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "privacy revoked during a warmed static sweep cannot publish cached visibility" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("cached-privacy")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            val handle = displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("private"))
            val first = displays.refresh(); scheduler.tick(20); first.join()
            transport.frames.size shouldBe 1
            val cached = displays.refresh()
            scheduler.tick(2) // Capture audience, pin privacy, reuse frames, then yield at the existing viewer.
            cached.isDone shouldBe false
            handle.hideFrom(player)
            scheduler.tick(20); cached.join()
            transport.frames.size shouldBe 1
            val fresh = displays.refresh(); scheduler.tick(20); fresh.join()
            transport.frames.size shouldBe 2
            transport.frames.last() shouldBe emptyList()
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "a warmed static scene spends no per-display capture or visibility quanta" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("static-budget")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 4, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            repeat(336) { displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("static-$it")) }
            fun refreshTicks(): Int {
                val sweep = displays.refresh()
                var ticks = 0
                while (!sweep.isDone) { check(++ticks < 100); scheduler.tick() }
                sweep.join()
                return ticks
            }
            (refreshTicks() > 10) shouldBe true
            val initial = transport.frames.last()
            refreshTicks() shouldBe 1 // audience, existing-viewer check, submission, completion
            (transport.frames.last() === initial) shouldBe true
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "a static scene never caches a mixed chunk result across a yield" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("static-chunk-fence")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            var sent = true
            var probes = 0
            val snapshot = fixedAudience(player, world.uid).capture().single().copy(sentChunks = { probes++; sent })
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = listOf(snapshot)
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            repeat(17) { displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()) }
            val interrupted = displays.refresh()
            scheduler.tick(4) // Audience, two frame batches and the first 16 visibility checks.
            probes shouldBe 1
            sent = false
            scheduler.tick(10)
            interrupted.join()
            probes shouldBe 2
            transport.frames shouldBe emptyList()
            sent = true
            val fresh = displays.refresh()
            scheduler.tick(10)
            fresh.join()
            transport.frames.single().size shouldBe 17
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "a grouped scene rechecks the sent chunk after every yield and shares hits and misses within a batch" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("chunk-batches")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val sent = mutableSetOf(0L)
            val chunks = object : Set<Long> by sent {
                var reads = 0
                override fun contains(element: Long): Boolean { reads++; return element in sent }
            }
            val viewer = fixedAudience(player, world.uid).capture().single().copy(sentChunks = chunks::contains)
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = listOf(viewer)
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            var calls = 0
            val group = displays.createAudienceGroup { calls++; true }
            val handles = List(33) {
                displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()).apply { audienceGroup = group }
            }
            val sweep = displays.refresh()
            scheduler.tick(5) // Audience, three frame batches and the first display's native predicate.
            calls shouldBe 1
            sent.clear()
            scheduler.tick() // 16 misses.
            sent.add(0L)
            scheduler.tick(5) // 16 hits and admission.
            sweep.isDone shouldBe true
            sweep.join()
            transport.frames.single().map { it.entityId } shouldBe (handles.take(1) + handles.takeLast(16)).map { it.entityId }
            calls shouldBe 1
            chunks.reads shouldBe 3

            handles[20].teleport(Location(world, -0.5, 64.0, 0.0))
            val mixed = displays.refresh()
            scheduler.tick(15)
            mixed.isDone shouldBe true
            mixed.join()
            transport.frames.last().map { it.entityId } shouldBe handles.filterIndexed { i, _ -> i != 20 }.map { it.entityId }
            calls shouldBe 2

            val chunk = world.getChunkAt(0, 0)
            val interrupted = displays.refresh()
            scheduler.tick(4) // Cached frames, existing viewer, group and first 16-part batch.
            interrupted.isDone shouldBe false
            calls shouldBe 3
            sent.clear()
            plugin.server.pluginManager.callEvent(PlayerChunkUnloadEvent(chunk, player))
            scheduler.tick(10)
            interrupted.isDone shouldBe true
            interrupted.join()
            transport.frames.size shouldBe 2 // The old viewer epoch may not publish a partial scene.

            sent.add(0L)
            plugin.server.pluginManager.callEvent(PlayerChunkLoadEvent(chunk, player))
            val replay = displays.refresh()
            scheduler.tick(10)
            replay.isDone shouldBe true
            replay.join()
            transport.frames.size shouldBe 3
            transport.frames.last() shouldBe transport.frames[1]
            transport.lastResetChunks shouldBe setOf(0L)
            calls shouldBe 4
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "hidden mounts share a memory batch without carrying a chunk hit across a native yield" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("private-mount-budget")
            val player = paper.addPlayer("Viewer")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val sent = mutableSetOf(0L)
            val snapshot = fixedAudience(player, world.uid).capture().single().copy(sentChunks = sent::contains)
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = listOf(snapshot)
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                audience, work, false, cleanup)
            val anchor = Location(world, 0.0, 64.0, 0.0)
            val first = displays.spawnText(anchor, Component.empty()).apply { attachTo(player) }
            repeat(15) {
                displays.spawnText(anchor, Component.empty()).apply {
                    isVisibleByDefault = false
                    attachTo(player)
                }
            }
            displays.spawnText(anchor, Component.empty())
            val sweep = displays.refresh()
            scheduler.tick(4) // Audience, two frame batches and the first visible mount.
            sweep.isDone shouldBe false
            sent.clear()
            scheduler.tick(4) // One batch of 15 private exclusions and one chunk miss, then admission.
            sweep.isDone shouldBe true
            sweep.join()
            transport.frames.single().map { it.entityId } shouldBe listOf(first.entityId)
            val closing = displays.closeAsync()
            cleanup.drain(closing)
            work.close()
        }
    }

    "the last handle retires viewers within budget and an idle owner stops audience and event-loop work" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val players = List(5) { paper.addPlayer("Viewer-$it") }
            val world = paper.addSimpleWorld("idle-displays")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 2, Long.MAX_VALUE)
            val cleanup = QueueCleanup(); val transport = BudgetTransport()
            var captures = 0
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture(): List<PacketDisplayViewer> {
                    captures++
                    return players.flatMap { fixedAudience(it, world.uid).capture() }
                }
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience, work, false, cleanup)
            val location = Location(world, 0.0, 64.0, 0.0)
            val handle = displays.spawnText(location, Component.text("first"))
            val initial = displays.refresh(); scheduler.tick(30); initial.join()
            captures shouldBe 1
            transport.frames.size shouldBe players.size

            handle.remove()
            transport.admission = CompletableFuture()
            val retiring = displays.refresh()
            scheduler.tick()
            transport.frames.takeLast(2).map { it.size } shouldBe listOf(0, 0)
            transport.frames.size shouldBe players.size + 2
            captures shouldBe 1
            retiring.isDone shouldBe false
            val next = displays.spawnText(location, Component.text("next"))
            (displays.refresh() === retiring) shouldBe true
            scheduler.tick(10)
            transport.frames.size shouldBe players.size * 2
            retiring.isDone shouldBe false

            transport.admission.complete(null)
            retiring.join()
            val resumed = displays.refresh(); scheduler.tick(30); resumed.join()
            captures shouldBe 2
            transport.frames.takeLast(players.size).forEach { it.single().entityId shouldBe next.entityId }
            next.remove()
            val empty = displays.refresh(); scheduler.tick(10); empty.join()
            transport.drained = true // Removal has now drained, not merely entered the event loop.
            val idle = displays.refresh(); scheduler.tick(10); idle.join()
            transport.closeCalls shouldBe 0
            repeat(5) { displays.refresh().isDone shouldBe true }
            captures shouldBe 2
            transport.frames.size shouldBe players.size * 4
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "an empty owner still captures participants that can create the next scene" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("Viewer")
            val world = paper.addSimpleWorld("idle-participant")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), maximumNanos = Long.MAX_VALUE)
            val cleanup = QueueCleanup(); val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            val location = Location(world, 0.0, 64.0, 0.0)
            val initial = displays.spawnText(location, Component.text("first"))
            val shown = displays.refresh(); scheduler.tick(10); shown.join()
            initial.remove()
            var captures = 0
            displays.participate(object : PacketDisplayCaptureParticipant {
                override fun captureSteps(viewers: List<PacketDisplayViewer>): Iterator<Unit> = sequence {
                    captures++
                    viewers.single().id shouldBe player.uniqueId
                    displays.spawnText(location, Component.text("next"))
                    yield(Unit)
                }.iterator()
                override fun closeSteps() = emptyList<Unit>().iterator()
            })
            val next = displays.refresh(); scheduler.tick(10); next.join()
            captures shouldBe 1
            transport.closeCalls shouldBe 0
            transport.frames.last().single().metadata.content shouldBe PacketDisplayContent.Text(Component.text("next"))
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "disconnect cancellation is quiet but admission failures stay observable and the next sweep retries" {
        for (failure in listOf(CancellationException("channel closed"),
            CompletionException(CompletionException(CancellationException("channel closed"))),
            IllegalStateException("encoder failed", CancellationException("not an expected disconnect")))) {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val player = paper.addPlayer("Viewer")
                val world = paper.addSimpleWorld("disconnect")
                val scheduler = TestTaskScheduler()
                val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), maximumNanos = Long.MAX_VALUE)
                val cleanup = QueueCleanup()
                val transport = BudgetTransport().apply { admission = CompletableFuture.failedFuture(failure) }
                val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                    fixedAudience(player, world.uid), work, false, cleanup)
                val records = mutableListOf<LogRecord>()
                val previousLevel = plugin.logger.level
                plugin.logger.level = Level.ALL
                val previousFilter = plugin.logger.filter
                plugin.logger.filter = Filter { records.add(it); false }
                try {
                    displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("one"))
                    val failed = displays.refresh()
                    scheduler.tick(20)
                    failed.isCompletedExceptionally shouldBe true
                    records.map { it.message } shouldBe if (failure.javaClass == IllegalStateException::class.java) listOf(
                        "Packet display admission failed", "Packet display capture failed; the next sweep will retry",
                    ) else emptyList()
                    transport.admission = CompletableFuture.completedFuture(null)
                    val retry = displays.refresh()
                    scheduler.tick(20)
                    retry.join()
                    transport.frames.size shouldBe 2
                    val closing = displays.closeAsync(); cleanup.drain(closing)
                } finally { plugin.logger.filter = previousFilter; plugin.logger.level = previousLevel; work.close() }
            }
        }
    }

    "forgetting a disconnected viewer stays quiet without claiming successful cleanup" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("Viewer")
            val world = paper.addSimpleWorld("quit")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), maximumNanos = Long.MAX_VALUE)
            val cleanup = QueueCleanup(); val transport = BudgetTransport()
            var online = true
            val audience = object : TestPacketDisplayAudience() {
                override fun checkThread() = Unit
                override fun capture() = if (online) fixedAudience(player, world.uid).capture() else emptyList()
            }
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience, work, false, cleanup)
            val records = mutableListOf<LogRecord>()
            val previousFilter = plugin.logger.filter
            plugin.logger.filter = Filter { records.add(it); false }
            try {
                displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("one"))
                val initial = displays.refresh(); scheduler.tick(20); initial.join()
                online = false
                transport.terminal = CompletableFuture.failedFuture(CancellationException("Packet display channel is closed"))
                val forgotten = displays.refresh(); scheduler.tick(20)
                forgotten.isCompletedExceptionally shouldBe true
                transport.closeAsync().isCompletedExceptionally shouldBe true
                val next = displays.refresh(); scheduler.tick(20); next.join()
                records shouldBe emptyList()
                val closing = displays.closeAsync(); cleanup.drain(closing)
            } finally { plugin.logger.filter = previousFilter; work.close() }
        }
    }

    "large plain and grouped scenes admit every consecutive frame within 128 steps" {
        for ((handleCount, viewerCount, grouped) in listOf(Triple(168, 1, false), Triple(200, 4, true), Triple(336, 1, false), Triple(336, 2, true))) {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val players = List(viewerCount) { paper.addPlayer("Viewer-$it") }
                val world = paper.addSimpleWorld("large-frames")
                val scheduler = TestTaskScheduler()
                val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), maximumSteps = 128, maximumNanos = 2_000_000L, nanoTime = { 0 })
                val cleanup = QueueCleanup(); val transport = BudgetTransport()
                var tick = 0L
                var groupCalls = 0
                val audience = object : TestPacketDisplayAudience() {
                    override fun checkThread() = Unit
                    override fun capture() = players.map { PacketDisplayViewer(it, it.uniqueId, world.uid, it.entityId,
                        emptySet(), 0.0, 64.0, 0.0, { key -> key == 0L }, height = 1.8) }
                }
                val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience,
                    work, false, cleanup, java.util.function.LongSupplier { tick })
                val group = if (grouped) displays.createAudienceGroup {
                    org.bukkit.Bukkit.isPrimaryThread() shouldBe true
                    groupCalls++
                    true
                } else null
                val handles = List(handleCount) {
                    displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("moving")).apply { audienceGroup = group }
                }
                val ids = handles.map { it.entityId }.toSet()
                repeat(4) { frame ->
                    if (frame > 0) { tick++; scheduler.tick() }
                    handles.forEach { it.teleport(Location(world, frame.toDouble(), 64.0, 0.0)) }
                    displays.refresh().isDone shouldBe true
                    transport.frames.size shouldBe (frame + 1) * viewerCount
                    transport.frames.takeLast(viewerCount).forEach { captured ->
                        captured.size shouldBe handleCount
                        captured.map { it.entityId }.toSet() shouldBe ids
                        captured.map { it.x }.toSet() shouldBe setOf(frame.toDouble())
                    }
                    groupCalls shouldBe if (grouped) (frame + 1) * viewerCount else 0
                }
                transport.frames.first().map { it.x }.toSet() shouldBe setOf(0.0)
                val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
            }
        }
    }

    "uncached audience predicates retain individual native budget steps" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("Viewer")
            val world = paper.addSimpleWorld("native-predicates")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 4, Long.MAX_VALUE)
            val cleanup = QueueCleanup(); val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            var calls = 0
            repeat(30) {
                displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()).audienceGroup =
                    displays.createAudienceGroup { calls++; true }
            }
            val sweep = displays.refresh()
            scheduler.tick()
            calls shouldBe 1 // Audience plus two frame chunks leave one native predicate step.
            scheduler.tick()
            calls shouldBe 5
            sweep.isDone shouldBe false
            transport.frames shouldBe emptyList()
            scheduler.tick(20)
            sweep.join()
            calls shouldBe 30
            transport.frames.single().size shouldBe 30
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "short frames use the current tick allowance and async admission completes without a native polling tick" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("FastViewer")
            val world = paper.addSimpleWorld("short-frames")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), nanoTime = { 0 })
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            var tick = 0L
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup, java.util.function.LongSupplier { tick })
            val handle = displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("moving"))
            displays.refresh().isDone shouldBe true
            transport.frames.size shouldBe 1
            repeat(3) {
                tick++
                scheduler.tick()
                handle.teleport(Location(world, tick.toDouble(), 64.0, 0.0))
                displays.refresh().isDone shouldBe true
                transport.frames.size shouldBe tick.toInt() + 1
            }
            tick++
            transport.admission = CompletableFuture()
            val pending = displays.refresh()
            pending.isDone shouldBe false
            val sent = transport.frames.size
            handle.teleport(Location(world, 10.0, 64.0, 0.0))
            (pending === displays.refresh()) shouldBe true
            transport.frames.size shouldBe sent
            transport.admission.complete(null)
            pending.isDone shouldBe true // No scheduler.tick() is needed to release the capture gate.
            tick++
            displays.refresh().isDone shouldBe true
            transport.frames.last().single().x shouldBe 10.0
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "two owners share the same native budget and coalesce a partially captured sweep" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 8, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            var calls = 0
            val audience = object : PacketDisplayAudienceSource {
                override fun checkThread() = Unit
                override fun isCurrent(viewer: PacketDisplayViewer) = true
                override fun captureSteps(accept: (PacketDisplayViewer) -> Unit) = sequence {
                    repeat(40) { calls++; yield(Unit) }
                }.iterator()
            }
            val a = PaperPacketDisplays(plugin, BudgetTransport(), LifecycleTaskScope(TestTaskScheduler()), audience, work, false, cleanup)
            val b = PaperPacketDisplays(plugin, BudgetTransport(), LifecycleTaskScope(TestTaskScheduler()), audience, work, false, cleanup)
            val world = paper.addSimpleWorld("budget")
            repeat(300) { a.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()) }
            b.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty())
            val first = a.refresh(); val second = b.refresh()
            (first === a.refresh()) shouldBe true
            calls shouldBe 0
            scheduler.tick()
            calls shouldBe 8
            first.isDone shouldBe false; second.isDone shouldBe false
            repeat(100) { scheduler.tick() }
            first.join(); second.join()
            calls shouldBe 80
            val ca = a.closeAsync(); val cb = b.closeAsync()
            cleanup.drain(ca, cb)
            work.close()
        }
    }

    "close is nonwaiting and keeps the transport until accepted admission and actual cleanup finish" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("Viewer")
            val world = paper.addSimpleWorld("drain")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 8, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport().apply {
                admission = CompletableFuture(); terminal = CompletableFuture()
            }
            val audience = fixedAudience(player, world.uid)
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience, work, false, cleanup)
            val handle = displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("one"))
            val sweep = displays.refresh()
            repeat(10) { scheduler.tick() }
            transport.frames.size shouldBe 1
            sweep.isDone shouldBe false
            val closing = displays.closeAsync()
            handle.isValid shouldBe false
            transport.closed shouldBe false
            closing.isDone shouldBe false
            cleanup.scheduler.tick(10)
            transport.closed shouldBe false
            transport.admission.complete(null)
            cleanup.scheduler.tick()
            closing.isDone shouldBe false
            transport.terminal.complete(null)
            cleanup.drain(closing)
            transport.closed shouldBe true
            work.close()
        }
    }

    "empty owner closes its transport once even after the host stops accepting work" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(null, UUID.randomUUID()), cleanup = cleanup)
            cleanup.work.close()
            repeat(2) {
                val done = displays.closeAsync()
                done.isDone shouldBe true
                done.join()
            }
            transport.transportCloses shouldBe 1
        }
    }

    "a pending native retirement keeps an otherwise empty owner on the host budget" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(null, UUID.randomUUID()), cleanup = cleanup)
            val retired = displays.retireNative("test", List(5) { Unit }.iterator())
            val done = displays.closeAsync()
            done.isDone shouldBe false
            transport.transportCloses shouldBe 0
            cleanup.drain(retired, done)
            transport.transportCloses shouldBe 1
        }
    }

    "host stop cancels incomplete cleanup and never reports successful drain" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val work = BudgetedTaskQueue(LifecycleTaskScope(TestTaskScheduler()))
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), fixedAudience(null, UUID.randomUUID()), work, false, cleanup)
            var cleaned = 0
            displays.participate(object : PacketDisplayCaptureParticipant {
                override fun captureSteps(viewers: List<PacketDisplayViewer>) = emptyList<Unit>().iterator()
                override fun closeSteps() = sequence { repeat(500) { cleaned++; yield(Unit) } }.iterator()
            })
            val closing = displays.closeAsync()
            cleanup.scheduler.tick()
            cleaned shouldBe 3
            closing.isDone shouldBe false
            cleanup.work.close()
            closing.isCompletedExceptionally shouldBe true
            transport.closed shouldBe true
            work.close()
        }
    }

    "privacy revoked midway through a large capture does not publish the prepared audience" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("PrivateViewer")
            val world = paper.addSimpleWorld("privacy")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 4, Long.MAX_VALUE)
            val cleanup = QueueCleanup(); val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), fixedAudience(player, world.uid), work, false, cleanup)
            var groupCalls = 0
            val group = displays.createAudienceGroup { groupCalls++; true }
            val handles = List(30) {
                displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()).apply { audienceGroup = group }
            }
            val sweep = displays.refresh()
            scheduler.tick() // Audience, two frame chunks, then the first eligible group's native predicate.
            groupCalls shouldBe 1
            sweep.isDone shouldBe false
            transport.frames shouldBe emptyList()
            handles.forEach { it.hideFrom(player) }
            repeat(100) { scheduler.tick() }
            sweep.join()
            transport.frames shouldBe emptyList()
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }

    "a newly admitted viewer never receives text captured before the private audience changed" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val player = paper.addPlayer("NewAudience")
            val world = paper.addSimpleWorld("private-text")
            val scheduler = TestTaskScheduler()
            val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 1, Long.MAX_VALUE)
            val cleanup = QueueCleanup()
            val transport = BudgetTransport()
            val displays = PaperPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()),
                fixedAudience(player, world.uid), work, false, cleanup)
            val handle = displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.text("Private A"))
            handle.isVisibleByDefault = false
            val sweep = displays.refresh()
            scheduler.tick(2) // Capture viewer, then immutable A frame; viewer admission has not started.
            sweep.isDone shouldBe false
            transport.frames shouldBe emptyList()
            handle.text(Component.text("Public B"))
            handle.showTo(player)
            scheduler.tick(20)
            sweep.join()
            transport.frames shouldBe emptyList()

            val fresh = displays.refresh()
            scheduler.tick(20)
            fresh.join()
            transport.frames.single().single().metadata.content shouldBe PacketDisplayContent.Text(Component.text("Public B"))
            val closing = displays.closeAsync(); cleanup.drain(closing); work.close()
        }
    }
})

private fun fixedAudience(player: Player?, world: UUID) = object : TestPacketDisplayAudience() {
    override fun checkThread() = Unit
    override fun capture() = player?.let { listOf(PacketDisplayViewer(it, it.uniqueId, world, it.entityId,
        emptySet(), 0.0, 64.0, 0.0, { key -> key == 0L }, height = 1.8)) }.orEmpty()
}
private class QueueCleanup : ArcNativeCleanupService {
    val scheduler = TestTaskScheduler()
    val work = BudgetedTaskQueue(LifecycleTaskScope(scheduler), 3, Long.MAX_VALUE)
    override fun submit(owner: String, step: BooleanSupplier): CompletionStage<Void> =
        work.submit({ true }, step::getAsBoolean).thenApply<Void> { null }.minimalCompletionStage()
    fun drain(vararg futures: CompletableFuture<Void>) {
        var ticks = 0
        while (futures.any { !it.isDone }) { check(++ticks < 1000); scheduler.tick() }
        futures.forEach { it.join() }
    }
}
private class BudgetTransport : PacketDisplayTransport, PacketDisplayConnection {
    var closed = false
    var transportCloses = 0
    var closeCalls = 0
    var drained = false
    var admission = CompletableFuture.completedFuture<Void>(null)
    var terminal = CompletableFuture.completedFuture<Void>(null)
    val frames = mutableListOf<List<PacketDisplayFrame>>()
    var lastResetChunks = emptySet<Long>()
    private var next = 0
    override val identity = Any()
    override val isDrained: Boolean get() = drained
    override fun blockStateId(block: BlockData): Int = error("Not used")
    override fun itemSnapshot(item: ItemStack): PacketItemStack = error("Not used")
    override fun nextEntityId(world: World) = ++next
    override fun connection(player: Player): PacketDisplayConnection = this
    override fun forget(player: Player) = Unit
    override fun close() { transportCloses++; closed = true }
    override fun closeAsync(): CompletableFuture<Void> { closeCalls++; return terminal.copy() }
    override fun submit(desired: List<PacketDisplayFrame>, resetChunks: Set<Long>, resetAll: Boolean,
        desiredPassengers: Map<Int,List<Int>>, nativePassengerSnapshots: Map<Int,List<Int>>, liveVehicleIds: Set<Int>?) { frames.add(desired) }
    override fun submitAsync(desired: List<PacketDisplayFrame>, resetChunks: Set<Long>, resetAll: Boolean,
        desiredPassengers: Map<Int,List<Int>>, nativePassengerSnapshots: Map<Int,List<Int>>, liveVehicleIds: Set<Int>?): CompletableFuture<Void> {
        lastResetChunks = resetChunks
        drained = false; frames.add(desired); return admission.copy()
    }
}
