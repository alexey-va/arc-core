package ru.arc.paper.chunk

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.World
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException

class PaperChunkSnapshotCaptureTest : FunSpec({
    test("visits one coordinate per step and exposes only detached loaded snapshots") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ChunkSnapshotCapture")
            val snapshot = mockk<ChunkSnapshot>()
            val chunk = mockk<Chunk> { every { getChunkSnapshot(true, false, false, false) } returns snapshot }
            val world = mockk<World> {
                every { isChunkLoaded(-2, 3) } returns true
                every { isChunkLoaded(5, -4) } returns false
                every { getChunkAt(-2, 3) } returns chunk
            }
            val loaded = Chunk.getChunkKey(-2, 3)
            val missing = Chunk.getChunkKey(5, -4)
            val capture = PaperChunkSnapshotCapture(world, longArrayOf(loaded, missing),
                includeHeightMap = true, includeLightData = false)

            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { scope ->
                BudgetedTaskQueue(scope, maximumSteps = 1, nanoTime = { 0L }).use { queue ->
                    val pending = queue.submit({ true }, capture::step)
                    verify(exactly = 0) { world.isChunkLoaded(any(), any()) }
                    paper.server.scheduler.performOneTick()
                    verify(exactly = 1) { world.isChunkLoaded(-2, 3) }
                    verify(exactly = 0) { world.isChunkLoaded(5, -4) }
                    pending.isDone shouldBe false
                    shouldThrow<IllegalStateException> { capture.snapshots() }

                    paper.server.scheduler.performOneTick()
                    pending.isDone shouldBe true
                    pending.join()
                    capture.snapshots() shouldBe mapOf(loaded to snapshot)
                    verify(exactly = 0) { world.getChunkAt(5, -4) }
                }
            }
        }
    }

    test("completes an empty request without entering Paper") {
        val world = mockk<World>()
        val capture = PaperChunkSnapshotCapture(world, longArrayOf())
        capture.step() shouldBe true
        capture.snapshots() shouldBe emptyMap()
        verify(exactly = 0) { world.isChunkLoaded(any(), any()) }
    }

    test("rejects stale work and propagates a native failure without exposing a partial capture") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ChunkSnapshotFailure")
            val nativeFailure = IllegalStateException("snapshot failed")
            val chunk = mockk<Chunk> { every { getChunkSnapshot(false, false, false) } throws nativeFailure }
            val world = mockk<World> {
                every { isChunkLoaded(0, 0) } returns false
                every { isChunkLoaded(1, 0) } returns true
                every { getChunkAt(1, 0) } returns chunk
            }
            val keys = longArrayOf(Chunk.getChunkKey(0, 0), Chunk.getChunkKey(1, 0))
            val capture = PaperChunkSnapshotCapture(world, keys)

            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { scope ->
                BudgetedTaskQueue(scope, maximumSteps = 1, nanoTime = { 0L }).use { queue ->
                    var current = true
                    val stale = queue.submit({ current }, capture::step)
                    paper.server.scheduler.performOneTick()
                    current = false
                    paper.server.scheduler.performOneTick()
                    shouldThrow<CancellationException> { stale.join() }
                    verify(exactly = 0) { world.isChunkLoaded(1, 0) }

                    val fresh = PaperChunkSnapshotCapture(world, keys)
                    val failed = queue.submit({ true }, fresh::step)
                    repeat(2) { paper.server.scheduler.performOneTick() }
                    shouldThrow<CompletionException> { failed.join() }.cause shouldBe nativeFailure
                    shouldThrow<IllegalStateException> { fresh.snapshots() }
                }
            }
        }
    }
})
