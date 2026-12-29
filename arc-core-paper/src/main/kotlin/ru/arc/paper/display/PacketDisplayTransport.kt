package ru.arc.paper.display

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketListenerPriority
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.event.UserDisconnectEvent
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.entity.data.EntityData
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes
import com.github.retrooper.packetevents.protocol.entity.type.EntityType
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.item.ItemStack as PacketItemStack
import com.github.retrooper.packetevents.util.Quaternion4f
import com.github.retrooper.packetevents.util.Vector3d
import com.github.retrooper.packetevents.util.Vector3f
import io.github.retrooper.packetevents.util.SpigotConversionUtil
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import ru.arc.paper.api.ArcDisplayPassengerOwner
import ru.arc.paper.api.ArcDisplayPassengerService
import ru.arc.paper.api.VisualPacketAdmission
import ru.arc.paper.packet.PaperVisualPackets
import ru.arc.paper.packet.nextPacketEntityId
import java.lang.ref.WeakReference
import java.util.Optional
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Server-thread port for the client-only display packet transport.
 *
 * Captures Bukkit values on the server thread and queues only immutable frame
 * snapshots to Netty. The returned attachment never retains the Player and its
 * channel is weakly referenced. One attachment keeps a bounded latest frame and
 * one queued event-loop drain; replay requests and pending snap boundaries are
 * merged while that drain is pending.
 */
internal interface PacketDisplayTransport : AutoCloseable {
    fun blockStateId(block: BlockData): Int
    fun itemSnapshot(item: ItemStack): PacketItemStack
    fun nextEntityId(world: World): Int
    fun connection(player: Player): PacketDisplayConnection?
    fun forget(player: Player)
}

internal interface PacketDisplayConnection {
    val identity: Any
    /** After prior admission completes, no submitted displays, links or deferred cleanup remain. */
    val isDrained: Boolean get() = false

    /** A mounted frame requires its ID in the carrier's [desiredPassengers] list. Omitted links retire the display. */
    fun submit(
        desired: List<PacketDisplayFrame>,
        resetChunks: Set<Long> = emptySet(),
        resetAll: Boolean = false,
        desiredPassengers: Map<Int, List<Int>> = emptyMap(),
        nativePassengerSnapshots: Map<Int, List<Int>> = emptyMap(),
        liveVehicleIds: Set<Int>? = null,
    )

    /** Detached snapshots only. Production prepares them on the existing connection event loop. */
    fun submitAsync(
        desired: List<PacketDisplayFrame>, resetChunks: Set<Long> = emptySet(), resetAll: Boolean = false,
        desiredPassengers: Map<Int, List<Int>> = emptyMap(), nativePassengerSnapshots: Map<Int, List<Int>> = emptyMap(),
        liveVehicleIds: Set<Int>? = null,
    ): CompletableFuture<Void> {
        submit(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds)
        return CompletableFuture.completedFuture(null)
    }

    /** Camera-dependent cosmetic work stays on Netty; existing audience and cleanup semantics are unchanged. */
    fun submitViewAsync(
        desired: List<PacketDisplayFrame>, view: PacketDisplayView?,
        resetChunks: Set<Long> = emptySet(), resetAll: Boolean = false,
        desiredPassengers: Map<Int, List<Int>> = emptyMap(), nativePassengerSnapshots: Map<Int, List<Int>> = emptyMap(),
        liveVehicleIds: Set<Int>? = null,
    ): CompletableFuture<Void> = submitAsync(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds)

    fun closeAsync(): CompletableFuture<Void> {
        submit(emptyList())
        return CompletableFuture.completedFuture(null)
    }

}

/** Narrow seam used by deterministic tests; production delegates to PacketEvents/Netty. */
internal interface PacketDisplayChannelBackend {
    fun isOpen(channel: Any): Boolean
    fun enqueue(channel: Any, task: () -> Unit)
    fun retry(channel: Any, task: () -> Unit)
    fun tryWrite(channel: Any, packets: List<PacketWrapper<*>>, cleanup: Boolean): Boolean
    fun flush(channel: Any)
}

internal class PacketEventsChannelBackend(plugin: Plugin, source: String) : PacketDisplayChannelBackend {
    private val packets = PaperVisualPackets(plugin, source)
    override fun isOpen(channel: Any): Boolean = ChannelHelper.isOpen(channel)

    override fun enqueue(channel: Any, task: () -> Unit) {
        ChannelHelper.runInEventLoop(channel, Runnable(task))
    }

    override fun retry(channel: Any, task: () -> Unit) = PaperVisualPackets.retry(channel, task)

    override fun tryWrite(channel: Any, packets: List<PacketWrapper<*>>, cleanup: Boolean): Boolean =
        this.packets.write(channel, packets, cleanup) == VisualPacketAdmission.ALLOWED

    override fun flush(channel: Any) {
        ChannelHelper.flush(channel)
    }
}

