package ru.arc.paper.npc

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.event.EventManager
import com.github.retrooper.packetevents.event.PacketReceiveEvent
import com.github.retrooper.packetevents.manager.protocol.ProtocolManager
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.ConnectionState
import com.github.retrooper.packetevents.protocol.packettype.PacketType.Play.Client
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.protocol.player.UserProfile
import com.github.retrooper.packetevents.settings.PacketEventsSettings
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.api.ArcVisualPacketBudget
import ru.arc.paper.api.VisualPacketAdmission
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.logging.Logger

class PacketNpcInputTest : FreeSpec({
    for (versionName in listOf("V_1_21_11", "V_26_3")) {
        "NPC input on $versionName forwards one main-hand gesture and one attack" {
            MockBukkitTestRuntime.open().use {
                val version = ServerVersion.valueOf(versionName)
                val prior = PacketEvents.getAPI()
                val events = EventManager()
                val protocol = mockk<ProtocolManager>()
                every { protocol.writePacket(any<Any>(), any<Any>()) } answers { secondArg<ByteBuf>().release(); Unit }
                val channel = EmbeddedChannel()
                val api = mockk<PacketEventsAPI<Any>>(relaxed = true) {
                    every { eventManager } returns events
                    every { protocolManager } returns protocol
                    every { playerManager.getChannel(any<Player>()) } returns channel
                    every { nettyManager } returns NettyManagerImpl()
                    every { serverManager } returns ServerManager { version }
                    every { settings } returns PacketEventsSettings()
                    every { injector.isProxy } returns false
                }
                val budget = mockk<ArcVisualPacketBudget>(relaxed = true) {
                    every { acquire(any(), any(), any(), any(), any(), any()) } returns VisualPacketAdmission.ALLOWED
                }
                val plugin = mockk<Plugin>(relaxed = true) {
                    every { name } returns "TestNpcInput"
                    every { logger } returns Logger.getAnonymousLogger()
                    every { server.servicesManager.load(ArcVisualPacketBudget::class.java) } returns budget
                }
                PacketEvents.setAPI(api)
                try {
                    val actions = mutableListOf<PacketNpcInteraction>()
                    PacketNpcTransport(plugin, "test-npcs") { _, _, _, _, action -> actions += action }.use { transport ->
                        transport.ownedIds += 1
                        fun newViewer(): User {
                            val id = UUID.randomUUID()
                            val player = mockk<Player> { every { uniqueId } returns id }
                            val connection = requireNotNull(transport.connection(player))
                            connection.submit(listOf(npcFrame()))
                            channel.runPendingTasks()
                            requireNotNull(connection.lease(1))
                            return User(channel, ConnectionState.PLAY, version.toClientVersion(), UserProfile(id, "viewer"))
                        }
                        fun User.send(type: Client, vararg bytes: Byte): Boolean {
                            val buffer = Unpooled.wrappedBuffer(bytes)
                            try {
                                val event = object : PacketReceiveEvent(type.getId(version.toClientVersion()), type,
                                    version, channel, this, Any(), buffer) {}
                                events.callEvent(event)
                                return event.isCancelled
                            } finally {
                                buffer.release()
                            }
                        }
                        val viewer = newViewer()
                        if (version == ServerVersion.V_1_21_11) {
                            viewer.send(Client.INTERACT_ENTITY, 1, 2, *ByteArray(12), 0, 0) shouldBe true
                            viewer.send(Client.INTERACT_ENTITY, 1, 0, 1, 0) shouldBe true
                            actions shouldBe emptyList()
                            viewer.send(Client.INTERACT_ENTITY, 1, 0, 0, 0) shouldBe true
                            newViewer().send(Client.INTERACT_ENTITY, 1, 1, 0) shouldBe true
                        } else {
                            viewer.send(Client.INTERACT_ENTITY, 1, 1, 0, 0) shouldBe true
                            viewer.send(Client.ATTACK, 2) shouldBe false
                            actions shouldBe emptyList()
                            viewer.send(Client.INTERACT_ENTITY, 1, 0, 0, 0) shouldBe true
                            actions shouldBe listOf(PacketNpcInteraction.INTERACT)
                            newViewer().send(Client.ATTACK, 1) shouldBe true
                        }
                        actions shouldBe listOf(PacketNpcInteraction.INTERACT, PacketNpcInteraction.ATTACK)
                    }
                } finally {
                    PacketEvents.setAPI(prior)
                    channel.finishAndReleaseAll()
                }
            }
        }
    }
})
