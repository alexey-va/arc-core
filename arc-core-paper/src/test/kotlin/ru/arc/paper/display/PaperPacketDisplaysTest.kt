package ru.arc.paper.display

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent
import com.github.retrooper.packetevents.PacketEvents
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Chunk
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.TextDisplay
import org.bukkit.entity.Player
import org.bukkit.entity.Horse
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.ServicePriority
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcAfkProvider
import ru.arc.paper.player.TestPaperPlugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.arc.paper.testing.loadPlugin
import java.util.UUID
import java.util.concurrent.CompletableFuture

class PaperPacketDisplaysTest : FreeSpec({
    "detail groups apply observer policy once per sweep, preserve neutrality, private access and stable IDs" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val probe = SightProbe(paper)
            val player = probe.player
            val viewers = MutableAudience().apply { values = listOf(viewer(player, probe.world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), viewers).use { displays ->
                val center = Location(probe.anchorWorld, 1.0, 64.0, 11.0)
                val neutral = Transformation(Vector3f(), Quaternionf(), Vector3f(2f), Quaternionf())
                var calls = 0
                var allowed = true
                val group = displays.createDetailGroup(PaperVisualAudience(2.0, 6.0, 10.0), center, 1.0, neutral) {
                    calls++
                    allowed
                }
                val parts = List(3) { displays.spawnText(center, Component.text("part")).apply { audienceGroup = group } }
                neutral.scale.set(9f)
                center.z = 100.0
                parts[2].hideFrom(player)
                displays.refreshFully()
                val connection = transport.forPlayer(player)
                val initial = connection.last().frames
                initial.size shouldBe 2
                calls shouldBe 1
                probe.rays shouldBe 1
                initial.all { it.sampling?.period == 0 && it.metadata.transform.scale.x == 2f } shouldBe true
                probe.yaw = 180f
                displays.refreshFully()
                connection.last().frames.size shouldBe 0
                probe.yaw = 0f
                allowed = false
                displays.refreshFully()
                connection.last().frames.size shouldBe 0
                allowed = true
                displays.refreshFully()
                connection.last().frames.map { it.entityId } shouldBe initial.map { it.entityId }
                group.close()
                displays.refreshFully()
                connection.last().frames.size shouldBe 0
            }
        }
    }

    "static scenes reuse detached frames and visibility while still submitting current camera and AFK state" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("cached-scene")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val handles = List(64) { displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("row-$it")) }
                displays.refreshFully()
                val connection = transport.forPlayer(player)
                val first = connection.last().frames
                // Typical scene reconciliation reassigns equal copied values.
                handles.forEach { it.text(it.text()); it.teleport(it.location); it.transformation = it.transformation }
                val camera = PacketDisplayView(1.0, 65.6, 1.0, 0.0, 0.0, -1.0, afk = true)
                audience.values = audience.values.map { it.copy(view = camera) }
                displays.refreshFully()
                (connection.last().frames === first) shouldBe true
                connection.lastView shouldBe camera

                handles.first().text(Component.text("updated"))
                displays.refreshFully()
                val changed = connection.last().frames
                (changed === first) shouldBe false
                val changedFirst = changed.single { it.entityId == handles.first().entityId }
                changedFirst.metadata.content shouldBe PacketDisplayContent.Text(Component.text("updated"))
                (changed.single { it.entityId == handles[1].entityId } === first.single { it.entityId == handles[1].entityId }) shouldBe true
                first.single { it.entityId == handles.first().entityId }.metadata.content shouldBe PacketDisplayContent.Text(Component.text("row-0"))

                handles.first().teleport(Location(world, 2.0, 64.0, 1.0))
                displays.refreshFully()
                val moved = connection.last().frames.single { it.entityId == handles.first().entityId }
                moved.x shouldBe 2.0
                (moved.metadata === changedFirst.metadata) shouldBe true
                handles.first().pauseWhenNotObserved = false
                displays.refreshFully()
                connection.last().frames.single { it.entityId == handles.first().entityId }.pauseWhenNotObserved shouldBe false
                val added = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("added"))
                displays.refreshFully()
                connection.last().frames.size shouldBe handles.size + 1
                connection.last().frames.single { it.entityId == added.entityId }.metadata.content shouldBe
                    PacketDisplayContent.Text(Component.text("added"))
                // Visibility must change even though neither the viewer nor the display moved.
                handles.first().viewRange = 0f
                displays.refreshFully()
                connection.last().frames.any { it.entityId == handles.first().entityId } shouldBe false
                handles.first().viewRange = 1f
                displays.refreshFully()
                connection.last().frames.any { it.entityId == handles.first().entityId } shouldBe true
            }
        }
    }

    "each metadata change replaces the immutable snapshot and equal assignments reuse it" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("metadata-cache")
            testPacketDisplays(plugin, RecordingTransport(), LifecycleTaskScope(TestTaskScheduler()), MutableAudience()).use { displays ->
                val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("before"))
                val changes = listOf<() -> Unit>(
                    { display.billboard = Display.Billboard.CENTER },
                    { display.brightness = Display.Brightness(10, 12) },
                    { display.interpolationDelay = 1 },
                    { display.interpolationDuration = 2 },
                    { display.teleportDuration = 3 },
                    { display.viewRange = 2f },
                    { display.shadowRadius = .5f },
                    { display.shadowStrength = .5f },
                    { display.displayWidth = 4f },
                    { display.displayHeight = 3f },
                    { display.glowColorOverride = Color.RED },
                    { display.isGlowing = true },
                    { display.lineWidth = 100 },
                    { display.backgroundColor = Color.BLACK },
                    { display.textOpacity = 100 },
                    { display.isShadowed = true },
                    { display.isSeeThrough = true },
                    { display.isDefaultBackground = true },
                    { display.alignment = TextDisplay.TextAlignment.LEFT },
                    { display.text(Component.text("after")) },
                    { display.transformation = Transformation(Vector3f(1f), Quaternionf(), Vector3f(2f), Quaternionf()) },
                )
                for (change in changes) {
                    val before = requireNotNull(display.frame())
                    change()
                    val after = requireNotNull(display.frame())
                    (after.metadata != before.metadata) shouldBe true
                    after.entityId shouldBe before.entityId
                    change()
                    (display.frame() === after) shouldBe true
                }
            }
        }
    }

    "cached block and item content changes only when the native content changes" {
        val previousApi = PacketEvents.getAPI()
        PacketEvents.setAPI(TestPacketEventsApi())
        try {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("content-cache")
                val itemWorld = paper.addSimpleWorld("item-world")
                val transport = object : PacketDisplayTransport by RecordingTransport() {
                    val allocations = mutableListOf<World>()
                    var itemCaptures = 0
                    override fun nextEntityId(world: World): Int {
                        allocations += world
                        return allocations.size
                    }
                    override fun blockStateId(block: BlockData) = block.material.ordinal
                    override fun itemSnapshot(item: ItemStack): com.github.retrooper.packetevents.protocol.item.ItemStack {
                        itemCaptures++
                        val type = when (item.type) {
                            Material.DIAMOND -> com.github.retrooper.packetevents.protocol.item.type.ItemTypes.DIAMOND
                            Material.EMERALD -> com.github.retrooper.packetevents.protocol.item.type.ItemTypes.EMERALD
                            else -> error("Unexpected test material: ${item.type}")
                        }
                        return com.github.retrooper.packetevents.protocol.item.ItemStack.builder().type(type).amount(item.amount)
                            .version(com.github.retrooper.packetevents.protocol.player.ClientVersion.V_1_21_11).build()
                    }
                }
                testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), MutableAudience()).use { displays ->
                    val location = Location(world, 1.0, 64.0, 1.0)
                    val block = displays.spawnBlock(location, Material.STONE.createBlockData())
                    val first = requireNotNull(block.frame())
                    block.blockData = Material.STONE.createBlockData()
                    (block.frame() === first) shouldBe true
                    block.block = Material.DIRT.createBlockData()
                    requireNotNull(block.frame()).metadata.content shouldBe PacketDisplayContent.Block(Material.DIRT.ordinal)
                    first.metadata.content shouldBe PacketDisplayContent.Block(Material.STONE.ordinal)

                    val item = displays.spawnItem(Location(itemWorld, 1.0, 64.0, 1.0), ItemStack(Material.DIAMOND))
                    val before = requireNotNull(item.frame())
                    item.itemStack = ItemStack(Material.DIAMOND)
                    (item.frame() === before) shouldBe true
                    item.itemStack = ItemStack(Material.EMERALD)
                    val after = requireNotNull(item.frame())
                    (after.metadata.content != before.metadata.content) shouldBe true
                    transport.itemCaptures shouldBe 2
                    item.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.GROUND
                    (requireNotNull(item.frame()).metadata.content as PacketDisplayContent.Item).transform shouldBe
                        ItemDisplay.ItemDisplayTransform.GROUND.ordinal.toByte()
                    displays.spawnText(location, Component.empty())
                    transport.allocations shouldBe listOf(world, itemWorld, world)
                }
            }
        } finally { PacketEvents.setAPI(previousApi) }
    }

    "adding and closing a dynamic group invalidates warmed static visibility" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("cached-group")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("gated"))
                displays.refreshFully()
                val connection = transport.forPlayer(player)
                val first = connection.last().frames
                displays.refreshFully()
                (connection.last().frames === first) shouldBe true
                var allowed = false
                var calls = 0
                val group = displays.createAudienceGroup { calls++; allowed }
                display.audienceGroup = group
                displays.refreshFully()
                connection.last().frames shouldBe emptyList()
                allowed = true
                displays.refreshFully()
                connection.last().frames.single().entityId shouldBe display.entityId
                calls shouldBe 2
                group.close()
                displays.refreshFully()
                connection.last().frames shouldBe emptyList()
                display.audienceGroup = null
                displays.refreshFully()
                connection.last().frames.single().entityId shouldBe display.entityId
                display.remove()
                displays.refreshFully()
                connection.last().frames shouldBe emptyList()
            }
        }
    }

    "Bukkit captures optional canonical AFK status once per viewer into detached snapshots" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("afk-audience")
                val viewers = List(2) { index ->
                    RespawnAudiencePlayer(paper.server, "AFK-$index").also {
                        paper.server.addPlayer(it)
                        it.setLocation(Location(world, 1.0, 64.0, 1.0))
                    }
                }
                fun capture(): List<PacketDisplayViewer> = buildList {
                    BukkitPacketDisplayAudience.captureSteps { add(it) }.forEach { }
                }
                capture().map { it.view?.afk } shouldBe listOf(false, false)
                var calls = 0
                val provider = object : ArcAfkProvider {
                    override fun isAfk(playerId: UUID): Boolean {
                        org.bukkit.Bukkit.isPrimaryThread() shouldBe true
                        calls++
                        paper.server.servicesManager.unregister(ArcAfkProvider::class.java, this)
                        return playerId in viewers.map { it.uniqueId }
                    }
                }
                paper.server.servicesManager.register(ArcAfkProvider::class.java, provider, plugin, ServicePriority.Normal)
                val paused = capture()
                calls shouldBe 2 // Resolve the provider once for the whole capture, not for every viewer.
                paused.map { it.view?.afk } shouldBe listOf(true, true)
                capture().map { it.view?.afk } shouldBe listOf(false, false)
                paused.map { it.view?.afk } shouldBe listOf(true, true)
            }
        }
    }

    "Bukkit probes only eligible scene chunks and rechecks cached hits and misses per stationary viewer" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("point-queries")
                val location = Location(world, 1.0, 64.0, 1.0)
                val west = Chunk.getChunkKey(-1, 0)
                val transport = RecordingTransport()
                testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), BukkitPacketDisplayAudience).use { displays ->
                    val near = displays.spawnText(location, Component.text("near"))
                    val edge = displays.spawnText(location.clone().apply { x = -0.5 }, Component.text("edge"))
                    displays.spawnText(location.clone().apply { x = 33.0 }, Component.empty()).isVisibleByDefault = false
                    displays.spawnText(location.clone().apply { x = 96.0 }, Component.empty())
                    displays.spawnText(Location(paper.addSimpleWorld("elsewhere"), 48.0, 64.0, 1.0), Component.empty())
                    displays.refreshFully()
                    transport.connections.size shouldBe 0
                    fun join(name: String) = RespawnAudiencePlayer(paper.server, name).also {
                        paper.server.addPlayer(it)
                        it.setLocation(location)
                    }
                    val first = join("First")
                    displays.refreshFully()
                    fun visible(player: Player) = transport.forPlayer(player).last().frames.map { it.entityId }.toSet()
                    visible(first) shouldBe setOf(near.entityId)
                    first.sentChunkReads shouldBe 2
                    displays.refreshFully()
                    first.sentChunkReads shouldBe 4
                    val second = join("Second")
                    val third = join("Third")
                    first.sent = setOf(west)
                    third.sent = setOf(0L, west)
                    displays.refreshFully()
                    visible(first) shouldBe setOf(edge.entityId)
                    visible(second) shouldBe setOf(near.entityId)
                    visible(third) shouldBe setOf(near.entityId, edge.entityId)
                    first.sent = emptySet()
                    displays.refreshFully()
                    visible(first) shouldBe emptySet()
                    first.sent = setOf(0L)
                    edge.remove()
                    displays.refreshFully()
                    visible(first) shouldBe setOf(near.entityId)
                    visible(third) shouldBe setOf(near.entityId)
                    listOf(first, second, third).forEach {
                        it.probed shouldBe setOf(0L, west)
                    }
                }
            }
        }
    }

    "Bukkit audience skips an online player through death and respawn without interrupting another viewer" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("respawn-audience")
                val player = RespawnAudiencePlayer(paper.server, "Respawning").also(paper.server::addPlayer)
                val observer = RespawnAudiencePlayer(paper.server, "Observer").also(paper.server::addPlayer)
                val location = Location(world, 1.0, 64.0, 1.0)
                player.setLocation(location)
                observer.setLocation(location)
                val transport = RecordingTransport()
                testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), BukkitPacketDisplayAudience).use { displays ->
                    val display = displays.spawnText(location, Component.text("Before death"))
                    displays.refreshFully()
                    transport.forPlayer(player).last().frames.single().entityId shouldBe display.entityId
                    transport.forPlayer(observer).last().frames.single().entityId shouldBe display.entityId
                    player.sentChunkReads shouldBe 1

                    player.health = 0.0
                    player.inWorld = false
                    player.isOnline shouldBe true
                    player.isDead shouldBe true
                    display.text(Component.text("While dead"))
                    displays.refreshFully()
                    player.sentChunkReads shouldBe 1
                    transport.forPlayer(player).last().frames shouldBe emptyList()
                    transport.forPlayer(observer).last().frames.single().metadata.content shouldBe
                        PacketDisplayContent.Text(Component.text("While dead"))

                    // Native respawn restores life before reattaching the entity/chunk loader.
                    player.respawn()
                    player.setLocation(location)
                    player.isDead shouldBe false
                    player.isValid shouldBe false
                    display.text(Component.text("While respawning"))
                    displays.refreshFully()
                    player.sentChunkReads shouldBe 1
                    transport.forPlayer(player).last().frames shouldBe emptyList()
                    transport.forPlayer(observer).last().frames.single().metadata.content shouldBe
                        PacketDisplayContent.Text(Component.text("While respawning"))

                    player.inWorld = true
                    paper.callEvent(PlayerPostRespawnEvent(player, location, false, false, false, PlayerRespawnEvent.RespawnReason.DEATH))
                    display.text(Component.text("After respawn"))
                    displays.refreshFully()
                    player.sentChunkReads shouldBe 2
                    transport.forPlayer(player).last().resetAll shouldBe true
                    transport.forPlayer(player).last().frames.single().entityId shouldBe display.entityId
                    transport.forPlayer(player).last().frames.single().metadata.content shouldBe
                        PacketDisplayContent.Text(Component.text("After respawn"))
                    transport.forPlayer(observer).last().frames.single().metadata.content shouldBe
                        PacketDisplayContent.Text(Component.text("After respawn"))
                }
            }
        }
    }

    "scene groups hide static and animated handles without publishing private cards" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("scene-gates")
            val player = paper.addPlayer("Seated")
            val observer = paper.addPlayer("Observer")
            val audience = MutableAudience().apply {
                values = listOf(viewer(player, world.uid), viewer(observer, world.uid))
            }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                var open = false
                val calls = mutableMapOf<UUID, Int>()
                val group = displays.createAudienceGroup {
                    calls[it.uniqueId] = (calls[it.uniqueId] ?: 0) + 1
                    open
                }
                val public = List(20) {
                    displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("part-$it"))
                        .apply { audienceGroup = group }
                }
                val card = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("private"))
                    .apply { audienceGroup = group; isVisibleByDefault = false; showTo(player) }
                displays.refreshFully()
                calls shouldBe mapOf(player.uniqueId to 1, observer.uniqueId to 1)
                transport.connections shouldBe emptyMap()

                open = true
                displays.refreshFully()
                calls.values.toSet() shouldBe setOf(2)
                transport.forPlayer(player).last().frames.size shouldBe 21
                transport.forPlayer(observer).last().frames.map { it.entityId } shouldBe public.map { it.entityId }
                val live = transport.forPlayer(player).last().liveVehicles
                live shouldBe setOf(player.entityId, observer.entityId)
                (transport.forPlayer(observer).last().liveVehicles === live) shouldBe true
                card.hideFrom(player)
                public.first().teleport(Location(world, 2.0, 64.0, 1.0))
                displays.refreshFully()
                transport.forPlayer(player).last().frames.size shouldBe 20
                card.showTo(player)
                open = false
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
                transport.forPlayer(observer).last().frames shouldBe emptyList()
                open = true
                displays.refreshFully()
                transport.forPlayer(player).last().frames.size shouldBe 21
                transport.forPlayer(observer).last().frames.size shouldBe 20

                // World/chunk/range guards avoid even invoking a scene's expensive policy.
                val before = calls.toMap()
                audience.values = listOf(viewer(player, world.uid, chunks = emptySet()),
                    viewer(observer, UUID.randomUUID()))
                displays.refreshFully()
                calls shouldBe before
                audience.values = listOf(viewer(player, world.uid, x = 1000.0))
                displays.refreshFully()
                calls shouldBe before
                transport.forPlayer(player).last().liveVehicles shouldBe setOf(player.entityId)
                live shouldBe setOf(player.entityId, observer.entityId)

                group.close()
                group.close()
                audience.values = listOf(viewer(player, world.uid))
                displays.refreshFully()
                calls shouldBe before
                transport.forPlayer(player).last().frames shouldBe emptyList()
                shouldThrow<IllegalArgumentException> { public.first().audienceGroup = group }
                public.first().audienceGroup = null
                displays.refreshFully()
                transport.forPlayer(player).last().frames.single().entityId shouldBe public.first().entityId
            }
        }
    }

    "groups are owner-bound and close with the display owner" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("group-ownership")
            val owner = testPacketDisplays(plugin, RecordingTransport(), LifecycleTaskScope(TestTaskScheduler()), MutableAudience())
            val other = testPacketDisplays(plugin, RecordingTransport(), LifecycleTaskScope(TestTaskScheduler()), MutableAudience())
            val group = owner.createAudienceGroup { true }
            val handle = owner.spawnText(Location(world, 1.0, 64.0, 1.0), Component.empty())
                .apply { audienceGroup = group }
            handle.detach()
            handle.audienceGroup shouldBe group
            val foreign = other.spawnText(Location(world, 1.0, 64.0, 1.0), Component.empty())
            shouldThrow<IllegalArgumentException> { foreign.audienceGroup = group }
            owner.close()
            group.isClosed shouldBe true
            handle.audienceGroup shouldBe null
            shouldThrow<IllegalStateException> { owner.createAudienceGroup { true } }
            other.close()
        }
    }

    "visibility follows explicit viewers, worlds, range and received chunks without native spawns" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("displays")
            val player = paper.addPlayer("Viewer")
            val other = paper.addPlayer("Other")
            val audience = MutableAudience().apply {
                values = listOf(viewer(player, world.uid), viewer(other, world.uid))
            }
            val transport = RecordingTransport()
            val before = world.entities.size
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("Marker"))
                display.isVisibleByDefault = false
                display.showTo(player)
                displays.refreshFully()
                transport.forPlayer(player).last().frames.map { it.entityId } shouldBe listOf(display.entityId)
                transport.connections.containsKey(other.uniqueId) shouldBe false
                world.entities.size shouldBe before

                audience.values = listOf(viewer(player, world.uid, chunks = emptySet()))
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
                audience.values = listOf(viewer(player, world.uid))
                displays.refreshFully()
                transport.forPlayer(player).last().frames.single().entityId shouldBe display.entityId
                display.hideFrom(player)
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
                display.showTo(player)
                audience.values = listOf(viewer(player, UUID.randomUUID()))
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
                audience.values = listOf(viewer(player, world.uid, x = 65.01))
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
                audience.values = listOf(viewer(player, world.uid, x = 65.0))
                displays.refreshFully()
                transport.forPlayer(player).last().frames.size shouldBe 1
            }
        }
    }

    "snapshots own location and transformation and animation preserves identity" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("copies")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val location = Location(world, 1.0, 64.0, 1.0)
                val display = displays.spawnText(location, Component.text("A"))
                val transform = Transformation(Vector3f(0f), Quaternionf(), Vector3f(2f), Quaternionf())
                display.transformation = transform
                displays.refreshFully()
                val first = transport.forPlayer(player).last().frames.single()
                location.x = 1000.0
                transform.scale.x = 1000f
                display.location.x = 1000.0
                display.transformation.scale.x = 1000f
                displays.refreshFully()
                transport.forPlayer(player).last().frames.single() shouldBe first
                display.teleport(Location(world, 2.0, 64.0, 1.0))
                display.text(Component.text("B"))
                displays.refreshFully()
                val changed = transport.forPlayer(player).last().frames.single()
                changed.entityId shouldBe first.entityId
                changed.uuid shouldBe first.uuid
                changed.x shouldBe 2.0
                first.x shouldBe 1.0
                first.metadata.transform.scale.x shouldBe 2f
                first.metadata.content shouldBe PacketDisplayContent.Text(Component.text("A"))

                val destination = paper.addSimpleWorld("copies-destination")
                display.teleport(Location(destination, 3.0, 64.0, 1.0))
                audience.values = listOf(viewer(player, destination.uid))
                displays.refreshFully()
                val movedWorld = transport.forPlayer(player).last().frames.single()
                movedWorld.worldId shouldBe destination.uid
                movedWorld.entityId shouldBe first.entityId
                first.worldId shouldBe world.uid
            }
        }
    }

    "mounted frames use the carrier snapshot and only reach viewers tracking a visible carrier" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("mounted-audience")
            val carrier = paper.addPlayer("Carrier")
            val bystander = paper.addPlayer("Bystander")
            val audience = MutableAudience().apply {
                values = listOf(viewer(carrier, world.uid), viewer(bystander, world.uid))
            }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("Held"))
                display.attachTo(carrier)
                display.transformation = Transformation(Vector3f(0f, .35f, 0f), Quaternionf(), Vector3f(1f), Quaternionf())
                displays.refreshFully()

                val initial = transport.forPlayer(carrier).last().frames.single()
                initial.attachmentVehicleId shouldBe carrier.entityId
                initial.y shouldBe 65.8
                initial.metadata.transform.translation.y shouldBe .35f
                transport.connections.containsKey(bystander.uniqueId) shouldBe false

                audience.values = listOf(
                    viewer(carrier, world.uid).copy(trackedBy = setOf(bystander.uniqueId)),
                    viewer(bystander, world.uid),
                )
                displays.refreshFully()
                transport.forPlayer(bystander).last().passengers shouldBe mapOf(carrier.entityId to listOf(display.entityId))
                transport.forPlayer(bystander).last().frames.single().x shouldBe audience.values.first { it.id == carrier.uniqueId }.x

                val replacement = RecordingConnection()
                transport.connections[bystander.uniqueId] = replacement
                displays.refreshFully()
                replacement.last().frames.single().entityId shouldBe display.entityId
                replacement.last().passengers shouldBe mapOf(carrier.entityId to listOf(display.entityId))

                display.teleport(Location(world, 3.0, 66.0, 3.0))
                display.detach()
                displays.refreshFully()
                replacement.last().passengers shouldBe emptyMap()
                replacement.last().frames.single().x shouldBe 3.0
                replacement.last().frames.single().y shouldBe 66.0
            }
        }
    }

    "head followers keep copied world offsets and stable IDs through movement pose and attachment changes" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("head-follow-audience")
            val carrier = paper.addPlayer("Carrier")
            val observer = paper.addPlayer("Observer")
            val initialCarrier = viewer(carrier, world.uid, trackedBy = setOf(observer.uniqueId))
            val audience = MutableAudience().apply {
                values = listOf(initialCarrier, viewer(observer, world.uid))
            }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val display = displays.spawnText(Location(world, 8.0, 68.0, 8.0), Component.text("Head"))
                val offset = Vector(0.25, 0.5, 0.75)
                display.followPlayerHead(carrier, offset)
                offset.y = 100.0
                displays.refreshFully()

                val first = transport.forPlayer(observer).last()
                val initial = first.frames.single()
                initial.x shouldBe 1.25
                initial.y shouldBe 66.3
                initial.z shouldBe 1.75
                initial.attachmentVehicleId shouldBe null
                first.passengers shouldBe emptyMap()
                display.attachmentPlayer shouldBe carrier
                display.frame() shouldBe null

                // Neither the carrier's look nor the observer's camera-facing snapshot rotates the world offset.
                listOf(-1.0, 0.0, 1.0).forEach { pitchDirection ->
                    val camera = PacketDisplayView(1.0, 65.62, 1.0, 0.0, pitchDirection, 1.0)
                    audience.values = listOf(initialCarrier.copy(view = camera), viewer(observer, world.uid).copy(view = camera))
                    displays.refreshFully()
                    transport.forPlayer(observer).last().frames.single() shouldBe initial
                }

                val movedCarrier = initialCarrier.copy(x = 3.0, y = 65.0, z = 2.0, height = 1.5)
                audience.values = listOf(movedCarrier, viewer(observer, world.uid))
                displays.refreshFully()
                val moving = transport.forPlayer(observer).last().frames.single()
                moving.entityId shouldBe initial.entityId
                moving.uuid shouldBe initial.uuid
                moving.x shouldBe 3.25
                moving.y shouldBe 67.0
                moving.z shouldBe 2.75
                moving.attachmentVehicleId shouldBe null

                audience.values = listOf(movedCarrier.copy(trackedBy = emptySet()), viewer(observer, world.uid))
                displays.refreshFully()
                transport.forPlayer(observer).last().frames shouldBe emptyList()
                audience.values = listOf(movedCarrier, viewer(observer, world.uid))

                val followingRevision = displays.visibilityRevision
                display.attachTo(carrier)
                displays.visibilityRevision shouldBe followingRevision + 1
                displays.refreshFully()
                val mounted = transport.forPlayer(observer).last()
                mounted.passengers shouldBe mapOf(carrier.entityId to listOf(display.entityId))
                mounted.frames.single().entityId shouldBe initial.entityId
                mounted.frames.single().y shouldBe 66.5

                display.followPlayerHead(carrier, Vector(0.0, 0.5, 0.0))
                displays.refreshFully()
                transport.forPlayer(observer).last().passengers shouldBe emptyMap()
                transport.forPlayer(observer).last().frames.single().y shouldBe 67.0
                shouldThrow<IllegalArgumentException> {
                    display.followPlayerHead(carrier, Vector(0.0, Double.NaN, 0.0))
                }

                display.detach()
                displays.refreshFully()
                val detached = transport.forPlayer(observer).last().frames.single()
                detached.entityId shouldBe initial.entityId
                detached.x shouldBe 8.0
                detached.y shouldBe 68.0
                detached.z shouldBe 8.0
                detached.attachmentVehicleId shouldBe null
                display.attachmentPlayer shouldBe null
                display.followPlayerHead(carrier, Vector())
                display.remove()
                displays.refreshFully()
                display.attachmentPlayer shouldBe null
                transport.forPlayer(observer).last().frames shouldBe emptyList()
                shouldThrow<IllegalStateException> { display.followPlayerHead(carrier, Vector()) }
            }
        }
    }

    "private mounted labels check the live carrier only for their intended viewers" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("private-mount")
                val players = List(16) { paper.addPlayer("Guest$it") }
                val carrier = RespawnAudiencePlayer(paper.server, "Merchant").apply {
                    setLocation(Location(world, 1.0, 64.0, 1.0))
                    observers = players.toSet()
                }
                var checks = 0
                val audience = object : TestPacketDisplayAudience() {
                    override fun checkThread() = Unit
                    override fun capture() = players.map { viewer(it, world.uid) }
                    override fun isCurrent(viewer: PacketDisplayViewer): Boolean {
                        if (viewer.id == carrier.uniqueId) checks++
                        return true
                    }
                }
                val transport = RecordingTransport()
                testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                    val labels = players.map { player ->
                        displays.spawnText(carrier.location, Component.text(player.name)).apply {
                            isVisibleByDefault = false
                            showTo(player.uniqueId)
                            attachTo(carrier)
                        }
                    }
                    displays.refreshFully()
                    players.forEachIndexed { index, player ->
                        val sent = transport.forPlayer(player).last()
                        sent.frames.single().entityId shouldBe labels[index].entityId
                        sent.passengers shouldBe mapOf(carrier.entityId to listOf(labels[index].entityId))
                    }
                    checks shouldBe players.size

                    checks = 0
                    labels.first().hideFrom(players.first().uniqueId)
                    displays.refreshFully()
                    val revoked = transport.forPlayer(players.first()).last()
                    revoked.frames shouldBe emptyList()
                    revoked.passengers shouldBe emptyMap()
                    transport.forPlayer(players.last()).last().frames.single().entityId shouldBe labels.last().entityId
                    checks shouldBe players.size - 1
                }
            }
        }
    }

    "mounted Citizens player carriers are tracked without becoming online viewers or reading chunk loaders" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.loadPlugin<TestPaperPlugin>()
                val world = paper.addSimpleWorld("citizen-carrier")
                val observer = paper.addPlayer("Observer")
                val carrier = RespawnAudiencePlayer(paper.server, "Resident").apply {
                    setLocation(Location(world, 1.0, 64.0, 1.0))
                    observers = setOf(observer)
                }
                val audience = MutableAudience().apply { values = listOf(viewer(observer, world.uid)) }
                val transport = RecordingTransport()
                testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                    val label = displays.spawnText(carrier.location, Component.text("Resident"))
                    label.attachTo(carrier)
                    displays.refreshFully()
                    val first = transport.forPlayer(observer).last()
                    first.passengers shouldBe mapOf(carrier.entityId to listOf(label.entityId))
                    first.frames.single().attachmentVehicleId shouldBe carrier.entityId
                    first.frames.single().y shouldBe 65.8
                    carrier.sentChunkReads shouldBe 0
                    transport.connections.containsKey(carrier.uniqueId) shouldBe false

                    carrier.setLocation(Location(world, 4.0, 65.0, 1.0))
                    carrier.nativeHeight = 1.5
                    displays.refreshFully()
                    val moving = transport.forPlayer(observer).last().frames.single()
                    moving.entityId shouldBe first.frames.single().entityId
                    moving.x shouldBe 4.0
                    moving.y shouldBe 66.5
                    carrier.sentChunkReads shouldBe 0

                    carrier.observers = emptySet()
                    displays.refreshFully()
                    transport.forPlayer(observer).last().frames shouldBe emptyList()
                    carrier.observers = setOf(observer)
                    displays.refreshFully()
                    transport.forPlayer(observer).last().frames.single().entityId shouldBe label.entityId

                    carrier.inWorld = false
                    displays.refreshFully()
                    transport.forPlayer(observer).last().frames shouldBe emptyList()
                    transport.forPlayer(observer).last().passengers shouldBe emptyMap()
                }
            }
        }
    }

    "native mob attachments retain real riders and follow tracking movement and invalidation" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("horse-carrier")
            val observer = paper.addPlayer("Observer")
            val rider = paper.addPlayer("Rider")
            var horseLocation = Location(world, 1.0, 64.0, 1.0)
            var observers = setOf<Player>(observer)
            var valid = true
            val horseId = UUID.randomUUID()
            val horse = mockk<Horse> {
                every { uniqueId } returns horseId
                every { entityId } returns 900
                every { isValid } answers { valid }
                every { location } answers { horseLocation.clone() }
                every { getWorld() } answers { requireNotNull(horseLocation.world) }
                every { getTrackedBy() } answers { observers }
                every { passengers } returns listOf(rider)
            }
            val audience = MutableAudience().apply { values = listOf(viewer(observer, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val parts = List(3) { displays.spawnText(horseLocation, Component.text("Tack-$it")) }
                val offset = Vector(0.0, 1.44375, 0.0)
                parts.forEach { it.attachTo(horse, offset) }
                offset.y = 100.0 // Attachment owns a copy, not a caller's mutable input.
                displays.refreshFully()
                val first = transport.forPlayer(observer).last()
                first.passengers shouldBe mapOf(900 to parts.map { it.entityId })
                first.nativePassengers shouldBe mapOf(900 to listOf(rider.entityId))
                first.liveVehicles shouldBe setOf(observer.entityId, 900)
                first.frames.map { it.y } shouldBe List(3) { 65.44375 }
                verify(exactly = 1) { horse.getTrackedBy() }

                horseLocation = Location(world, 4.0, 65.0, 1.0, 90f, 0f)
                parts.forEach { it.teleport(Location(world, -20.0, 20.0, -20.0)) }
                displays.refreshFully()
                val moving = transport.forPlayer(observer).last()
                moving.frames.map { it.entityId } shouldBe first.frames.map { it.entityId }
                moving.frames.map { it.x } shouldBe List(3) { 4.0 }
                moving.frames.map { it.y } shouldBe List(3) { 66.44375 }
                moving.frames.map { it.attachmentVehicleId } shouldBe List(3) { 900 }

                observers = emptySet()
                displays.refreshFully()
                transport.forPlayer(observer).last().frames shouldBe emptyList()
                observers = setOf(observer)
                displays.refreshFully()
                transport.forPlayer(observer).last().frames.map { it.entityId } shouldBe parts.map { it.entityId }

                valid = false
                displays.refreshFully()
                transport.forPlayer(observer).last().frames shouldBe emptyList()
                transport.forPlayer(observer).last().passengers shouldBe emptyMap()
                valid = true
                parts.forEach { it.detach() }
                audience.values = listOf(viewer(observer, world.uid, x = -20.0, chunks = setOf((-2L shl 32) or 0xfffffffeL)))
                displays.refreshFully()
                transport.forPlayer(observer).last().passengers shouldBe emptyMap()
                transport.forPlayer(observer).last().frames.map { it.x } shouldBe List(3) { -20.0 }
                shouldThrow<IllegalArgumentException> { parts.first().attachTo(horse, Vector(Double.NaN, 0.0, 0.0)) }
            }
        }
    }

    "no viewers skip dirty frames while participants run and the next arrival sees the latest text" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("empty")
            val audience = MutableAudience()
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val handle = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("before"))
                var passes = 0
                displays.participate(object : PacketDisplayCaptureParticipant {
                    override fun captureSteps(viewers: List<PacketDisplayViewer>): Iterator<Unit> {
                        passes++
                        return emptyList<Unit>().iterator()
                    }
                    override fun closeSteps() = emptyList<Unit>().iterator()
                })
                displays.refreshFully()
                passes shouldBe 1
                val field = PacketDisplay::class.java.getDeclaredField("cachedFrame").apply { isAccessible = true }
                field.get(handle) shouldBe null
                handle.text(Component.text("now"))
                val player = paper.addPlayer("Arrival")
                audience.values = listOf(viewer(player, world.uid))
                displays.refreshFully()
                transport.forPlayer(player).last().frames.single().metadata.content shouldBe PacketDisplayContent.Text(Component.text("now"))
                audience.values = emptyList()
                displays.refreshFully()
                transport.forPlayer(player).last().frames shouldBe emptyList()
            }
        }
    }

    "quit invalidates an in-progress capture and a late chunk event cannot recreate its epoch" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("rejoin")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val handle = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("old"))
                val field = displays.javaClass.getDeclaredField("viewerEpochs").apply { isAccessible = true }
                val epochs = field.get(displays) as Map<*, *>
                val quit = PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED)
                val late = PlayerChunkUnloadEvent(world.getChunkAt(0, 0), player)
                val disconnect = object : PacketDisplayCaptureParticipant {
                    override fun captureSteps(viewers: List<PacketDisplayViewer>) = sequence {
                        epochs.size shouldBe 1
                        displays.onQuit(quit)
                        displays.onChunkUnload(late)
                        yield(Unit)
                    }.iterator()
                    override fun closeSteps() = emptyList<Unit>().iterator()
                }
                displays.participate(disconnect)
                displays.refreshFully()
                epochs.size shouldBe 0
                transport.connections.isEmpty() shouldBe true
                displays.remove(disconnect)
                handle.text(Component.text("new"))
                displays.refreshFully()
                val current = transport.forPlayer(player).last()
                current.resetChunks shouldBe emptySet()
                current.frames.single().metadata.content shouldBe PacketDisplayContent.Text(Component.text("new"))
                displays.onQuit(quit)
                epochs.size shouldBe 0
            }
        }
    }

    "chunk resets survive a quick unload reload between snapshots and replacement connections clean up" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("replay")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            testPacketDisplays(plugin, transport, LifecycleTaskScope(TestTaskScheduler()), audience).use { displays ->
                val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("Marker"))
                displays.refreshFully()
                val old = transport.forPlayer(player)
                displays.onChunkUnload(PlayerChunkUnloadEvent(world.getChunkAt(0, 0), player))
                displays.refreshFully()
                old.last().resetChunks shouldBe setOf(0L)
                old.last().frames.single().entityId shouldBe display.entityId
                val replacement = RecordingConnection()
                transport.connections[player.uniqueId] = replacement
                displays.refreshFully()
                old.last().frames shouldBe emptyList()
                replacement.last().frames.single().entityId shouldBe display.entityId
            }
        }
    }

    "remove and close are idempotent, cancel tasks and reject new handles" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.loadPlugin<TestPaperPlugin>()
            val world = paper.addSimpleWorld("close")
            val player = paper.addPlayer("Viewer")
            val audience = MutableAudience().apply { values = listOf(viewer(player, world.uid)) }
            val transport = RecordingTransport()
            val scope = LifecycleTaskScope(TestTaskScheduler())
            val displays = testPacketDisplays(plugin, transport, scope, audience)
            val display = displays.spawnText(Location(world, 1.0, 64.0, 1.0), Component.text("Marker"))
            displays.refreshFully()
            display.remove()
            display.remove()
            displays.refreshFully()
            transport.forPlayer(player).last().frames shouldBe emptyList()
            display.isValid shouldBe false
            displays.close()
            displays.close()
            transport.closed shouldBe true
            scope.trackedTaskCount() shouldBe 0
            shouldThrow<IllegalStateException> { displays.spawnText(Location(world, 0.0, 64.0, 0.0), Component.empty()) }
        }
    }
})