internal class PacketEventsDisplayTransport(
    private val logger: Logger,
    private val backend: PacketDisplayChannelBackend,
    private val passengers: ArcDisplayPassengerService = SharedDisplayPassengers(),
) : PacketDisplayTransport {
    constructor(plugin: Plugin, source: String) : this(
        plugin.logger, PacketEventsChannelBackend(plugin, source),
        requireNotNull(plugin.server.servicesManager.load(ArcDisplayPassengerService::class.java)) {
            "ArcCore display passenger service is unavailable; enable the matching host before display owners"
        },
    )
    /* Weak keys and weak channel snapshots avoid retaining disconnected players. */
    private var attachments = WeakHashMap<Player, PacketDisplayAttachment>()
    private val passengerLock = Any()
    private var passengerStates = mutableMapOf<UUID, WeakReference<PacketDisplayPassengerState>>()
    private val listenerLock = Any()
    private var listenerApi: PacketEventsAPI<*>? = null
    private var closed = false
    private val passengerListener = object : PacketListenerAbstract(PacketListenerPriority.MONITOR) {
        override fun onPacketSend(event: PacketSendEvent) {
            if (event.isCancelled) return
            val viewerId = event.user.uuid ?: return
            val state = synchronized(passengerLock) { passengerStates[viewerId]?.get() } ?: return
            when (event.packetType) {
                PacketType.Play.Server.SET_PASSENGERS -> {
                    val packet = WrapperPlayServerSetPassengers(event)
                    if (state.isOwnPassengerWrite(packet.entityId)) return
                    val original = packet.passengers
                    val merged = state.observeNative(packet.entityId, original)
                    if (!original.contentEquals(merged)) {
                        packet.passengers = merged
                        event.markForReEncode(true)
                    }
                }
                PacketType.Play.Server.DESTROY_ENTITIES -> {
                    state.forgetVehicles(WrapperPlayServerDestroyEntities(event).entityIds)
                }
            }
        }

        override fun onUserDisconnect(event: UserDisconnectEvent) {
            event.user.uuid?.let { viewerId ->
                synchronized(passengerLock) { passengerStates.remove(viewerId)?.get() }?.closeConnection()
            }
        }
    }

    override fun blockStateId(block: BlockData): Int =
        SpigotConversionUtil.fromBukkitBlockData(block).globalId

    override fun itemSnapshot(item: ItemStack): PacketItemStack =
        SpigotConversionUtil.fromBukkitItemStack(item).copy()

    override fun nextEntityId(world: World): Int = nextPacketEntityId(world)

    override fun connection(player: Player): PacketDisplayConnection? {
        val api = PacketEvents.getAPI() ?: return null
        val channel = runCatching { api.playerManager.getChannel(player) }.getOrNull()
            ?: return null
        if (!backend.isOpen(channel)) return null
        if (!registerPassengerListener(api)) return null

        synchronized(attachments) {
            val current = attachments[player]
            if (current != null && current.isUsableFor(channel)) return current
            if (current?.deferReplacementUntilCleanup(channel) == true) return null
            val passengerState = PacketDisplayPassengerState(passengers.open(channel))
            synchronized(passengerLock) { passengerStates[player.uniqueId] = WeakReference(passengerState) }
            val replacement = PacketDisplayAttachment(channel, logger, backend, passengerState)
            attachments[player] = replacement
            return replacement
        }
    }

    override fun forget(player: Player) {
        synchronized(attachments) { attachments.remove(player)?.abandonPassengerState() }
        synchronized(passengerLock) { passengerStates.remove(player.uniqueId) }
    }

    override fun close() {
        /* Queued attachment drains keep their own weak channel and cleanup IDs. */
        attachments = WeakHashMap()
        synchronized(passengerLock) { passengerStates = mutableMapOf() }
        val registeredApi = synchronized(listenerLock) {
            if (closed) return
            closed = true
            listenerApi.also { listenerApi = null }
        }
        registeredApi?.eventManager?.unregisterListener(passengerListener)
    }

    /** Install only after PacketEvents can provide a usable viewer channel. */
    private fun registerPassengerListener(api: PacketEventsAPI<*>): Boolean = synchronized(listenerLock) {
        if (closed) return@synchronized false
        val currentApi = listenerApi
        if (currentApi !== api) {
            currentApi?.eventManager?.unregisterListener(passengerListener)
            api.eventManager.registerListener(passengerListener)
            listenerApi = api
        }
        true
    }
}

/** Queue-local facade over the host's connection-wide owner accounting. */
internal class PacketDisplayPassengerState(
    private val owner: ArcDisplayPassengerOwner = SharedDisplayPassengers().open(Any()),
) : ArcDisplayPassengerOwner by owner {
    fun nativePassengers(vehicleId: Int): List<Int> = owner.nativePassengers(vehicleId, emptyList())
}

/**
 * One channel attachment. This class is internal to keep the pure queue seam
 * testable without Bukkit or a live PacketEvents channel.
 * A pending zero-duration transform edge survives replacement by a newer frame
 * only while that same entity ID, UUID, and display-content kind remain present.
 * The latest frame is sent with the edge; its effective metadata becomes the
 * next submitted baseline so a later normal-duration frame restores animation.
 */
