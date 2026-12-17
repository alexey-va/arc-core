package ru.arc.paper.display

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class PaperVisualAudienceTest : FreeSpec({
    "inclusive distance tiers, vertical distance, XZ sky mode and cadence are independent" {
        val gate = PaperVisualAudience(16.0, 32.0, 128.0)
        val details = listOf(0.0, 16.0, 16.01, 32.0, 32.01, 128.0, 128.01).map { gate.atOffset(0.0, it, 0.0) }
        details shouldBe listOf(VisualDetail.FULL, VisualDetail.FULL, VisualDetail.REDUCED, VisualDetail.REDUCED,
            VisualDetail.STATIC, VisualDetail.STATIC, VisualDetail.HIDDEN)
        VisualDetail.entries.map { tier -> (1L..20L).count { gate.updateDue(tier, it) } } shouldBe listOf(0, 0, 5, 20)
        PaperVisualAudience(16.0, 32.0, 128.0, 4, true).atOffset(0.0, 100.0, 12.0) shouldBe VisualDetail.FULL
        shouldThrow<IllegalArgumentException> { PaperVisualAudience(16.0, 4.0, 128.0) }
        shouldThrow<IllegalArgumentException> { PaperVisualAudience(0.0, 4.0, Double.NaN) }
        shouldThrow<IllegalArgumentException> { PaperVisualAudience(4.0, 16.0, 32.0, 0) }
    }

    "camera rejects before tracing, sight is shared only at the same anchor and expires after six ticks" {
        MockBukkitTestRuntime.open().use { paper ->
            val probe = SightProbe(paper)
            val gate = PaperVisualAudience(10.0, 10.0, 10.0)
            val anchor = Location(probe.anchorWorld, 1.0, 64.0, 11.0)
            fun detail() = gate.detail(probe.player, anchor, 1.5)
            probe.yaw = 180f
            detail() shouldBe VisualDetail.HIDDEN
            probe.rays shouldBe 0
            probe.yaw = 0f
            repeat(8) { detail() shouldBe VisualDetail.FULL }
            probe.rays shouldBe 1
            anchor.z += 0.001
            detail() shouldBe VisualDetail.HIDDEN
            anchor.z = 11.0
            probe.wall = true
            paper.performTicks(6)
            detail() shouldBe VisualDetail.HIDDEN
            probe.rays shouldBe 6
            probe.wall = false
            probe.x = 2.0
            anchor.z = 10.0
            detail() shouldBe VisualDetail.FULL
            probe.rays shouldBe 7
            // A second viewer at the same location cannot inherit the first viewer's sight.
            probe.wall = true
            gate.detail(probe.newPlayer(), anchor) shouldBe VisualDetail.HIDDEN
            probe.rays shouldBe 8
        }
    }

    "unloaded and unsent terrain is never traced, an exposed edge keeps a large model visible" {
        MockBukkitTestRuntime.open().use { paper ->
            val probe = SightProbe(paper)
            val center = Location(probe.anchorWorld, 1.0, 64.0, 11.0)
            fun detail() = PaperVisualAudience(10.0, 10.0, 10.0).detail(probe.player, center, 1.5)
            probe.loaded = false
            detail() shouldBe VisualDetail.HIDDEN
            probe.loaded = true
            probe.sent = false
            detail() shouldBe VisualDetail.HIDDEN
            probe.rays shouldBe 0
            probe.sent = true
            probe.wall = true
            probe.edge = true
            detail() shouldBe VisualDetail.FULL
            probe.rays shouldBe 2
        }
    }
})

internal class SightProbe(paper: MockBukkitTestRuntime) {
    val anchorWorld = paper.addSimpleWorld("visual-audience")
    var rays = 0
    var x = 1.0
    var yaw = 0f
    var sent = true
    var loaded = true
    var wall = false
    var edge = false
    val world = mockk<World>()
    init {
        every { world.uid } returns anchorWorld.uid
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } answers { loaded }
        every { world.rayTraceBlocks(any(), any(), any(), any(), any(), any()) } answers {
            rays++
            if (wall && !(edge && rays == 2)) RayTraceResult(Vector(1, 65, 3)) else null
        }
    }
    fun newPlayer(): Player {
        val viewer = mockk<Player>()
        every { viewer.world } returns world
        every { viewer.uniqueId } returns UUID.randomUUID()
        every { viewer.entityId } returns 12
        every { viewer.passengers } returns emptyList()
        every { viewer.x } answers { x }
        every { viewer.y } returns 64.0
        every { viewer.z } returns 1.0
        every { viewer.isChunkSent(any<Long>()) } answers { sent }
        every { viewer.eyeLocation } answers { Location(world, x, 65.62, 1.0, yaw, 0f) }
        return viewer
    }
    val player = newPlayer()
}
