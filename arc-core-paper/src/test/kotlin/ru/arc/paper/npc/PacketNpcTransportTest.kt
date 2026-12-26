package ru.arc.paper.npc

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.event.EventManager
import com.github.retrooper.packetevents.event.UserDisconnectEvent
import com.github.retrooper.packetevents.manager.player.PlayerManager
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.attribute.Attributes
import com.github.retrooper.packetevents.protocol.ConnectionState
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes
import com.github.retrooper.packetevents.protocol.entity.pose.EntityPose
import com.github.retrooper.packetevents.protocol.item.ItemStack
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes
import com.github.retrooper.packetevents.protocol.player.ClientVersion
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.protocol.player.UserProfile
import com.github.retrooper.packetevents.settings.PacketEventsSettings
import com.github.retrooper.packetevents.util.Vector3d
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.*
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl
import io.mockk.every
import io.mockk.mockk
import io.netty.channel.embedded.EmbeddedChannel
import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.api.ArcVisualPacketBudget
import ru.arc.paper.display.PacketDisplayAttachment
import ru.arc.paper.display.PacketDisplayChannelBackend
import ru.arc.paper.display.PacketDisplayContent
import ru.arc.paper.display.PacketDisplayFrame
import ru.arc.paper.display.PacketDisplayMetadata
import ru.arc.paper.display.TestPacketEventsApi
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.Optional
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

