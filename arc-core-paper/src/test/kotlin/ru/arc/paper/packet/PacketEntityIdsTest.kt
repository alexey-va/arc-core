package ru.arc.paper.packet

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bukkit.World

class PacketEntityIdsTest : FreeSpec({
    "a world-aware allocator receives the requested world" {
        val world = mockk<World>()
        val api = WorldAllocator { allocatedWorld ->
            (allocatedWorld === world) shouldBe true
            37
        }
        val allocate = resolvePacketEntityIdAllocator(WorldAllocator::class.java)
        (allocate.invokeExact(api, world) as Int) shouldBe 37
    }

    "a legacy allocator uses its existing global sequence" {
        var id = 21
        val api = LegacyAllocator { ++id }
        val allocate = resolvePacketEntityIdAllocator(LegacyAllocator::class.java)
        (allocate.invokeExact(api, mockk<World>()) as Int) shouldBe 22
        (allocate.invokeExact(api, mockk<World>()) as Int) shouldBe 23
    }
}) {
    fun interface WorldAllocator { fun nextEntityId(world: World): Int }
    fun interface LegacyAllocator { fun nextEntityId(): Int }
}
