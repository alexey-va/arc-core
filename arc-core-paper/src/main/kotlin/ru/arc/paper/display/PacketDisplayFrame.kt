package ru.arc.paper.display

import com.github.retrooper.packetevents.protocol.item.ItemStack
import net.kyori.adventure.text.Component
import ru.arc.paper.npc.PacketNpcLease
import java.util.UUID
import kotlin.math.floor

/** Values captured on the server thread; no Bukkit object may reach the connection queue. */
internal data class PacketDisplayFrame(
    val entityId: Int,
    val uuid: UUID,
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float,
    val pitch: Float,
    val metadata: PacketDisplayMetadata,
    val worldId: UUID = UUID(0L, 0L),
    /** Native player entity ID when this client-only display is mounted. */
    val attachmentVehicleId: Int? = null,
    /** Packet-carrier spawn generation, revalidated on the destination connection event loop. */
    val attachmentLease: PacketNpcLease? = null,
    /** Opts into cosmetic AFK/rear-view pauses; never changes privacy or packet admission budgets. */
    val pauseWhenNotObserved: Boolean = true,
    val sampling: DisplaySampling? = null,
    /** Survives coalescing a scale-zero hide with an immediate reappearance. */
    val poseEpoch: Long = 0,
    /** Identity only. Never retain a handle or a server-thread group on the connection. */
    val poseKey: DisplayPoseKey? = null,
) {
    val chunkKey: Long get() = (floor(x).toInt().shr(4).toLong() and 0xffffffffL) or
        (floor(z).toInt().shr(4).toLong() shl 32)
}

internal class DisplayPoseKey

/** Only pose fields may be held. The acknowledged frame owns the clock, even after a deferred write. */
internal data class DisplaySampling(val period: Int, val tick: Int) {
    fun pose(desired: PacketDisplayFrame, old: PacketDisplayFrame?): PacketDisplayFrame {
        if (old == null) return desired
        if (desired.poseEpoch != old.poseEpoch || desired.metadata.content != old.metadata.content)
            return desired.copy(metadata = desired.metadata.copy(
                interpolationDelay = 0, interpolationDuration = 0, teleportDuration = 0))
        val prior = old.sampling ?: return desired
        if (prior.period != period || (period > 0 && tick - prior.tick !in 0 until period) ||
            old.attachmentVehicleId != desired.attachmentVehicleId || old.worldId != desired.worldId) return desired
        return desired.copy(
            x = old.x, y = old.y, z = old.z, yaw = old.yaw, pitch = old.pitch,
            metadata = desired.metadata.copy(transform = old.metadata.transform), sampling = prior,
        )
    }
}

internal data class DisplayVector(val x: Float, val y: Float, val z: Float) {
    val isZero get() = x == 0f && y == 0f && z == 0f
}
internal data class DisplayRotation(val x: Float, val y: Float, val z: Float, val w: Float)
internal data class DisplayTransform(
    val translation: DisplayVector = DisplayVector(0f, 0f, 0f),
    val scale: DisplayVector = DisplayVector(1f, 1f, 1f),
    val leftRotation: DisplayRotation = DisplayRotation(0f, 0f, 0f, 1f),
    val rightRotation: DisplayRotation = DisplayRotation(0f, 0f, 0f, 1f),
)

internal data class PacketDisplayMetadata(
    val content: PacketDisplayContent,
    val transform: DisplayTransform = DisplayTransform(),
    val interpolationDelay: Int = 0,
    val interpolationDuration: Int = 0,
    val teleportDuration: Int = 0,
    val billboard: Byte = 0,
    val brightness: Int = -1,
    val viewRange: Float = 1f,
    val shadowRadius: Float = 0f,
    val shadowStrength: Float = 1f,
    val displayWidth: Float = 0f,
    val displayHeight: Float = 0f,
    val glowRgb: Int = -1,
    val glowing: Boolean = false,
)

internal sealed interface PacketDisplayContent {
    data class Block(val stateId: Int) : PacketDisplayContent
    // The item is copied on capture and treated as read-only thereafter. The encoder copies it for each send.
    data class Item(val item: ItemStack, val transform: Byte) : PacketDisplayContent
    data class Text(
        val text: Component,
        val lineWidth: Int = 200,
        val backgroundColor: Int = 0x40000000,
        val textOpacity: Byte = -1,
        val flags: Byte = 0,
    ) : PacketDisplayContent
}