private fun viewer(
    player: Player,
    world: UUID,
    x: Double = 1.0,
    chunks: Set<Long> = setOf(0L),
    trackedBy: Set<UUID> = emptySet(),
) = PacketDisplayViewer(
    player, player.uniqueId, world, player.entityId, trackedBy, x, 64.0, 1.0, chunks::contains,
    player.passengers.map { it.entityId }, height = 1.8,
)

private class MutableAudience : TestPacketDisplayAudience() {
    var values = emptyList<PacketDisplayViewer>()
    override fun checkThread() = Unit
    override fun capture() = values
}

private class RespawnAudiencePlayer(server: ServerMock, name: String) : PlayerMock(server, name) {
    var inWorld = true
    var sentChunkReads = 0
    var sent = setOf(0L)
    val probed = mutableSetOf<Long>()
    var observers = emptySet<Player>()
    var nativeHeight = 1.8

    // CraftEntity on Purpur 1.21.11-2568 requires both isAlive() and Entity.valid;
    // MockBukkit's default isValid() checks removal only.
    override fun isValid(): Boolean = !isDead && inWorld
    override fun getTrackedBy(): Set<Player> = observers
    override fun getHeight(): Double = nativeHeight
    override fun getSentChunkKeys(): Set<Long> = error("Do not copy the full sent chunk table")
    override fun isChunkSent(chunkKey: Long): Boolean {
        org.bukkit.Bukkit.isPrimaryThread() shouldBe true
        sentChunkReads++
        probed.add(chunkKey)
        if (!inWorld) throw NullPointerException("Native player chunk loader is detached")
        return chunkKey in sent
    }
}

