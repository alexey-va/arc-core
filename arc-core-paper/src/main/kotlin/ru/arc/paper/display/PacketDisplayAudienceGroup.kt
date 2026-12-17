package ru.arc.paper.display

import org.bukkit.Location
import org.bukkit.entity.Player

/**
 * An additional visibility gate shared by a scene's handles, owned by one [PaperPacketDisplays].
 * The predicate runs on the server thread, at most once per eligible viewer per owner refresh.
 * Explicit privacy, world, range and received-chunk checks still apply before this gate.
 * Closing releases the predicate and permanently hides attached handles until they are removed
 * or assigned a different group. It never changes their explicit show/hide audience.
 */
class PacketDisplayAudienceGroup internal constructor(
    internal val owner: PaperPacketDisplays,
    private var predicate: ((Player) -> Boolean)?,
    private val audience: PaperVisualAudience? = null,
    private val center: Location? = null,
    private val radius: Double = 0.0,
    private val restingTransform: DisplayTransform? = null,
) : AutoCloseable {
    val isClosed: Boolean get() = predicate == null || owner.closed

    internal fun allows(player: Player): Boolean = detail(player) != VisualDetail.HIDDEN

    internal fun detail(player: Player): VisualDetail {
        if (owner.closed || predicate?.invoke(player) != true) return VisualDetail.HIDDEN
        return audience?.detail(player, checkNotNull(center), radius) ?: VisualDetail.FULL
    }

    internal fun sample(frame: PacketDisplayFrame, detail: VisualDetail, tick: Int): PacketDisplayFrame {
        if (detail == VisualDetail.FULL || frame.metadata.transform.scale.isZero) return frame
        val period = if (detail == VisualDetail.STATIC) 0 else checkNotNull(audience).reducedPeriodTicks
        val meta = frame.metadata
        return frame.copy(
            metadata = meta.copy(
                transform = if (period == 0) restingTransform ?: meta.transform else meta.transform,
                interpolationDelay = 0,
                interpolationDuration = period,
                teleportDuration = period,
            ),
            sampling = DisplaySampling(period, tick),
        )
    }

    override fun close() {
        owner.checkThread()
        if (predicate != null) owner.visibilityChanged()
        predicate = null
        owner.remove(this)
    }
}
