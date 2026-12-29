package ru.arc.paper.packet

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.injector.ChannelInjector
import com.github.retrooper.packetevents.manager.protocol.ProtocolManager
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.embedded.EmbeddedChannel
import ru.arc.paper.api.ArcVisualPacketBudget
import ru.arc.paper.api.VisualPacketAdmission

class PaperVisualPacketsTest : FreeSpec({
    val priorApi = PacketEvents.getAPI()
    val protocol = mockk<ProtocolManager>()
    val sizes = mutableListOf<Int>()
    var failAt = -1
    beforeSpec {
        every { protocol.writePacket(any<Any>(), any<Any>()) } answers {
            val buffer = secondArg<ByteBuf>()
            sizes += buffer.readableBytes()
            buffer.release()
            check(sizes.size != failAt) { "injected write failure" }
            Unit
        }
        PacketEvents.setAPI(CodecApi(protocol))
    }
    afterSpec { PacketEvents.setAPI(priorApi) }

    "a refused pose sends no delimiter and a failed body closes an admitted bundle" {
        val channel = EmbeddedChannel()
        try {
            val budget = RecordingBudget()
            val sender = PaperVisualPackets("test:poses", budget)
            val start = sizes.size
            fun pose() = listOf(WrapperPlayServerBundle(), CodecPacket(), CodecPacket(), WrapperPlayServerBundle())
            fun markers() = buildList {
                channel.flushOutbound()
                while (true) {
                    val buffer = channel.readOutbound<ByteBuf>() ?: break
                    add(buffer.readableBytes())
                    buffer.release()
                }
            }
            sender.write(channel, pose()) shouldBe VisualPacketAdmission.VIEWER_RATE
            sizes.size shouldBe start
            markers() shouldBe emptyList()
            budget.admission = VisualPacketAdmission.ALLOWED
            val frames = pose()
            failAt = start + 1
            shouldThrow<IllegalStateException> { sender.write(channel, frames) }
            sizes.drop(start) shouldBe listOf((frames[1] as CodecPacket).size)
            markers() shouldBe listOf(1, 1)
            channel.isOpen shouldBe true
            (frames[2] as CodecPacket).encoded!!.refCnt() shouldBe 0
            budget.sentPackets shouldBe 2
            sender.write(channel, pose()) shouldBe VisualPacketAdmission.ALLOWED
            markers() shouldBe listOf(1, 1)
            budget.sentBytes shouldBe 4 + sizes.takeLast(2).sum()
            budget.sentPackets shouldBe 6
        } finally {
            failAt = -1
            channel.finishAndReleaseAll()
        }
    }

    "either failed delimiter closes the ambiguous stream, including failures reported after write returns" {
        for (marker in 1..2) for (delayed in listOf(false, true)) {
            val markers = mutableListOf<ByteBuf>()
            lateinit var pending: ChannelPromise
            val channel = EmbeddedChannel(object : ChannelOutboundHandlerAdapter() {
                override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
                    val buffer = msg as ByteBuf
                    markers += buffer
                    buffer.release()
                    if (markers.size == marker) {
                        pending = promise
                        if (!delayed) promise.setFailure(IllegalStateException("delimiter failed"))
                    } else promise.setSuccess()
                }
            })
            try {
                val budget = RecordingBudget().apply { admission = VisualPacketAdmission.ALLOWED }
                val sender = PaperVisualPackets("test:poses", budget)
                val payload = CodecPacket()
                val start = sizes.size
                fun send() = sender.write(channel, listOf(WrapperPlayServerBundle(), payload, WrapperPlayServerBundle()))
                if (delayed) {
                    send() shouldBe VisualPacketAdmission.ALLOWED
                    channel.isOpen shouldBe true
                    pending.setFailure(IllegalStateException("delimiter failed"))
                } else {
                    shouldThrow<IllegalStateException> { send() }
                }
                channel.runPendingTasks()
                channel.isOpen shouldBe false
                sizes.size - start shouldBe if (marker == 1 && !delayed) 0 else 1
                markers.size shouldBe if (delayed) 2 else marker
                markers.forEach { it.refCnt() shouldBe 0 }
                payload.encoded!!.refCnt() shouldBe 0
            } finally {
                channel.finishAndReleaseAll()
            }
        }
    }

    "admission uses encoded bytes and releases rejected buffers without recording them as sent" {
        val channel = EmbeddedChannel()
        try {
            val budget = RecordingBudget()
            val sender = PaperVisualPackets("test:displays", budget)
            val denied = listOf(CodecPacket(), CodecPacket())
            sender.write(channel, denied) shouldBe VisualPacketAdmission.VIEWER_RATE
            denied.forEach { it.encoded!!.refCnt() shouldBe 0 }
            denied.forEach { it.buffer shouldBe null }
            budget.sentBytes shouldBe 0
            budget.reservedBytes shouldBe denied.sumOf { it.size }

            budget.admission = VisualPacketAdmission.ALLOWED
            val sent = listOf(CodecPacket(), CodecPacket())
            sender.write(channel, sent, cleanup = true) shouldBe VisualPacketAdmission.ALLOWED
            budget.sentBytes shouldBe sent.sumOf { it.size }
            budget.sentPackets shouldBe 2
            budget.cleanup shouldBe true
            sizes.takeLast(2).sum() shouldBe budget.sentBytes
            sent.forEach { it.encoded!!.refCnt() shouldBe 0 }
        } finally {
            channel.finishAndReleaseAll()
        }
    }

    "a failed encode releases the completed prefix and partially encoded packet" {
        val channel = EmbeddedChannel()
        try {
            val budget = RecordingBudget()
            val first = CodecPacket()
            val broken = CodecPacket(fail = true)
            shouldThrow<IllegalStateException> {
                PaperVisualPackets("test:displays", budget).write(channel, listOf(first, broken))
            }
            first.encoded!!.refCnt() shouldBe 0
            broken.encoded!!.refCnt() shouldBe 0
            broken.buffer shouldBe null
            budget.reservedBytes shouldBe 0
            budget.sentPackets shouldBe 0
        } finally {
            channel.finishAndReleaseAll()
        }
    }
})