class PacketNpcTransportTest : FreeSpec({
    val previousApi = PacketEvents.getAPI()
    beforeSpec { PacketEvents.setAPI(TestPacketEventsApi()) }
    afterSpec { PacketEvents.setAPI(previousApi) }

    "48 player actors add unlisted profiles before spawn, idle sends zero, walking sends only relative move and head look" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val actors = List(48) { npcFrame(it + 1) }
        connection.submit(actors); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 48
        backend.writes.filterIsInstance<WrapperPlayServerPlayerInfoUpdate>().forEach { packet ->
            packet.entries.single().isListed shouldBe false
            packet.actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED) shouldBe true
            val spawn = backend.writes.indexOfFirst { it is WrapperPlayServerSpawnEntity && it.uuid.orElse(null) == packet.entries.single().profileId }
            (backend.writes.indexOf(packet) < spawn) shouldBe true
        }
        backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().forEach {
            it.entityMetadata.single { value -> value.index == 16 }.value shouldBe 0x7f.toByte()
        }
        backend.writes.filterIsInstance<WrapperPlayServerUpdateAttributes>().size shouldBe 48
        backend.writes.filterIsInstance<WrapperPlayServerUpdateAttributes>().forEach {
            it.properties.single().attribute shouldBe Attributes.SCALE
            it.properties.single().value shouldBe 1.0
        }
        backend.clear()
        repeat(10) { connection.submit(actors); backend.runAll() }
        backend.writes.size shouldBe 0
        val walking = actors.map { it.copy(x = it.x + 0.0625, bodyYaw = 45f, headYaw = 30f, pitch = 5f) }
        connection.submit(walking); backend.runAll()
        backend.writes.size shouldBe 96
        backend.writes.filterIsInstance<WrapperPlayServerEntityRelativeMoveAndRotation>().forEach {
            it.deltaX shouldBe 0.0625
            it.yaw shouldBe 45f
            it.pitch shouldBe 5f
        }
        backend.writes.filterIsInstance<WrapperPlayServerEntityHeadLook>().size shouldBe 48
        backend.clear()
        connection.submit(walking); backend.runAll()
        backend.writes.size shouldBe 0
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "summon then supplies and resumed walking use the new client delta base without respawning" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val client = NpcClientPosition12111()
        fun display(frame: PacketNpcFrame) {
            backend.clear()
            connection.submit(listOf(frame)); backend.runAll()
            backend.writes.forEach(client::accept)
        }
        val previous = npcFrame().copy(x = -70.5, y = 71.0, z = -50.5)
        display(previous)
        val lease = connection.lease(previous.entityId)
        val summoned = previous.copy(x = -49.5, y = 71.0, z = -36.5)
        display(summoned)
        client.position shouldBe Vector3d(summoned.x, summoned.y, summoned.z)
        val seeds = ItemStack.builder().type(ItemTypes.WHEAT_SEEDS).amount(1).version(ClientVersion.V_1_21_11).build()
        val supplied = summoned.copy(equipment = mapOf(EquipmentSlot.MAIN_HAND to seeds))
        display(supplied)
        backend.writes.filterIsInstance<WrapperPlayServerEntityEquipment>().size shouldBe 1
        client.position shouldBe Vector3d(summoned.x, summoned.y, summoned.z)
        val walking = supplied.copy(x = supplied.x + .125, z = supplied.z + .0625, bodyYaw = 45f)
        display(walking)
        backend.writes.filterIsInstance<WrapperPlayServerEntityRelativeMoveAndRotation>().size shouldBe 1
        // With ENTITY_TELEPORT this decodes against previous, visibly rewinding 25 blocks
        // despite the authoritative actor continuing normally from the summoned location.
        client.position shouldBe Vector3d(walking.x, walking.y, walking.z)
        client.deltaBase shouldBe client.position
        (connection.lease(walking.entityId) === lease) shouldBe true
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "pressure retains one latest frame and one retry without historical movement or gesture replay" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val first = npcFrame()
        connection.submit(listOf(first)); backend.runAll(); backend.clear()
        backend.ordinary = false
        connection.submit(listOf(first.copy(x = 1.0, swing = 1)))
        backend.runOne()
        repeat(100) { index -> connection.submit(listOf(first.copy(x = 2.0 + index / 4096.0,
            swing = 100L + index, offHandSwing = index % 2 == 1))) }
        backend.tasks.size shouldBe 1
        backend.ordinary = true
        backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerEntityRelativeMoveAndRotation>().single().deltaX shouldBe 2.0 + 99 / 4096.0
        backend.writes.filterIsInstance<WrapperPlayServerEntityAnimation>().single().type shouldBe
            WrapperPlayServerEntityAnimation.EntityAnimationType.SWING_OFF_HAND
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 0
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "entering a dry crawl, replaying it to a new viewer and standing up use native player poses" {
        val standing = npcFrame()
        val crawling = standing.copy(pose = PacketNpcPose.SWIMMING, swing = 1, offHandSwing = true)
        fun pose(packets: List<PacketWrapper<*>>) =
            packets.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata.single { it.index == 6 }.value
        pose(PacketNpcPackets.update(standing, crawling)) shouldBe EntityPose.SWIMMING
        val replay = PacketNpcPackets.spawn(crawling)
        pose(replay) shouldBe EntityPose.SWIMMING
        replay.filterIsInstance<WrapperPlayServerEntityAnimation>().size shouldBe 0
        pose(PacketNpcPackets.update(crawling, standing)) shouldBe EntityPose.STANDING
    }

    "native scale is sent after spawn and only the latest changed value updates the same actor" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val child = npcFrame().copy(scale = .5)
        connection.submit(listOf(child)); backend.runAll()
        val scale = backend.writes.filterIsInstance<WrapperPlayServerUpdateAttributes>().single()
        scale.entityId shouldBe child.entityId
        scale.properties.single().attribute shouldBe Attributes.SCALE
        scale.properties.single().value shouldBe .5
        scale.properties.single().modifiers shouldBe emptyList()
        (backend.writes.indexOfFirst { it is WrapperPlayServerSpawnEntity } < backend.writes.indexOf(scale)) shouldBe true
        val admitted = connection.lease(child.entityId)
        backend.clear()
        connection.submit(listOf(child)); backend.runAll()
        backend.writes shouldBe emptyList()
        backend.ordinary = false
        connection.submit(listOf(child.copy(scale = .75))); backend.runOne()
        connection.submit(listOf(child.copy(scale = 1.0)))
        connection.submit(listOf(child.copy(scale = 1.25)))
        backend.ordinary = true
        backend.runAll()
        backend.writes.size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerUpdateAttributes>().single().properties.single().value shouldBe 1.25
        (connection.lease(child.entityId) === admitted) shouldBe true
        backend.clear()
        connection.submit(listOf(child.copy(scale = 1.25)), resetAll = true); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerUpdateAttributes>().single().properties.single().value shouldBe 1.25
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "main-hand use captures equipment before native byte metadata and preserves the other appearance fields" {
        val bread = ItemStack.builder().type(ItemTypes.BREAD).amount(1).version(ClientVersion.V_1_21_11).build()
        val idle = npcFrame().copy(pose = PacketNpcPose.CROUCHING)
        val eating = idle.copy(equipment = mapOf(EquipmentSlot.MAIN_HAND to bread), usingMainHand = true)
        for (packets in listOf(PacketNpcPackets.spawn(eating), PacketNpcPackets.update(idle, eating))) {
            val metadata = packets.filterIsInstance<WrapperPlayServerEntityMetadata>().single()
            val flags = metadata.entityMetadata.single { it.index == 8 }
            flags.type shouldBe EntityDataTypes.BYTE
            flags.value shouldBe 0x01.toByte()
            metadata.entityMetadata.single { it.index == 6 }.value shouldBe EntityPose.CROUCHING
            metadata.entityMetadata.single { it.index == 14 }.value shouldBe Optional.empty<Any>()
            metadata.entityMetadata.single { it.index == 16 }.value shouldBe 0x7f.toByte()
            val equipment = packets.filterIsInstance<WrapperPlayServerEntityEquipment>().single()
            equipment.equipment.single().slot shouldBe EquipmentSlot.MAIN_HAND
            equipment.equipment.single().item shouldBe bread
            (packets.indexOf(equipment) < packets.indexOf(metadata)) shouldBe true
        }
        PacketNpcPackets.update(eating, eating) shouldBe emptyList()
        val stopped = PacketNpcPackets.update(eating, eating.copy(usingMainHand = false))
        stopped.size shouldBe 1
        stopped.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata.single { it.index == 8 }.value shouldBe 0.toByte()
        val sleeping = eating.copy(pose = PacketNpcPose.SLEEPING, bed = PacketNpcBed(1, 64, 2))
        val sleepMetadata = PacketNpcPackets.update(eating, sleeping).filterIsInstance<WrapperPlayServerEntityMetadata>().single()
        sleepMetadata.entityMetadata.single { it.index == 8 }.value shouldBe 1.toByte()
        sleepMetadata.entityMetadata.single { it.index == 6 }.value shouldBe EntityPose.SLEEPING
        (sleepMetadata.entityMetadata.single { it.index == 14 }.value as Optional<*>).isPresent shouldBe true
    }

    "main-hand use coalesces without gesture replay and follows chunk reconnect and removal generations" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val idle = npcFrame()
        connection.submit(listOf(idle)); backend.runAll(); backend.clear()
        backend.ordinary = false
        val eating = idle.copy(usingMainHand = true)
        connection.submit(listOf(eating)); backend.runOne()
        connection.submit(listOf(idle))
        backend.ordinary = true
        backend.runAll()
        backend.writes shouldBe emptyList()
        connection.submit(listOf(eating)); backend.runAll(); backend.clear()
        val oldLease = connection.lease(idle.entityId)!!
        connection.submit(listOf(eating), setOf(eating.chunkKey)); backend.runAll()
        oldLease.isActive() shouldBe false
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata.single { it.index == 8 }.value shouldBe 1.toByte()
        backend.clear()
        connection.disconnect()
        val replacementChannel = Any()
        val replacement = PacketNpcConnection(replacementChannel, Logger.getAnonymousLogger(), backend)
        replacement.submit(listOf(eating)); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata.single { it.index == 8 }.value shouldBe 1.toByte()
        backend.clear()
        replacement.submit(emptyList()); backend.runAll()
        replacement.lease(eating.entityId) shouldBe null
        backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().single().entityIds.toList() shouldBe listOf(eating.entityId)
        backend.writes.filterIsInstance<WrapperPlayServerPlayerInfoRemove>().size shouldBe 1
        java.lang.ref.Reference.reachabilityFence(channel)
        java.lang.ref.Reference.reachabilityFence(replacementChannel)
    }

    "moving actors share limited admission fairly while every pending capture advances" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val actors = List(48) { npcFrame(it + 1) }
        connection.submit(actors); backend.runAll(); backend.clear()
        repeat(6) { tick ->
            backend.remaining = 8
            connection.submit(actors.map { it.copy(x = (tick + 1) / 16.0) })
            backend.runOne()
            backend.tasks.size shouldBe 1
        }
        backend.writes.filterIsInstance<WrapperPlayServerEntityRelativeMoveAndRotation>()
            .map { it.entityId }.toSet().size shouldBe 48
        backend.remaining = Int.MAX_VALUE
        backend.runAll()
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "sleep bed, waking, equipment, swings and hurt are independent state deltas" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val first = npcFrame()
        connection.submit(listOf(first)); backend.runAll(); backend.clear()
        val sword = ItemStack.builder().type(ItemTypes.IRON_SWORD).amount(1).version(ClientVersion.V_1_21_11).build()
        val sleeping = first.copy(pose = PacketNpcPose.SLEEPING, bed = PacketNpcBed(1, 64, 2),
            equipment = mapOf(EquipmentSlot.MAIN_HAND to sword), swing = 1, hurt = 1)
        connection.submit(listOf(sleeping)); backend.runAll()
        val metadata = backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().single()
        metadata.entityMetadata.single { it.index == 6 }.value shouldBe EntityPose.SLEEPING
        (metadata.entityMetadata.single { it.index == 14 }.value as Optional<*>).isPresent shouldBe true
        backend.writes.filterIsInstance<WrapperPlayServerEntityEquipment>().single().equipment.single().slot shouldBe EquipmentSlot.MAIN_HAND
        backend.writes.filterIsInstance<WrapperPlayServerEntityAnimation>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerHurtAnimation>().size shouldBe 1
        backend.clear()
        connection.submit(listOf(sleeping.copy(pose = PacketNpcPose.STANDING, bed = null))); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata.single { it.index == 14 }.value shouldBe Optional.empty<Any>()
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "seated skeleton replays the right entity type and mount without any player info or skin flags" {
        val frame = npcFrame().copy(y = 64.32, seat = PacketNpcSeat(100, UUID(0, 100)),
            seated = true, scale = 1.171875, kind = PacketNpcKind.SKELETON)
        val spawn = PacketNpcPackets.spawn(frame)
        val bodies = spawn.filterIsInstance<WrapperPlayServerSpawnEntity>()
        bodies.first().entityType shouldBe com.github.retrooper.packetevents.protocol.entity.type.EntityTypes.SKELETON
        bodies.last().position.y shouldBe 64.32 + .7 * 1.171875
        spawn.filterIsInstance<WrapperPlayServerSetPassengers>().single().passengers.toList() shouldBe listOf(frame.entityId)
        spawn.filterIsInstance<WrapperPlayServerEntityMetadata>().first().entityMetadata.map { it.index } shouldBe listOf(4, 5, 8, 15)
        spawn.filterIsInstance<WrapperPlayServerPlayerInfoUpdate>().size shouldBe 0
        PacketNpcPackets.update(frame, frame).size shouldBe 0
        val removed = PacketNpcPackets.remove(frame, null)
        removed.filterIsInstance<WrapperPlayServerDestroyEntities>().flatMap { it.entityIds.toList() } shouldBe
            listOf(frame.entityId, 100)
        removed.filterIsInstance<WrapperPlayServerPlayerInfoRemove>().size shouldBe 0
        (spawn + removed).filterIsInstance<WrapperPlayServerTeams>().size shouldBe 0
    }

    "seating keeps the actor and its child lease while native riding offsets and dismount reset movement" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val standing = npcFrame().copy(seat = PacketNpcSeat(100, UUID(0, 100)))
        connection.submit(listOf(standing)); backend.runAll()
        val lease = requireNotNull(connection.lease(standing.entityId))
        lease.registerChild(200, channel) shouldBe true
        backend.clear()
        val seated = standing.copy(y = 63.9, seated = true)
        connection.submit(listOf(seated)); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().single().let {
            it.entityId shouldBe 100
            it.position shouldBe Vector3d(0.0, 64.5, 0.0)
        }
        backend.writes.filterIsInstance<WrapperPlayServerSetPassengers>().single().let {
            it.entityId shouldBe 100
            it.passengers.toList() shouldBe listOf(standing.entityId)
        }
        backend.writes.filterIsInstance<WrapperPlayServerEntityMetadata>().single().entityMetadata
            .associate { it.index to it.value } shouldBe mapOf(0 to 0x20.toByte(), 5 to true, 15 to 0x10.toByte())
        (connection.lease(standing.entityId) === lease) shouldBe true
        lease.childIds().toList() shouldBe listOf(200)
        backend.clear()
        connection.submit(listOf(seated)); backend.runAll()
        backend.writes shouldBe emptyList()
        connection.submit(listOf(seated.copy(scale = .5))); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerEntityPositionSync>().single().values.position.y shouldBe 64.2
        backend.clear()
        connection.submit(listOf(standing)); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSetPassengers>().single().passengers.size shouldBe 0
        backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().single().entityIds.toList() shouldBe listOf(100)
        backend.writes.filterIsInstance<WrapperPlayServerEntityPositionSync>().single().id shouldBe standing.entityId
        (connection.lease(standing.entityId) === lease) shouldBe true
        backend.clear()
        connection.submit(listOf(standing.copy(x = .0625))); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerEntityRelativeMoveAndRotation>().single().deltaX shouldBe .0625
        connection.closeAsync(); backend.runAll()
        lease.isActive() shouldBe false
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "seated chunk replay and partial dismount retire the retained carrier before reusing a connection" {
        for (partialDismount in listOf(false, true)) {
            val backend = NpcBackend()
            val channel = Any()
            val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
            val actor = npcFrame().copy(seat = PacketNpcSeat(100, UUID(0, 100)), seated = true)
            connection.submit(listOf(actor)); backend.runAll()
            val lease = requireNotNull(connection.lease(actor.entityId))
            lease.registerChild(200, channel)
            backend.clear()
            if (partialDismount) {
                backend.failAfter = 1 // The unmount reached the channel, carrier destruction did not.
                connection.submit(listOf(actor.copy(seated = false)))
            } else connection.submit(listOf(actor), setOf(actor.chunkKey))
            backend.runAll()
            val destroyed = backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().flatMap { it.entityIds.toList() }
            destroyed.toSet() shouldBe setOf(200, actor.entityId, 100)
            (destroyed.indexOf(200) < destroyed.indexOf(actor.entityId)) shouldBe true
            lease.isActive() shouldBe false
            if (partialDismount) {
                connection.isDrained shouldBe true
                connection.closeAsync().isCompletedExceptionally shouldBe true
                backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 0
            } else {
                backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().map { it.entityId }.toSet() shouldBe setOf(actor.entityId, 100)
                (connection.lease(actor.entityId) !== lease) shouldBe true
            }
            java.lang.ref.Reference.reachabilityFence(channel)
        }
    }

    "visibility revocation cancels an unspawned stale frame and chunk reset replays an identical actor" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val frame = npcFrame()
        connection.submit(listOf(frame)); connection.revoke(frame.entityId); backend.runAll()
        backend.writes.size shouldBe 0
        connection.submit(listOf(frame)); backend.runAll()
        val oldLease = connection.lease(frame.entityId)!!
        backend.clear()
        backend.writable = false
        connection.submit(listOf(frame), setOf(frame.chunkKey))
        backend.runOne()
        oldLease.isActive() shouldBe false
        connection.submit(listOf(frame))
        backend.writable = true
        backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerPlayerInfoRemove>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 1
        (connection.lease(frame.entityId) !== oldLease) shouldBe true
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "new connection replays current state and unseen stale retired IDs cannot admit input or flood queued callbacks" {
        val backend = NpcBackend()
        val channel = Any()
        var now = 0L
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend) { now }
        val frame = npcFrame()
        connection.admitInput(frame.entityId) shouldBe null
        connection.submit(listOf(frame)); backend.runAll()
        connection.admitInput(frame.entityId) shouldBe connection.lease(frame.entityId)
        repeat(100) { connection.admitInput(frame.entityId) shouldBe null }
        connection.finishInput()
        connection.admitInput(frame.entityId) shouldBe null
        now += 100_000_000
        connection.admitInput(frame.entityId) shouldBe connection.lease(frame.entityId)
        connection.finishInput()
        connection.revokeAll()
        now += 100_000_000
        connection.admitInput(frame.entityId) shouldBe null
        connection.disconnect()
        backend.clear()
        val replacementChannel = Any()
        val replacement = PacketNpcConnection(replacementChannel, Logger.getAnonymousLogger(), backend)
        replacement.submit(listOf(frame.copy(x = 3.0))); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().single().position.x shouldBe 3.0
        connection.matches(replacementChannel) shouldBe false
        java.lang.ref.Reference.reachabilityFence(channel)
        java.lang.ref.Reference.reachabilityFence(replacementChannel)
    }

    "admitted display children retire before NPC and a delayed display spawn cannot outlive its carrier" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val actor = npcFrame()
        connection.submit(listOf(actor)); backend.runAll()
        val lease = connection.lease(actor.entityId)!!
        val displays = PacketDisplayAttachment(channel, Logger.getAnonymousLogger(), backend)
        val child = PacketDisplayFrame(200, UUID(0, 200), 0.0, 65.8, 0.0, 0f, 0f,
            PacketDisplayMetadata(PacketDisplayContent.Text(Component.text("Resident"))), actor.worldId, actor.entityId, lease)
        displays.submitAsync(listOf(child), desiredPassengers = mapOf(actor.entityId to listOf(child.entityId)),
            nativePassengerSnapshots = mapOf(actor.entityId to emptyList()), liveVehicleIds = setOf(actor.entityId))
        backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSetPassengers>().last().passengers.toList() shouldBe listOf(child.entityId)
        backend.clear()
        val closed = connection.closeAsync()
        backend.runAll()
        closed.join()
        val destroyed = backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().flatMap { it.entityIds.toList() }
        (destroyed.indexOf(child.entityId) < destroyed.indexOf(actor.entityId)) shouldBe true
        backend.clear()
        // Even a complete, delayed mount request cannot revive the revoked generation.
        displays.submitAsync(listOf(child), desiredPassengers = mapOf(actor.entityId to listOf(child.entityId)),
            nativePassengerSnapshots = mapOf(actor.entityId to emptyList()), liveVehicleIds = setOf(actor.entityId))
        backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSpawnEntity>().size shouldBe 0
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "a partial profile write retires possible actor and profile before making the connection replaceable" {
        val backend = NpcBackend().apply { failAfter = 1 }
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        connection.submit(listOf(npcFrame()))
        backend.runAll()
        connection.isUsable shouldBe false
        connection.isDrained shouldBe true
        connection.closeAsync().isCompletedExceptionally shouldBe true
        backend.writes.filterIsInstance<WrapperPlayServerPlayerInfoUpdate>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerPlayerInfoRemove>().size shouldBe 1
        backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().size shouldBe 1
        java.lang.ref.Reference.reachabilityFence(channel)
    }

    "disconnect from an old channel does not evict a replacement connection for the same player" {
        MockBukkitTestRuntime.open().use {
            val prior = PacketEvents.getAPI()
            val oldChannel = EmbeddedChannel()
            val newChannel = EmbeddedChannel()
            var activeChannel = oldChannel
            val id = UUID.randomUUID()
            val player = mockk<Player> { every { uniqueId } returns id }
            val manager = mockk<PlayerManager> { every { getChannel(player) } answers { activeChannel } }
            val events = EventManager()
            val api = mockk<PacketEventsAPI<Any>> {
                every { playerManager } returns manager
                every { eventManager } returns events
                every { nettyManager } returns NettyManagerImpl()
                every { serverManager } returns ServerManager { ServerVersion.V_1_21_11 }
                every { settings } returns PacketEventsSettings()
            }
            val plugin = mockk<Plugin>(relaxed = true) {
                every { name } returns "TestNpcTransport"
                every { logger } returns Logger.getAnonymousLogger()
                every { server.servicesManager.load(ArcVisualPacketBudget::class.java) } returns mockk(relaxed = true)
            }
            PacketEvents.setAPI(api)
            try {
                PacketNpcTransport(plugin, "test-npcs") { _, _, _, _, _ -> }.use { transport ->
                    val old = requireNotNull(transport.connection(player))
                    activeChannel = newChannel
                    val current = requireNotNull(transport.connection(player))
                    (current === old) shouldBe false
                    events.callEvent(UserDisconnectEvent(User(oldChannel, ConnectionState.PLAY,
                        ClientVersion.V_1_21_11, UserProfile(id, "viewer"))))
                    current.isUsable shouldBe true
                    (transport.connection(player) === current) shouldBe true
                    events.callEvent(UserDisconnectEvent(User(newChannel, ConnectionState.PLAY,
                        ClientVersion.V_1_21_11, UserProfile(id, "viewer"))))
                    current.isUsable shouldBe false
                }
            } finally {
                PacketEvents.setAPI(prior)
                oldChannel.finishAndReleaseAll()
                newChannel.finishAndReleaseAll()
            }
        }
    }

    "denied child churn stays bounded while admitted children and partial writes remain eligible for cleanup" {
        val backend = NpcBackend()
        val channel = Any()
        val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
        val actor = npcFrame()
        connection.submit(listOf(actor)); backend.runAll()
        val lease = requireNotNull(connection.lease(actor.entityId))
        val displays = PacketDisplayAttachment(channel, Logger.getAnonymousLogger(), backend)
        fun child(id: Int) = PacketDisplayFrame(id, UUID(0, id.toLong()), 0.0, 65.8, 0.0, 0f, 0f,
            PacketDisplayMetadata(PacketDisplayContent.Text(Component.text("Resident"))), actor.worldId, actor.entityId, lease)
        // PaperPacketDisplays captures the visible children and their passenger list together.
        fun show(vararg children: PacketDisplayFrame) = displays.submit(
            children.toList(), desiredPassengers = mapOf(actor.entityId to children.map { it.entityId }),
            nativePassengerSnapshots = mapOf(actor.entityId to emptyList()), liveVehicleIds = setOf(actor.entityId),
        )
        backend.clear()
        backend.ordinary = false
        repeat(100) { index ->
            show(child(200 + index)); backend.runOne()
            backend.tasks.size shouldBe 1
            lease.childIds().size shouldBe 0
            displays.submit(emptyList()); backend.runAll()
            lease.childIds().size shouldBe 0
        }
        backend.writes shouldBe emptyList()
        backend.ordinary = true
        val admitted = child(400)
        show(admitted); backend.runAll()
        backend.writes.filterIsInstance<WrapperPlayServerSetPassengers>().single().passengers.toList() shouldBe listOf(400)
        lease.childIds().toSet() shouldBe setOf(admitted.entityId)
        backend.ordinary = false
        val updated = admitted.copy(metadata = PacketDisplayMetadata(PacketDisplayContent.Text(Component.text("Changed"))))
        show(updated); backend.runOne()
        backend.tasks.size shouldBe 1
        lease.childIds().toSet() shouldBe setOf(admitted.entityId)
        show(admitted); backend.runAll()
        backend.ordinary = true
        backend.clear()
        backend.failAfter = 1
        val partial = child(401)
        show(admitted, partial); backend.runOne()
        (backend.writes.single() as WrapperPlayServerSpawnEntity).entityId shouldBe partial.entityId
        lease.childIds().toSet() shouldBe setOf(admitted.entityId, partial.entityId)
        backend.clear()
        connection.closeAsync(); backend.runAll()
        val destroyed = backend.writes.filterIsInstance<WrapperPlayServerDestroyEntities>().flatMap { it.entityIds.toList() }
        destroyed.toSet() shouldBe setOf(actor.entityId, admitted.entityId, partial.entityId)
        destroyed.last() shouldBe actor.entityId
        java.lang.ref.Reference.reachabilityFence(channel)
    }
})

