package ru.arc.paper.display

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.util.Vector
import ru.arc.paper.scene.PaperSpatialSpace
import java.util.UUID
import kotlin.math.hypot

/** Per-recipient presentation only. Never use as an interaction or permission check. */
enum class VisualDetail { HIDDEN, STATIC, REDUCED, FULL }

/**
 * Main-thread visibility for one cosmetic anchor. Share between its displays and particles,
 * not between unrelated scenes. The small bounded cache holds no Player, World or chunk handles.
 * Distances are inclusive from the viewer's feet to the anchor, optionally measured in XZ.
 * Camera and line of sight always use the eyes in 3D. A sphere affects culling, never range.
 * A clear centre or edge is enough. Never trace through unknown or unsent chunks.
 */
class PaperVisualAudience @JvmOverloads constructor(
    fullDistance: Double,
    animatedDistance: Double,
    visibleDistance: Double,
    val reducedPeriodTicks: Int = 4,
    private val horizontalDistance: Boolean = false,
) {
    init {
        require(fullDistance in 0.0..animatedDistance && animatedDistance <= visibleDistance &&
            visibleDistance.isFinite() && visibleDistance > 0.0)
        require(reducedPeriodTicks in 2..59)
    }
    private val fullSquared = fullDistance * fullDistance
    private val animatedSquared = animatedDistance * animatedDistance
    private val visibleSquared = visibleDistance * visibleDistance
    private val space = PaperSpatialSpace()
    private class Sight {
        var world: UUID? = null
        var tick = 0
        var eye = Vector()
        var target = Vector()
        var radius = 0.0
        var clear = false
        var rear = false
    }
    private val sight = object : LinkedHashMap<UUID, Sight>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, Sight>?) = size > 256
    }

    /** Cheap distance-only classification for preflight; [detail] is the final visibility check. */
    fun atOffset(dx: Double, dy: Double, dz: Double): VisualDetail {
        val squared = dx * dx + dz * dz + if (horizontalDistance) 0.0 else dy * dy
        return when {
            squared <= fullSquared -> VisualDetail.FULL
            squared <= animatedSquared -> VisualDetail.REDUCED
            squared <= visibleSquared -> VisualDetail.STATIC
            else -> VisualDetail.HIDDEN
        }
    }

    @JvmOverloads
    fun detail(player: Player, center: Location, radius: Double = 0.0): VisualDetail =
        classify(player, center, radius, true)

    /** For a short-lived burst at a new position. Call once per burst, never once per particle. */
    @JvmOverloads
    fun transientDetail(player: Player, center: Location, radius: Double = 0.0): VisualDetail =
        classify(player, center, radius, false)

    private fun classify(player: Player, center: Location, radius: Double, cache: Boolean): VisualDetail {
        check(Bukkit.isPrimaryThread())
        require(radius.isFinite() && radius >= 0.0)
        val world = player.world
        if (!center.isWorldLoaded || center.world?.uid != world.uid) return VisualDetail.HIDDEN
        val tier = atOffset(center.x - player.x, center.y - player.y, center.z - player.z)
        if (tier == VisualDetail.HIDDEN) return tier
        val eye = player.eyeLocation
        val facing = eye.direction
        val view = PacketDisplayView(eye.x, eye.y, eye.z, facing.x, facing.y, facing.z)
        if (!cache) {
            if (view.behind(center.x, center.y, center.z, radius, false)) return VisualDetail.HIDDEN
            return if (canSee(player, eye.toVector(), center.toVector(), radius)) tier else VisualDetail.HIDDEN
        }
        val last = sight.getOrPut(player.uniqueId, ::Sight)
        last.rear = view.behind(center.x, center.y, center.z, radius, last.world == world.uid && last.rear)
        if (last.rear) return VisualDetail.HIDDEN
        val tick = Bukkit.getCurrentTick()
        val from = eye.toVector()
        val target = center.toVector()
        if (last.world != world.uid || tick - last.tick !in 0..5 || last.radius != radius ||
            last.eye.distanceSquared(from) >= 0.5625 || last.target.distanceSquared(target) >= 0.5625) {
            last.clear = canSee(player, from, target, radius)
            last.world = world.uid
            last.eye = from
            last.target = target
            last.tick = tick
            last.radius = radius
        }
        return if (last.clear) tier else VisualDetail.HIDDEN
    }

    /** For non-persistent effects, skip obsolete emissions; gameplay clocks advance independently. */
    fun updateDue(detail: VisualDetail, tick: Long): Boolean =
        detail == VisualDetail.FULL || (detail == VisualDetail.REDUCED && tick % reducedPeriodTicks == 0L)

    private fun canSee(player: Player, from: Vector, target: Vector, radius: Double): Boolean {
        fun clear(to: Vector): Boolean = space.rayClear(player, from, to, 0.03) { it.type.isOccluding }
        if (target.distanceSquared(from) < 0.0001 || clear(target)) return true
        if (radius < 0.1) return false
        // Axis-aligned height and the two horizontal silhouette edges. Never scale the
        // number of probes with the number of items, particles or constituent blocks.
        val dx = target.x - from.x
        val dz = target.z - from.z
        val horizontal = hypot(dx, dz)
        val sideX = if (horizontal < 0.001) radius else dz * radius / horizontal
        val sideZ = if (horizontal < 0.001) 0.0 else -dx * radius / horizontal
        return clear(target.clone().add(Vector(0.0, radius, 0.0))) ||
            clear(target.clone().add(Vector(sideX, 0.0, sideZ))) ||
            clear(target.clone().subtract(Vector(sideX, 0.0, sideZ))) ||
            clear(target.clone().subtract(Vector(0.0, radius, 0.0)))
    }
}