private class CodecPacket(private val fail: Boolean = false) : PacketWrapper<CodecPacket>(PacketType.Play.Server.ENTITY_METADATA) {
    var encoded: ByteBuf? = null
    var size = 0
    override fun write() {
        encoded = buffer as ByteBuf
        writeInt(1234)
        size = encoded!!.readableBytes()
        check(!fail) { "injected encoding failure" }
    }
}

private class RecordingBudget : ArcVisualPacketBudget {
    var admission = VisualPacketAdmission.VIEWER_RATE
    var reservedBytes = 0
    var sentBytes = 0
    var sentPackets = 0
    var cleanup = false
    override fun acquire(source: String, connection: Any, bytes: Int, packets: Int, cleanup: Boolean, writable: Boolean): VisualPacketAdmission {
        reservedBytes += bytes
        this.cleanup = cleanup
        return admission
    }
    override fun recordSent(source: String, bytes: Int, packets: Int, cleanup: Boolean) {
        sentBytes += bytes
        sentPackets += packets
    }
}

private class CodecApi(private val protocol: ProtocolManager) : PacketEventsAPI<Any>() {
    private val server = ServerManager { ServerVersion.V_1_21_11 }
    private val netty = NettyManagerImpl()
    private val injector = mockk<ChannelInjector> { every { isProxy } returns false }
    override fun getServerManager() = server
    override fun getNettyManager() = netty
    override fun getProtocolManager() = protocol
    override fun getInjector() = injector
    override fun getPlugin(): Any = this
    override fun getPlayerManager(): com.github.retrooper.packetevents.manager.player.PlayerManager = error("No player reads")
    override fun load() = Unit
    override fun init() = Unit
    override fun terminate() = Unit
    override fun isLoaded() = true
    override fun isInitialized() = true
    override fun isTerminated() = false
}