internal fun npcFrame(id: Int = 1) = PacketNpcFrame(
    id, PacketNpcProfile(UUID(0, id.toLong()), "npc$id", null, null), UUID(0, 99),
    0.0, 64.0, 0.0, 0f, 0f, 0f, PacketNpcPose.STANDING, null, emptyMap(), 0, 0, AtomicBoolean(true),
)

/** The position branches of the pinned 1.21.11 ClientPacketListener and VecDeltaCodec. */
private class NpcClientPosition12111 {
    var position: Vector3d = Vector3d.zero()
        private set
    var deltaBase: Vector3d = Vector3d.zero()
        private set

    fun accept(packet: PacketWrapper<*>) {
        when (packet) {
            is WrapperPlayServerSpawnEntity -> { position = packet.position; deltaBase = position }
            is WrapperPlayServerEntityPositionSync -> { position = packet.values.position; deltaBase = position }
            is WrapperPlayServerEntityTeleport -> position = packet.position // Deliberately does not update VecDeltaCodec.
            is WrapperPlayServerEntityRelativeMoveAndRotation -> {
                fun decode(base: Double, delta: Double): Double = if (delta == 0.0) base
                    else (Math.round(base * 4096.0) + Math.round(delta * 4096.0)) / 4096.0
                position = Vector3d(decode(deltaBase.x, packet.deltaX), decode(deltaBase.y, packet.deltaY),
                    decode(deltaBase.z, packet.deltaZ))
                deltaBase = position
            }
        }
    }
}

internal class NpcBackend : PacketDisplayChannelBackend {
    val tasks = ArrayDeque<() -> Unit>()
    val writes = mutableListOf<PacketWrapper<*>>()
    var ordinary = true
    var remaining = Int.MAX_VALUE
    var writable = true
    var failAfter: Int? = null
    override fun isOpen(channel: Any) = true
    override fun enqueue(channel: Any, task: () -> Unit) { tasks.add(task) }
    override fun retry(channel: Any, task: () -> Unit) { tasks.add(task) }
    override fun flush(channel: Any) = Unit
    override fun tryWrite(channel: Any, packets: List<PacketWrapper<*>>, cleanup: Boolean): Boolean {
        if (!writable || (!cleanup && (!ordinary || remaining == 0))) return false
        if (!cleanup) remaining--
        for (packet in packets) {
            if (failAfter == writes.size) { failAfter = null; error("Injected partial write") }
            writes.add(packet)
        }
        return true
    }
    fun runOne() { tasks.removeFirst().invoke() }
    fun runAll() { var count = 0; while (tasks.isNotEmpty()) { check(++count <= 1_000); runOne() } }
    fun clear() { writes.clear() }
}
