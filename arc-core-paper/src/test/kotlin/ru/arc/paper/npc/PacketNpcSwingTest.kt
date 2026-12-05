package ru.arc.paper.npc

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.component.ComponentType
import com.github.retrooper.packetevents.protocol.component.ComponentTypes
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemSwingAnimation
import com.github.retrooper.packetevents.protocol.item.ItemStack
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.netty.buffer.ByteBuf
import io.netty.channel.embedded.EmbeddedChannel
import ru.arc.paper.display.PacketDisplayChannelBackend
import ru.arc.paper.display.TestPacketEventsApi
import java.util.logging.Logger

class PacketNpcSwingTest : FreeSpec({
    val versions = listOf(ServerVersion.V_1_21_11, ServerVersion.V_26_3)
    for (version in versions) {
        "both hands encode on $version while the neighbour keeps its existing lease" {
            val previous = PacketEvents.getAPI()
            PacketEvents.setAPI(TestPacketEventsApi(version))
            val channel = EmbeddedChannel()
            try {
                val modern = version != ServerVersion.V_1_21_11
                val initial = npcFrame()
                val actor = if (modern) {
                    @Suppress("UNCHECKED_CAST")
                    val component = ComponentTypes.getByName("minecraft:attack_animation") as ComponentType<ItemSwingAnimation>
                    val item = ItemStack.builder().type(ItemTypes.STICK).version(version.toClientVersion()).build()
                    item.setComponent(component, ItemSwingAnimation(ItemSwingAnimation.Type.STAB, 9))
                    initial.copy(equipment = mapOf(EquipmentSlot.OFF_HAND to item))
                } else initial
                val neighbour = npcFrame(2)
                val queue = NpcBackend()
                val encoded = mutableListOf<List<Int>>()
                var record = false
                val backend = object : PacketDisplayChannelBackend by queue {
                    override fun tryWrite(channel: Any, packets: List<PacketWrapper<*>>, cleanup: Boolean): Boolean {
                        if (record) for (packet in packets) {
                            try {
                                packet.prepareForSend(channel, true, false)
                                val buffer = packet.buffer as ByteBuf
                                encoded.add(buildList {
                                    add(packet.readVarInt())
                                    while (buffer.isReadable) add(buffer.readUnsignedByte().toInt())
                                })
                            } finally {
                                (packet.buffer as? ByteBuf)?.release()
                                packet.buffer = null
                            }
                        }
                        return queue.tryWrite(channel, packets, cleanup)
                    }
                }
                val connection = PacketNpcConnection(channel, Logger.getAnonymousLogger(), backend)
                connection.submit(listOf(actor, neighbour))
                queue.runAll()
                val lease = requireNotNull(connection.lease(neighbour.entityId))
                record = true
                connection.submit(listOf(actor.copy(swing = 1), neighbour))
                queue.runAll()
                connection.submit(listOf(actor.copy(swing = 2, offHandSwing = true), neighbour))
                queue.runAll()
                val type = PacketType.Play.Server.valueOf(if (modern) "SWING_ANIMATION" else "ENTITY_ANIMATION")
                val id = type.getId(version.toClientVersion())
                encoded shouldBe if (modern) listOf(listOf(id, 1, 0, 1, 6), listOf(id, 1, 1, 2, 9))
                    else listOf(listOf(id, 1, 0), listOf(id, 1, 3))
                connection.isUsable shouldBe true
                (connection.lease(neighbour.entityId) === lease) shouldBe true
                lease.isActive() shouldBe true
            } finally {
                channel.finishAndReleaseAll()
                PacketEvents.setAPI(previous)
            }
        }
    }
})