private class RecordingTransport : PacketDisplayTransport {
    val connections = mutableMapOf<UUID, RecordingConnection>()
    var next = 100
    var closed = false
    fun forPlayer(player: Player) = connections.getValue(player.uniqueId)
    override fun blockStateId(blockData: BlockData) = error("Not used in text-only platform tests")
    override fun itemSnapshot(item: ItemStack): com.github.retrooper.packetevents.protocol.item.ItemStack = error("Not used")
    override fun nextEntityId(world: World) = next++
    override fun connection(player: Player) = connections.getOrPut(player.uniqueId, ::RecordingConnection)
    override fun forget(player: Player) { connections.remove(player.uniqueId) }
    override fun close() { closed = true }
}

private class RecordingConnection : PacketDisplayConnection {
    data class Frame(
        val frames: List<PacketDisplayFrame>,
        val resetChunks: Set<Long>,
        val resetAll: Boolean,
        val passengers: Map<Int, List<Int>>,
        val nativePassengers: Map<Int, List<Int>>,
        val liveVehicles: Set<Int>?,
    )
    override val identity: Any = Any()
    var lastView: PacketDisplayView? = null
    private val frames = mutableListOf<Frame>()
    fun last() = frames.last()
    override fun submitViewAsync(desired: List<PacketDisplayFrame>, view: PacketDisplayView?, resetChunks: Set<Long>,
                                 resetAll: Boolean, desiredPassengers: Map<Int, List<Int>>,
                                 nativePassengerSnapshots: Map<Int, List<Int>>, liveVehicleIds: Set<Int>?): CompletableFuture<Void> {
        lastView = view
        submit(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds)
        return CompletableFuture.completedFuture(null)
    }
    override fun submit(
        desired: List<PacketDisplayFrame>,
        resetChunks: Set<Long>,
        resetAll: Boolean,
        desiredPassengers: Map<Int, List<Int>>,
        nativePassengerSnapshots: Map<Int, List<Int>>,
        liveVehicleIds: Set<Int>?,
    ) {
        frames += Frame(desired, resetChunks, resetAll, desiredPassengers, nativePassengerSnapshots, liveVehicleIds)
    }
}