internal class PacketDisplayAttachment internal constructor(
    channel: Any,
    private val logger: Logger,
    private val backend: PacketDisplayChannelBackend,
    private val passengerState: PacketDisplayPassengerState = PacketDisplayPassengerState(),
) : PacketDisplayConnection {
    private val channelRef = WeakReference(channel)
    private val lock = Any()
    private val attachmentIdentity = Any()
    @Volatile private var valid = true
    @Volatile private var clean = true
    private val closing = AtomicBoolean()
    private val closed = CompletableFuture<Void>()
    private var scheduled = false
    private var pending: Pending? = null
    private var submitted: Map<Int, PacketDisplayFrame> = emptyMap()
    @Volatile private var submittedPassengers: Map<Int, List<Int>> = emptyMap()
    private var inFlightFrames: Map<Int, PacketDisplayFrame>? = null
    // Guarded by lock. Snapshot before writing to the channel so partial batches retain their exact order.
    private val cleanupIds = LinkedHashSet<Int>()
    private var failureLogged = false
    private var resumeEntityId: Int? = null
    private val suspended = mutableSetOf<Int>()
    private var submittedView: PacketDisplayView? = null

    override val identity: Any get() = attachmentIdentity
    override val isDrained: Boolean get() = clean

    internal fun isUsableFor(channel: Any): Boolean = valid && !closing.get() && channelRef.get() === channel

    internal fun abandonPassengerState() {
        val channel = channelRef.get() ?: return
        try { backend.enqueue(channel) { passengerState.closeConnection() } }
        catch (failure: Throwable) { closed.completeExceptionally(failure) }
    }

    /** Keep same-channel listener state alive until an invalid queue has removed all admitted IDs. */
    internal fun deferReplacementUntilCleanup(channel: Any): Boolean {
        if (channelRef.get() !== channel) { abandonPassengerState(); return false }
        if (clean) return false
        closeAsync()
        return true
    }

    override fun submitAsync(
        desired: List<PacketDisplayFrame>, resetChunks: Set<Long>, resetAll: Boolean,
        desiredPassengers: Map<Int, List<Int>>, nativePassengerSnapshots: Map<Int, List<Int>>, liveVehicleIds: Set<Int>?,
    ): CompletableFuture<Void> = submitViewAsync(desired, null, resetChunks, resetAll,
        desiredPassengers, nativePassengerSnapshots, liveVehicleIds)

    override fun submitViewAsync(
        desired: List<PacketDisplayFrame>, view: PacketDisplayView?, resetChunks: Set<Long>, resetAll: Boolean,
        desiredPassengers: Map<Int, List<Int>>, nativePassengerSnapshots: Map<Int, List<Int>>, liveVehicleIds: Set<Int>?,
    ): CompletableFuture<Void> {
        if (closing.get()) return CompletableFuture.failedFuture(CancellationException("Packet display connection is closing"))
        return enqueue {
            prepareSubmission(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds, view)
            completeCloseIfDrained()
        }
    }

    /** Accepted captures precede this terminal message in the same Netty FIFO. */
    override fun closeAsync(): CompletableFuture<Void> {
        if (closing.compareAndSet(false, true)) {
            enqueue {
                submit(emptyList())
                completeCloseIfDrained()
            }.whenComplete { _, failure -> if (failure != null) closed.completeExceptionally(failure) }
        }
        return closed.copy()
    }

    private fun enqueue(action: () -> Unit): CompletableFuture<Void> {
        val result = CompletableFuture<Void>()
        val channel = channelRef.get()
        if (channel == null || !backend.isOpen(channel)) {
            result.completeExceptionally(CancellationException("Packet display channel is closed"))
            return result
        }
        try {
            backend.enqueue(channel) {
                try { action(); result.complete(null) }
                catch (failure: Throwable) { result.completeExceptionally(failure) }
            }
        } catch (failure: Throwable) { result.completeExceptionally(failure) }
        return result
    }

    // Called only by the event-loop owner. No Main caller waits on the frame/codec monitor.
    private fun completeCloseIfDrained() {
        val empty = synchronized(lock) {
            pending == null && !scheduled && inFlightFrames == null && submitted.isEmpty() &&
                submittedPassengers.isEmpty() && cleanupIds.isEmpty()
        }
        clean = empty
        if (closing.get() && empty) {
            passengerState.close()
            closed.complete(null)
        }
    }

    override fun submit(
        desired: List<PacketDisplayFrame>,
        resetChunks: Set<Long>,
        resetAll: Boolean,
        desiredPassengers: Map<Int, List<Int>>,
        nativePassengerSnapshots: Map<Int, List<Int>>,
        liveVehicleIds: Set<Int>?,
    ) = prepareSubmission(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds, null)

    private fun prepareSubmission(
        desired: List<PacketDisplayFrame>, resetChunks: Set<Long>, resetAll: Boolean,
        desiredPassengers: Map<Int, List<Int>>, nativePassengerSnapshots: Map<Int, List<Int>>, liveVehicleIds: Set<Int>?,
        view: PacketDisplayView?,
    ) {
        clean = false
        val resetSnapshot = resetChunks.toSet()
        val passengerSnapshot = desiredPassengers.mapValues { (_, ids) -> ids.distinct().sorted() }.filterValues { it.isNotEmpty() }
        val nativeSnapshot = nativePassengerSnapshots.mapValues { (_, ids) -> ids.distinct() }
        nativeSnapshot.forEach { (vehicleId, ids) -> passengerState.seedNative(vehicleId, ids) }
        val liveSnapshot = liveVehicleIds?.toSet()
        val invalidatedSnapshot = passengerState.invalidatedVehicles()
        var schedule = false
        synchronized(lock) {
            val previous = pending
            val frames = captureFrames(desired)
            val snapTargets = frames.mapNotNull { (id, current) ->
                val prior = previous?.frames?.let { queued ->
                    if (id in queued) queued[id] else inFlightFrames?.get(id) ?: submitted[id]
                } ?: inFlightFrames?.get(id) ?: submitted[id]
                if (prior != null && sameGeneration(prior, current) &&
                    current.metadata.interpolationDuration == 0 && visualStateChanged(prior, current)
                ) generation(current) else null
            }.toSet()
            val next = Pending(
                frames, resetSnapshot, resetAll, snapTargets, passengerSnapshot, nativeSnapshot, liveSnapshot,
                invalidatedSnapshot, view,
            ).bounded()
            if (valid && !scheduled && previous == null && next.resetChunks.isEmpty() && !next.resetAll &&
                next.resyncVehicles.isEmpty() && submitted == next.frames && submittedPassengers == next.desiredPassengers &&
                submittedView == next.view
            ) {
                return
            }
            if (scheduled && previous != null && previous.frames == next.frames &&
                previous.desiredPassengers == next.desiredPassengers && previous.view == next.view &&
                next.resyncVehicles.all(previous.resyncVehicles::contains) &&
                next.resetChunks.all { it in previous.resetChunks } && (!next.resetAll || previous.resetAll)
            ) {
                return
            }
            pending = if (previous == null) next else previous.merge(next)
            if (!scheduled) {
                scheduled = true
                schedule = true
            }
        }
        if (!schedule) return
        val channel = channelRef.get()
        if (channel == null) {
            val failure = CancellationException("Packet display channel was collected")
            invalidate(cause = failure)
            if (closing.get()) closed.completeExceptionally(failure)
            synchronized(lock) { scheduled = false }
            return
        }
        try {
            backend.enqueue(channel) { drain() }
        } catch (failure: Throwable) {
            invalidate(cause = failure)
            if (closing.get()) closed.completeExceptionally(failure)
            synchronized(lock) { scheduled = false }
        }
    }

    private fun drain() {
        try { drainFrames() } finally { completeCloseIfDrained() }
    }

    private fun drainFrames() {
        while (true) {
            val batch = synchronized(lock) {
                val value = pending ?: run {
                    scheduled = false
                    return
                }
                pending = null
                val previous = submitted
                val desired = if (value.snapTargets.isEmpty()) value.frames else value.frames.mapValues { (_, frame) ->
                    val old = previous[frame.entityId]
                    if (generation(frame) in value.snapTargets && old != null &&
                        sameGeneration(old, frame) && frame.metadata.interpolationDuration != 0 &&
                        visualStateChanged(old, frame)
                    ) {
                        frame.copy(metadata = frame.metadata.copy(interpolationDuration = 0))
                    } else {
                        frame
                    }
                }
                inFlightFrames = desired
                DeliveryBatch(value, previous, desired)
            }
            val deferred = try {
                process(batch)
            } catch (failure: Throwable) {
                invalidate(cause = failure)
                if (closing.get()) closed.completeExceptionally(failure)
                null
            } finally {
                synchronized(lock) { inFlightFrames = null }
            }
            if (deferred != null) {
                synchronized(lock) {
                    pending = pending?.let(deferred::merge) ?: deferred
                }
                val channel = channelRef.get()
                try {
                    if (channel != null) {
                        backend.retry(channel) { drain() }
                        return
                    }
                    invalidate(cause = IllegalStateException("display channel was collected"))
                } catch (failure: Throwable) {
                    invalidate(cause = failure)
                }
                synchronized(lock) { scheduled = false }
                return
            }
            synchronized(lock) {
                if (pending == null) {
                    if (closing.get() && !closed.isDone && (!submitted.isEmpty() || !cleanupIds.isEmpty() || !submittedPassengers.isEmpty())) {
                        pending = Pending(emptyMap(), emptySet(), false)
                    } else {
                        scheduled = false
                        return
                    }
                }
            }
        }
    }

    private fun observedFrame(desired: PacketDisplayFrame, old: PacketDisplayFrame?, view: PacketDisplayView?): PacketDisplayFrame? {
        val id = desired.entityId
        val wasSuspended = id in suspended
        // AFK pauses cosmetics, including initial spawns. Lifecycle removals above and
        // attachment relation changes still reconcile so paused state cannot retain links.
        if (desired.pauseWhenNotObserved && view?.afk == true &&
            (old == null || old.attachmentVehicleId == desired.attachmentVehicleId)) {
            if (old != null) suspended.add(id)
            return null
        }
        // Retain the client's last admitted pose. If either pose intersects the view, send the
        // change so a moving object cannot leave a stale visible copy at its previous position.
        if (desired.pauseWhenNotObserved && old != null &&
            view?.let { it.behind(old, wasSuspended) && it.behind(desired, wasSuspended) } == true) {
            suspended.add(id)
            return null
        }
        return if (wasSuspended) desired.copy(metadata = desired.metadata.copy(
            interpolationDelay = 0, interpolationDuration = 0, teleportDuration = 0))
            else desired.sampling?.pose(desired, old) ?: desired
    }

    private fun posePackets(old: PacketDisplayFrame?, current: PacketDisplayFrame): List<PacketWrapper<*>> =
        if (old == null) {
            listOf(spawnPacket(current), metadataPacket(current, metadataFor(current)))
        } else {
            buildList {
                val values = metadataDelta(old, current)
                if (values.isNotEmpty()) add(metadataPacket(current, values))
                if (positionChanged(old, current)) add(teleportPacket(current))
            }
        }

    private enum class PoseWrite { NO_FLUSH, NEEDS_FLUSH, DEFERRED }

    private fun bundle(packets: List<PacketWrapper<*>>): List<PacketWrapper<*>> = buildList(packets.size + 2) {
        add(WrapperPlayServerBundle())
        addAll(packets)
        add(WrapperPlayServerBundle())
    }

    /** One admission and one vanilla bundle keep a hand and a held prop together across network
     * reads. The client can still process immediate privacy removals before any deferred pose. */
    private fun writePose(
        channel: Any, parts: List<PacketDisplayFrame>, work: Pending,
        acknowledged: MutableMap<Int, PacketDisplayFrame>,
    ): PoseWrite {
        // A newly detached part may still be riding its old carrier on this connection.
        // Preserve the link until the whole new pose is admitted, even across a retry.
        var detach: MutableMap<Int, List<Int>>? = null
        val visible = parts.mapNotNull { part ->
            val old = acknowledged[part.entityId]
            val vehicle = old?.attachmentVehicleId
            if (vehicle == null) observedFrame(part, old, work.view) else {
                val updates = detach ?: linkedMapOf<Int, List<Int>>().also { detach = it }
                updates[vehicle] = (updates[vehicle] ?: submittedPassengers[vehicle].orEmpty()) - part.entityId
                part
            }
        }
        val updates = visible.mapNotNull { frame ->
            posePackets(acknowledged[frame.entityId], frame).takeIf { it.isNotEmpty() }
        }
        val links = detach
        if (updates.isNotEmpty() || links != null) {
            // On a thrown write retain all possible IDs for cleanup. A budget rejection wrote none.
            synchronized(lock) { visible.forEach { cleanupIds.add(it.entityId) } }
            val admitted = if (links == null) {
                backend.tryWrite(channel, updates.singleOrNull() ?: bundle(updates.flatten()), false)
            } else {
                writePassengerSets(channel, links, work.nativePassengerSnapshots, cleanup = false,
                    posePackets = updates.flatten(), detachVehicles = links.keys, grouped = true)
            }
            if (!admitted) {
                synchronized(lock) { visible.forEach { cleanupIds.remove(it.entityId) } }
                return PoseWrite.DEFERRED
            }
        }
        for (frame in visible) {
            acknowledged[frame.entityId] = frame
            suspended.remove(frame.entityId)
        }
        // writePassengerSets flushes its transaction while updating the passenger baseline.
        return if (updates.isEmpty() || links != null) PoseWrite.NO_FLUSH else PoseWrite.NEEDS_FLUSH
    }

    /** Returns the coalescible remainder; a denied transaction never advances its baseline. */
    private fun process(batch: DeliveryBatch): Pending? {
        val channel = channelRef.get()
        if (channel == null || !backend.isOpen(channel)) {
            invalidate(additionalCleanupIds = batch.previous.keys)
            if (closing.get()) closed.completeExceptionally(CancellationException("Packet display channel closed before cleanup"))
            return null
        }
        val desiredFrames = if (batch.desired.values.all { it.attachmentLease == null && it.attachmentVehicleId == null }) {
            batch.desired
        } else batch.desired.filterValues { frame ->
            val vehicle = frame.attachmentVehicleId
            // prepareSubmission sorts each list. Reject incomplete relations before computing
            // removals and handoffs, including when a previously admitted child loses its link.
            frame.attachmentLease?.isActive(channel) != false &&
                (vehicle == null || batch.pending.desiredPassengers[vehicle].orEmpty().binarySearch(frame.entityId) >= 0)
        }
        val work = batch.pending.copy(desiredPassengers = batch.pending.desiredPassengers.mapValues { (vehicle, ids) ->
            ids.filter { desiredFrames[it]?.attachmentVehicleId == vehicle }
        }.filterValues { it.isNotEmpty() })
        if (!synchronized(lock) { valid }) {
            synchronized(lock) { cleanupIds.addAll(batch.previous.keys) }
            return if (cleanup(channel)) null else work.copy(frames = emptyMap(), desiredPassengers = emptyMap())
        }

        val acknowledged = batch.previous.toMutableMap()
        // A removed carrier ejects its children on the client. A replacement with the same
        // network ID must not leave the old, unmounted display visible while admission waits.
        // A previous slice may already have restored another carrier in this batch.
        val invalidated = if (work.resyncVehicles.isEmpty()) emptySet()
            else work.resyncVehicles.intersect(passengerState.invalidatedVehicles())
        invalidated.forEach { vehicleId -> submittedPassengers = submittedPassengers - vehicleId }
        // A mob or Citizens carrier drops out of this owner's capture as soon as its last
        // display detaches. Only a client reset or an observed destroy invalidates the link.
        if (work.resetAll && work.liveVehicleIds != null) {
            val departed = submittedPassengers.keys.filter { it !in work.liveVehicleIds }
            departed.forEach { vehicleId -> setSubmittedPassengers(vehicleId, emptyList()) }
        }
        val destroys = synchronized(lock) { LinkedHashSet(cleanupIds) }
        batch.previous.forEach { (id, old) ->
            val current = desiredFrames[id]
            val reset = work.resetAll || (old.attachmentVehicleId != null && old.attachmentVehicleId in invalidated) ||
                old.chunkKey in work.resetChunks || (current != null && current.chunkKey in work.resetChunks)
            val replaced = current == null || !sameGeneration(old, current)
            if (replaced || reset) destroys += id
        }
        val handoffFrames = desiredFrames.values.filter { current ->
            val old = batch.previous[current.entityId]
            old != null && current.entityId !in destroys && sameGeneration(old, current) &&
                old.attachmentVehicleId != current.attachmentVehicleId
        }
        val handoffIds = handoffFrames.mapTo(hashSetOf(), PacketDisplayFrame::entityId)
        var wrote = false
        var failed = false
        try {
            val detachUpdates = linkedMapOf<Int, List<Int>>()
            submittedPassengers.forEach { (vehicleId, oldPassengers) ->
                val wanted = work.desiredPassengers[vehicleId].orEmpty()
                val retained = oldPassengers.filter { id ->
                    id in handoffIds || (id !in destroys && id in wanted)
                }
                if (oldPassengers != retained) detachUpdates[vehicleId] = retained
            }
            if (detachUpdates.isNotEmpty()) {
                if (!writePassengerSets(channel, detachUpdates, work.nativePassengerSnapshots, cleanup = true)) return work
                wrote = true
            }
            if (destroys.isNotEmpty()) {
                synchronized(lock) { cleanupIds.addAll(destroys) }
                if (!backend.tryWrite(channel, listOf(WrapperPlayServerDestroyEntities(*destroys.toIntArray())), true)) {
                    return work
                }
                wrote = true
                destroys.forEach(acknowledged::remove)
                destroys.forEach { id -> batch.previous[id]?.attachmentLease?.forgetChild(id) }
                suspended.removeAll(destroys)
            }
            handoffFrames.forEach { current ->
                if (current.poseKey != null) return@forEach
                val id = current.entityId
                val old = acknowledged.getValue(id)
                val passengerUpdates = linkedMapOf<Int, List<Int>>()
                old.attachmentVehicleId?.let { vehicleId ->
                    val passengers = submittedPassengers[vehicleId].orEmpty()
                    if (id in passengers) passengerUpdates[vehicleId] = passengers - id
                }
                current.attachmentVehicleId?.let { vehicleId ->
                    if (id in work.desiredPassengers[vehicleId].orEmpty()) {
                        passengerUpdates[vehicleId] = (submittedPassengers[vehicleId].orEmpty() + id).distinct().sorted()
                    }
                }
                val posePackets = buildList {
                    val values = metadataDelta(old, current)
                    if (values.isNotEmpty()) add(metadataPacket(current, values))
                    if (positionChanged(old, current)) add(teleportPacket(current))
                }
                // A retained entity changes relation and pose in one budget admission.
                // Privacy cleanup above preserves its old link until the whole handoff is admitted.
                if (!writePassengerSets(channel, passengerUpdates, work.nativePassengerSnapshots, cleanup = false,
                    posePackets = posePackets, detachVehicles = setOfNotNull(old.attachmentVehicleId))) return work
                acknowledged[id] = current
                suspended.remove(id)
            }
            // Preserve the rotating admission cursor. Encountering any part claims the entire
            // pose once, even when unrelated entities lie between its members in the ID map.
            val frames = desiredFrames.values.filterNot { it.poseKey == null && it.entityId in handoffIds }
            val poses = if (frames.any { it.poseKey != null }) frames.filter { it.poseKey != null }
                .groupByTo(hashMapOf()) { checkNotNull(it.poseKey) } else null
            val start = frames.indexOfFirst { it.entityId == resumeEntityId }.coerceAtLeast(0)
            for (offset in frames.indices) {
                val desired = frames[(start + offset) % frames.size]
                val id = desired.entityId
                val key = desired.poseKey
                if (key != null) {
                    val pose = checkNotNull(poses).remove(key) ?: continue
                    when (writePose(channel, pose, work, acknowledged)) {
                        PoseWrite.NO_FLUSH -> Unit
                        PoseWrite.NEEDS_FLUSH -> wrote = true
                        PoseWrite.DEFERRED -> {
                            resumeEntityId = id
                            return work.copy(resetChunks = emptySet(), resetAll = false)
                        }
                    }
                    continue
                }
                val old = acknowledged[id]
                val current = observedFrame(desired, old, work.view) ?: continue
                if (old == null && current.attachmentVehicleId != null) {
                    if (spawnMounted(channel, current, desiredFrames, work, acknowledged)) continue
                    resumeEntityId = id
                    return work.copy(resetChunks = emptySet(), resetAll = false)
                }
                val packets = posePackets(old, current)
                if (packets.isNotEmpty()) {
                    val carrierLease = current.attachmentLease
                    val registeredChild = carrierLease?.hasChild(id) == true
                    if (carrierLease?.registerChild(id, channel) == false) continue
                    synchronized(lock) { cleanupIds.add(id) }
                    if (!backend.tryWrite(channel, packets, false)) {
                        // A false admission wrote nothing. Keep earlier admitted children,
                        // but do not retain a new child for a spawn that never reached Netty.
                        if (!registeredChild) carrierLease?.forgetChild(id)
                        synchronized(lock) { cleanupIds.remove(id) }
                        resumeEntityId = id
                        // Resets were already applied by the destroy transaction.
                        // Missing IDs in the acknowledged baseline still need spawns.
                        return work.copy(resetChunks = emptySet(), resetAll = false)
                    }
                    wrote = true
                }
                acknowledged[id] = current
                suspended.remove(id)
            }
            resumeEntityId = null
            val mountUpdates = work.desiredPassengers.mapValues { (vehicleId, displayIds) ->
                displayIds.filter { id -> desiredFrames[id]?.attachmentVehicleId == vehicleId && id in acknowledged &&
                    desiredFrames[id]?.attachmentLease?.isActive(channel) != false }
            }.filterValues { it.isNotEmpty() }
                .filter { (vehicleId, displayIds) -> submittedPassengers[vehicleId] != displayIds }
            if (mountUpdates.isNotEmpty()) {
                if (!writePassengerSets(channel, mountUpdates, work.nativePassengerSnapshots, cleanup = false)) return work
                wrote = true
            }
            passengerState.acknowledgeInvalidations(work.resyncVehicles)
            passengerState.retainVehicles(submittedPassengers.keys + work.desiredPassengers.keys)
            return null
        } catch (failure: Throwable) {
            failed = true
            throw failure
        } finally {
            if (wrote) backend.flush(channel)
            synchronized(lock) {
                // This batch owns the map until publication. Subsequent batches copy before editing.
                submitted = acknowledged
                submittedView = work.view
                if (!failed) cleanupIds.clear()
            }
        }
    }

    /**
     * Admit a bounded set of new siblings with one full passenger replacement. No earlier
     * spawn may be left at the carrier's former position while the link waits for quota.
     * A denied write rolls back its NPC leases and leaves the latest frame eligible for retry.
     */
    private fun spawnMounted(
        channel: Any,
        first: PacketDisplayFrame,
        desired: Map<Int, PacketDisplayFrame>,
        work: Pending,
        acknowledged: MutableMap<Int, PacketDisplayFrame>,
    ): Boolean {
        val vehicle = checkNotNull(first.attachmentVehicleId)
        val wanted = work.desiredPassengers[vehicle].orEmpty()
        if (passengerState.isDead(vehicle) || passengerState.isDisconnected()) return true
        val parts = arrayListOf(first)
        for (id in wanted) {
            if (parts.size == MAX_MOUNT_SPAWNS) break
            if (id == first.entityId || id in acknowledged) continue
            val part = desired[id] ?: continue
            if (part.attachmentVehicleId != vehicle || (part.pauseWhenNotObserved && work.view?.afk == true)) continue
            parts.add(part)
        }
        val newChildren = arrayListOf<PacketDisplayFrame>()
        parts.removeAll { part ->
            val lease = part.attachmentLease ?: return@removeAll false
            val registered = lease.hasChild(part.entityId)
            if (!lease.registerChild(part.entityId, channel)) return@removeAll true
            if (!registered) newChildren.add(part)
            false
        }
        if (parts.isEmpty()) return true
        val ids = parts.mapTo(hashSetOf(), PacketDisplayFrame::entityId)
        val mounted = wanted.filter { it in ids || acknowledged[it]?.attachmentVehicleId == vehicle }
        val packets = buildList {
            for (part in parts) {
                add(spawnPacket(part))
                add(metadataPacket(part, metadataFor(part)))
            }
        }
        synchronized(lock) { cleanupIds.addAll(ids) }
        if (!writePassengerSets(channel, mapOf(vehicle to mounted), work.nativePassengerSnapshots,
                cleanup = false, posePackets = packets)) {
            newChildren.forEach { it.attachmentLease?.forgetChild(it.entityId) }
            synchronized(lock) { cleanupIds.removeAll(ids) }
            return false
        }
        for (part in parts) {
            acknowledged[part.entityId] = part
            suspended.remove(part.entityId)
        }
        return true
    }

    private fun cleanup(channel: Any): Boolean {
        val passengerRestores = submittedPassengers.keys.associateWith { emptyList<Int>() }
        if (passengerRestores.isNotEmpty() && !writePassengerSets(channel, passengerRestores, emptyMap(), cleanup = true)) return false
        val ids = synchronized(lock) { cleanupIds.toIntArray() }
        if (ids.isEmpty()) return true
        if (!backend.tryWrite(channel, listOf(WrapperPlayServerDestroyEntities(*ids)), true)) return false
        backend.flush(channel)
        synchronized(lock) {
            cleanupIds.clear()
            submitted = emptyMap()
            submittedPassengers = emptyMap()
            suspended.clear()
            submittedView = null
        }
        return true
    }

    /** Passenger packets are full replacement lists, so read the latest native baseline at write time. */
    private fun writePassengerSets(
        channel: Any,
        desired: Map<Int, List<Int>>,
        fallbackNative: Map<Int, List<Int>>,
        cleanup: Boolean,
        posePackets: List<PacketWrapper<*>> = emptyList(),
        detachVehicles: Set<Int> = emptySet(),
        grouped: Boolean = false,
    ): Boolean {
        if (desired.isEmpty() && posePackets.isEmpty()) return true
        val liveDesired = desired.filterKeys { !passengerState.isDisconnected() && !passengerState.isDead(it) }
        val deadDesired = desired.keys - liveDesired.keys
        deadDesired.forEach { vehicleId ->
            submittedPassengers = submittedPassengers - vehicleId
        }
        if (liveDesired.isEmpty() && posePackets.isEmpty()) return true
        val passengerPackets = liveDesired.map { (vehicleId, fakePassengers) ->
            val native = passengerState.nativePassengers(vehicleId, fallbackNative[vehicleId].orEmpty())
            WrapperPlayServerSetPassengers(vehicleId, (native + fakePassengers).distinct().toIntArray())
        }
        val packets = buildList {
            addAll(passengerPackets.filter { it.entityId in detachVehicles })
            addAll(posePackets)
            addAll(passengerPackets.filterNot { it.entityId in detachVehicles })
        }
        val priorPassengers = liveDesired.keys.associateWith { submittedPassengers[it].orEmpty() }
        liveDesired.keys.forEach { vehicleId ->
            val possible = (priorPassengers.getValue(vehicleId) + liveDesired.getValue(vehicleId)).distinct().sorted()
            setSubmittedPassengers(vehicleId, possible)
        }
        val admitted = try {
            passengerState.duringOwnPassengerWrites(liveDesired.keys) {
                backend.tryWrite(channel, if (grouped && packets.size > 1) bundle(packets) else packets, cleanup)
            }
        } catch (failure: Throwable) {
            // A write may fail after a prefix of its buffers entered the channel.
            // Keep the possible relation until cleanup can safely clear it.
            throw failure
        }
        if (!admitted) {
            priorPassengers.forEach { (vehicleId, passengers) -> setSubmittedPassengers(vehicleId, passengers) }
            return false
        }
        backend.flush(channel)
        liveDesired.forEach { (vehicleId, fakePassengers) ->
            setSubmittedPassengers(vehicleId, fakePassengers.distinct().sorted())
        }
        return true
    }

    private fun setSubmittedPassengers(vehicleId: Int, passengers: List<Int>) {
        submittedPassengers = if (passengers.isEmpty()) submittedPassengers - vehicleId
        else submittedPassengers + (vehicleId to passengers.toList())
        passengerState.setMounted(vehicleId, passengers)
    }

    private fun spawnPacket(frame: PacketDisplayFrame) = WrapperPlayServerSpawnEntity(
        frame.entityId,
        Optional.of(frame.uuid),
        entityType(frame),
        Vector3d(frame.x, frame.y, frame.z),
        frame.pitch,
        frame.yaw,
        frame.yaw,
        0,
        Optional.empty(),
    )

    private fun teleportPacket(frame: PacketDisplayFrame) = WrapperPlayServerEntityTeleport(
        frame.entityId,
        Vector3d(frame.x, frame.y, frame.z),
        frame.yaw,
        frame.pitch,
        false,
    )

    private fun metadataPacket(frame: PacketDisplayFrame, values: List<EntityData<*>>) =
        WrapperPlayServerEntityMetadata(frame.entityId, values)

    private fun metadataFor(frame: PacketDisplayFrame): List<EntityData<*>> =
        metadataValues(null, frame)

    private fun metadataDelta(old: PacketDisplayFrame, current: PacketDisplayFrame): List<EntityData<*>> =
        metadataValues(old, current)

    private fun metadataValues(old: PacketDisplayFrame?, current: PacketDisplayFrame): List<EntityData<*>> {
        val result = mutableListOf<EntityData<*>>()
        val oldMetadata = old?.metadata
        val newMetadata = current.metadata
        val transformChanged = oldMetadata == null || oldMetadata.transform != newMetadata.transform
        addIf(result, oldMetadata?.let { it.glowing != newMetadata.glowing } ?: true, 0, EntityDataTypes.BYTE,
            if (newMetadata.glowing) 0x40.toByte() else 0.toByte())
        /* PE 2.12.1 / MC 1.21.11 display indices: 8 delay, 9 duration, 10 teleport. */
        addIf(result, oldMetadata == null || oldMetadata.interpolationDelay != newMetadata.interpolationDelay || transformChanged,
            8, EntityDataTypes.INT, newMetadata.interpolationDelay)
        addIf(result, oldMetadata == null || oldMetadata.interpolationDuration != newMetadata.interpolationDuration,
            9, EntityDataTypes.INT, newMetadata.interpolationDuration)
        addIf(result, oldMetadata == null || oldMetadata.teleportDuration != newMetadata.teleportDuration,
            10, EntityDataTypes.INT, newMetadata.teleportDuration)
        addIf(result, oldMetadata == null || oldMetadata.transform.translation != newMetadata.transform.translation,
            11, EntityDataTypes.VECTOR3F, newMetadata.transform.translation.packet())
        addIf(result, oldMetadata == null || oldMetadata.transform.scale != newMetadata.transform.scale,
            12, EntityDataTypes.VECTOR3F, newMetadata.transform.scale.packet())
        addIf(result, oldMetadata == null || oldMetadata.transform.leftRotation != newMetadata.transform.leftRotation,
            13, EntityDataTypes.QUATERNION, newMetadata.transform.leftRotation.packet())
        addIf(result, oldMetadata == null || oldMetadata.transform.rightRotation != newMetadata.transform.rightRotation,
            14, EntityDataTypes.QUATERNION, newMetadata.transform.rightRotation.packet())
        addIf(result, oldMetadata == null || oldMetadata.billboard != newMetadata.billboard,
            15, EntityDataTypes.BYTE, newMetadata.billboard)
        addIf(result, oldMetadata == null || oldMetadata.brightness != newMetadata.brightness,
            16, EntityDataTypes.INT, newMetadata.brightness)
        addIf(result, oldMetadata == null || oldMetadata.viewRange != newMetadata.viewRange,
            17, EntityDataTypes.FLOAT, newMetadata.viewRange)
        addIf(result, oldMetadata == null || oldMetadata.shadowRadius != newMetadata.shadowRadius,
            18, EntityDataTypes.FLOAT, newMetadata.shadowRadius)
        addIf(result, oldMetadata == null || oldMetadata.shadowStrength != newMetadata.shadowStrength,
            19, EntityDataTypes.FLOAT, newMetadata.shadowStrength)
        addIf(result, oldMetadata == null || oldMetadata.displayWidth != newMetadata.displayWidth,
            20, EntityDataTypes.FLOAT, newMetadata.displayWidth)
        addIf(result, oldMetadata == null || oldMetadata.displayHeight != newMetadata.displayHeight,
            21, EntityDataTypes.FLOAT, newMetadata.displayHeight)
        addIf(result, oldMetadata == null || oldMetadata.glowRgb != newMetadata.glowRgb,
            22, EntityDataTypes.INT, newMetadata.glowRgb)

        val oldContent = oldMetadata?.content
        when (val content = newMetadata.content) {
            is PacketDisplayContent.Block -> {
                val oldBlock = oldContent as? PacketDisplayContent.Block
                addIf(result, oldBlock == null || oldBlock.stateId != content.stateId,
                    23, EntityDataTypes.BLOCK_STATE, content.stateId)
            }
            is PacketDisplayContent.Item -> {
                val oldItem = oldContent as? PacketDisplayContent.Item
                if (oldItem == null || oldItem.item != content.item) {
                    result += EntityData(23, EntityDataTypes.ITEMSTACK, content.item.copy())
                }
                addIf(result, oldItem == null || oldItem.transform != content.transform,
                    24, EntityDataTypes.BYTE, content.transform)
            }
            is PacketDisplayContent.Text -> {
                val oldText = oldContent as? PacketDisplayContent.Text
                addIf(result, oldText == null || oldText.text != content.text,
                    23, EntityDataTypes.ADV_COMPONENT, content.text)
                addIf(result, oldText == null || oldText.lineWidth != content.lineWidth,
                    24, EntityDataTypes.INT, content.lineWidth)
                addIf(result, oldText == null || oldText.backgroundColor != content.backgroundColor,
                    25, EntityDataTypes.INT, content.backgroundColor)
                addIf(result, oldText == null || oldText.textOpacity != content.textOpacity,
                    26, EntityDataTypes.BYTE, content.textOpacity)
                addIf(result, oldText == null || oldText.flags != content.flags,
                    27, EntityDataTypes.BYTE, content.flags)
            }
        }
        return result
    }

    private fun invalidate(
        cause: Throwable? = null,
        additionalCleanupIds: Set<Int> = emptySet(),
    ) {
        val failureToLog = synchronized(lock) {
            cleanupIds.addAll(submitted.keys)
            cleanupIds.addAll(additionalCleanupIds)
            valid = false
            if (cause == null || failureLogged) null
            else cause.also { failureLogged = true }
        }
        failureToLog?.let {
            logger.log(Level.WARNING, "Packet display batch failed; a new attachment will replay the scene", it)
        }
    }

    private data class Pending(
        val frames: Map<Int, PacketDisplayFrame>,
        val resetChunks: Set<Long>,
        val resetAll: Boolean,
        val snapTargets: Set<DisplayGeneration> = emptySet(),
        val desiredPassengers: Map<Int, List<Int>> = emptyMap(),
        val nativePassengerSnapshots: Map<Int, List<Int>> = emptyMap(),
        val liveVehicleIds: Set<Int>? = null,
        val resyncVehicles: Set<Int> = emptySet(),
        val view: PacketDisplayView? = null,
    ) {
        fun merge(next: Pending): Pending {
            val mergedChunks = resetChunks + next.resetChunks
            val snaps = if (snapTargets.isEmpty() && next.snapTargets.isEmpty()) {
                emptySet()
            } else {
                val generations = next.frames.values.map(::generation).toSet()
                (snapTargets + next.snapTargets).intersect(generations)
            }
            return if (resetAll || next.resetAll || mergedChunks.size > MAX_RESET_CHUNKS) {
                Pending(
                    next.frames, emptySet(), true, snaps, next.desiredPassengers,
                    next.nativePassengerSnapshots, next.liveVehicleIds, resyncVehicles + next.resyncVehicles, next.view,
                )
            } else {
                Pending(
                    next.frames, mergedChunks, false, snaps, next.desiredPassengers,
                    next.nativePassengerSnapshots, next.liveVehicleIds, resyncVehicles + next.resyncVehicles, next.view,
                )
            }
        }

        fun bounded(): Pending = when {
            resetAll -> copy(resetChunks = emptySet())
            resetChunks.size <= MAX_RESET_CHUNKS -> this
            else -> copy(resetChunks = emptySet(), resetAll = true)
        }
    }

    private data class DeliveryBatch(
        val pending: Pending,
        val previous: Map<Int, PacketDisplayFrame>,
        val desired: Map<Int, PacketDisplayFrame>,
    )

    private data class DisplayGeneration(
        val entityId: Int,
        val uuid: UUID,
        val kind: Class<*>,
    )

    private companion object {
        const val MAX_RESET_CHUNKS = 256
        const val MAX_MOUNT_SPAWNS = 16

        fun captureFrames(frames: List<PacketDisplayFrame>): Map<Int, PacketDisplayFrame> =
            frames.associateBy(PacketDisplayFrame::entityId)

        fun displayKind(frame: PacketDisplayFrame): Class<*> = frame.metadata.content::class.java

        fun generation(frame: PacketDisplayFrame): DisplayGeneration =
            DisplayGeneration(frame.entityId, frame.uuid, displayKind(frame))

        fun sameGeneration(old: PacketDisplayFrame, current: PacketDisplayFrame): Boolean =
            old.entityId == current.entityId && old.uuid == current.uuid &&
                old.worldId == current.worldId && displayKind(old) == displayKind(current) &&
                old.attachmentLease === current.attachmentLease

        fun visualStateChanged(old: PacketDisplayFrame, current: PacketDisplayFrame): Boolean =
            old.metadata.transform != current.metadata.transform || old.metadata.content != current.metadata.content

        fun positionChanged(old: PacketDisplayFrame, current: PacketDisplayFrame): Boolean =
            if (old.attachmentVehicleId == current.attachmentVehicleId && current.attachmentVehicleId != null) false
            else old.attachmentVehicleId != current.attachmentVehicleId ||
                old.x != current.x || old.y != current.y || old.z != current.z ||
                old.yaw != current.yaw || old.pitch != current.pitch

        fun DisplayVector.packet() = Vector3f(x, y, z)
        fun DisplayRotation.packet() = Quaternion4f(x, y, z, w)

        fun <T> addIf(
            values: MutableList<EntityData<*>>,
            changed: Boolean,
            index: Int,
            type: com.github.retrooper.packetevents.protocol.entity.data.EntityDataType<T>,
            value: T,
            enabled: Boolean = true,
        ) {
            if (changed && enabled) values += EntityData(index, type, value)
        }

        fun entityType(frame: PacketDisplayFrame): EntityType = when (frame.metadata.content) {
            is PacketDisplayContent.Block -> EntityTypes.BLOCK_DISPLAY
            is PacketDisplayContent.Item -> EntityTypes.ITEM_DISPLAY
            is PacketDisplayContent.Text -> EntityTypes.TEXT_DISPLAY
        }
    }
}
