package ru.arc.paper.nameplate

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import ru.arc.core.BukkitTaskScheduler
import ru.arc.nameplate.NameplateLayer
import ru.arc.nameplate.NameplateLayerKey
import ru.arc.nameplate.PlayerNameplateRegistry
import ru.arc.paper.player.TestPaperPlugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.RecordingPaperNameplateDisplayFactory
import ru.arc.paper.testing.loadPlugin
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord

class PaperPlayerNameplatesTest : FreeSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var plugin: TestPaperPlugin

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        plugin = paper.loadPlugin<TestPaperPlugin>()
    }

    afterEach { paper.close() }

    "one display composes updates and applies per-viewer visibility" {
        val target = paper.addPlayer("Target")
        val viewer = paper.addPlayer("Viewer")
        val registry = PlayerNameplateRegistry()
        val displays = RecordingPaperNameplateDisplayFactory()
        val visibility = ControlledVisibilityPolicy().apply { allow(viewer.uniqueId, target.uniqueId) }
        val nameplates = PaperPlayerNameplates.open(
            plugin = plugin,
            registry = registry,
            scheduler = BukkitTaskScheduler(plugin),
            displays = displays,
            visibility = visibility,
        )
        val health = NameplateLayerKey("arcduels", "health")

        registry.upsert(target.uniqueId, NameplateLayer(health, 100, Component.text("20 ❤")))
        nameplates.refreshNow()

        displays.records.size shouldBe 1
        val record = displays.latest(target.uniqueId)!!
        plain(record.contents.single()) shouldBe "20 ❤"
        record.showCalls shouldBe listOf(viewer.uniqueId)
        record.shownTo shouldBe setOf(viewer.uniqueId)
        nameplates.activeDisplayCount shouldBe 1
        nameplates.visibleViewerCount shouldBe 1

        registry.upsert(target.uniqueId, NameplateLayer(health, 100, Component.text("17 ❤")))
        nameplates.refreshNow()
        plain(record.contents.last()) shouldBe "17 ❤"
        record.showCalls shouldBe listOf(viewer.uniqueId)

        visibility.deny(viewer.uniqueId, target.uniqueId)
        nameplates.refreshNow()
        record.hideCalls shouldBe listOf(viewer.uniqueId)
        record.shownTo shouldBe emptySet()

        nameplates.close()
        record.closed shouldBe true
    }

    "removed registry targets and lost passenger attachments are reconciled" {
        val target = paper.addPlayer("Target")
        val registry = PlayerNameplateRegistry()
        val displays = RecordingPaperNameplateDisplayFactory()
        val nameplates = PaperPlayerNameplates.open(
            plugin = plugin,
            registry = registry,
            scheduler = BukkitTaskScheduler(plugin),
            displays = displays,
            visibility = PaperNameplateVisibilityPolicy { _, _ -> false },
        )
        val key = NameplateLayerKey("arcevents", "state")
        registry.upsert(target.uniqueId, NameplateLayer(key, 0, Component.text("В бою")))
        nameplates.refreshNow()
        val first = displays.latest(target.uniqueId)!!

        first.attached = false
        nameplates.refreshNow()
        displays.records.size shouldBe 2
        first.closed shouldBe true
        displays.latest(target.uniqueId)!!.closed shouldBe false

        registry.clearTarget(target.uniqueId) shouldBe 1
        nameplates.refreshNow()
        displays.latest(target.uniqueId)!!.closed shouldBe true
        nameplates.activeDisplayCount shouldBe 0
        nameplates.close()
    }

    "nearby scoped plates filter world and distance before checking live privacy" {
        val world = paper.addSimpleWorld("nearby")
        val elsewhere = paper.addSimpleWorld("elsewhere")
        val target = paper.addPlayer("Target")
        val viewer = paper.addPlayer("Viewer")
        val other = paper.addPlayer("Other")
        target.teleport(Location(world, 0.0, 64.0, 0.0))
        viewer.teleport(Location(world, 32.0, 64.0, 0.0))
        other.teleport(Location(elsewhere, 0.0, 64.0, 0.0))
        val registry = PlayerNameplateRegistry()
        registry.upsert(target.uniqueId, NameplateLayer(NameplateLayerKey("clans", "row"), 0, Component.text("Clan")))
        val displays = RecordingPaperNameplateDisplayFactory()
        val checked = mutableSetOf<UUID>()
        var allowed = true
        val policy = PaperNameplateVisibilityPolicy { candidate, subject ->
            checked.add(candidate.uniqueId)
            allowed && candidate != subject
        }
        val content = PaperNameplateViewerContent { _, _, common -> common }
        val options = PaperNameplateOptions(maxDistance = 32.0)
        PaperPlayerNameplates.openNearbyViewerScoped(plugin, registry, options, BukkitTaskScheduler(plugin),
            displays, policy, content).use { names ->
            names.refreshNow()
            checked shouldBe setOf(target.uniqueId, viewer.uniqueId)
            names.visibleViewerCount shouldBe 1
            names.refreshNow()
            displays.records.size shouldBe 1
            allowed = false
            names.refreshNow()
            names.visibleViewerCount shouldBe 0
            allowed = true
            viewer.teleport(Location(world, 32.01, 64.0, 0.0))
            checked.clear()
            names.refreshNow()
            checked shouldBe setOf(target.uniqueId)
            names.visibleViewerCount shouldBe 0
        }
        // Existing custom policies may intentionally allow cross-world and distant audiences.
        PaperPlayerNameplates.openViewerScoped(plugin, registry, options, BukkitTaskScheduler(plugin),
            displays, policy, content).use { names ->
            names.refreshNow()
            names.visibleViewerCount shouldBe 2
        }
    }

    "viewer content shares equal variants and moves private audiences without stale content" {
        val target = paper.addPlayer("Target")
        val ally = paper.addPlayer("Ally")
        val allyTwo = paper.addPlayer("AllyTwo")
        val stranger = paper.addPlayer("Stranger")
        val registry = PlayerNameplateRegistry()
        registry.upsert(target.uniqueId,
            NameplateLayer(NameplateLayerKey("clans", "identity"), 0, Component.text("[CLAN]")))
        val displays = RecordingPaperNameplateDisplayFactory()
        val safe = mutableSetOf(ally.uniqueId, allyTwo.uniqueId)
        val nameplates = PaperPlayerNameplates.openViewerScoped(plugin, registry, PaperNameplateOptions(),
            BukkitTaskScheduler(plugin), displays, PaperNameplateVisibilityPolicy { viewer, subject -> viewer != subject },
            PaperNameplateViewerContent { viewer, _, _ -> Component.text(if (viewer.uniqueId in safe) "ally" else "unknown") })
        nameplates.refreshNow()
        nameplates.activeDisplayCount shouldBe 2
        nameplates.visibleViewerCount shouldBe 3
        displays.records.first { plain(it.contents.last()) == "ally" }.shownTo shouldBe setOf(ally.uniqueId, allyTwo.uniqueId)
        displays.records.first { plain(it.contents.last()) == "unknown" }.shownTo shouldBe setOf(stranger.uniqueId)

        safe += stranger.uniqueId
        nameplates.refreshNow()
        nameplates.activeDisplayCount shouldBe 1
        displays.records.single { !it.closed }.shownTo shouldBe setOf(ally.uniqueId, allyTwo.uniqueId, stranger.uniqueId)
        displays.records.single { !it.closed }.attached = false
        nameplates.refreshNow()
        displays.records.count { !it.closed } shouldBe 1
        nameplates.close()
        displays.records.all { it.closed } shouldBe true
    }

    "a quit revokes the old shared variant before the same viewer can return with new permissions" {
        val target = paper.addPlayer("Target")
        val leaving = paper.addPlayer("Leaving")
        val staying = paper.addPlayer("Staying")
        val registry = PlayerNameplateRegistry()
        registry.upsert(target.uniqueId,
            NameplateLayer(NameplateLayerKey("clans", "identity"), 0, Component.text("[CLAN]")))
        val displays = RecordingPaperNameplateDisplayFactory()
        var allied = true
        val owner = PaperPlayerNameplates.openNearbyViewerScoped(plugin, registry, PaperNameplateOptions(),
            BukkitTaskScheduler(plugin), displays, PaperNameplateVisibilityPolicy { viewer, subject -> viewer != subject },
            PaperNameplateViewerContent { viewer, _, _ ->
                Component.text(if (viewer == leaving && !allied) "stranger" else "ally")
            })
        owner.refreshNow()
        val shared = displays.records.single()
        shared.shownTo shouldBe setOf(leaving.uniqueId, staying.uniqueId)
        owner.onQuit(PlayerQuitEvent(leaving, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
        shared.shownTo shouldBe setOf(staying.uniqueId)
        allied = false
        owner.refreshNow()
        displays.records.single { plain(it.contents.last()) == "ally" }.shownTo shouldBe setOf(staying.uniqueId)
        displays.records.single { plain(it.contents.last()) == "stranger" }.shownTo shouldBe setOf(leaving.uniqueId)
        owner.close()
    }

    "viewer content can hide a claimed target without creating displays" {
        val target = paper.addPlayer("Target")
        paper.addPlayer("Viewer")
        val registry = PlayerNameplateRegistry()
        val displays = RecordingPaperNameplateDisplayFactory()
        registry.upsert(target.uniqueId,
            NameplateLayer(NameplateLayerKey("clans", "identity"), 0, Component.text("[CLAN]")))
        val nameplates = PaperPlayerNameplates.openViewerScoped(plugin, registry, PaperNameplateOptions(),
            BukkitTaskScheduler(plugin), displays, PaperNameplateVisibilityPolicy { _, _ -> true },
            PaperNameplateViewerContent { _, _, _ -> null })
        nameplates.refreshNow()
        displays.records shouldBe emptyList()
        nameplates.close()
    }

    "offline target data remains registered without leaking a display" {
        val playerId = UUID.fromString("00000000-0000-0000-0000-000000000099")
        val registry = PlayerNameplateRegistry()
        val displays = RecordingPaperNameplateDisplayFactory()
        registry.upsert(
            playerId,
            NameplateLayer(NameplateLayerKey("arcranks", "role"), 0, Component.text("Игрок")),
        )
        val nameplates = PaperPlayerNameplates.open(
            plugin = plugin,
            registry = registry,
            scheduler = BukkitTaskScheduler(plugin),
            displays = displays,
            visibility = PaperNameplateVisibilityPolicy { _, _ -> true },
        )

        nameplates.refreshNow()

        registry.targetCount() shouldBe 1
        displays.records shouldBe emptyList()
        nameplates.activeDisplayCount shouldBe 0
        nameplates.close()
    }

    "options reject unbounded polling and rendering values" {
        runCatching { PaperNameplateOptions(reconcilePeriodTicks = 0) }.isFailure shouldBe true
        runCatching { PaperNameplateOptions(maxDistance = Double.NaN) }.isFailure shouldBe true
        runCatching { PaperNameplateOptions(lineWidth = 0) }.isFailure shouldBe true
        runCatching { PaperNameplateOptions(viewRange = 5F) }.isFailure shouldBe true
        runCatching { PaperNameplateOptions(scale = 0F) }.isFailure shouldBe true
        runCatching { PaperNameplateOptions(verticalOffset = Float.NaN) }.isFailure shouldBe true
    }

    "native visibility policy enforces self distance world invisibility and spectator privacy" {
        val viewer = paper.addPlayer("Viewer")
        val target = paper.addPlayer("Target")
        val policy = NativePaperNameplateVisibilityPolicy(
            PaperNameplateOptions(requireLineOfSight = false),
        )

        policy.canView(viewer, target) shouldBe true
        policy.canView(target, target) shouldBe false

        viewer.teleport(Location(viewer.world, 64.0, viewer.location.y, 0.0))
        policy.canView(viewer, target) shouldBe false
        viewer.teleport(target.location)

        target.isInvisible = true
        policy.canView(viewer, target) shouldBe false
        target.isInvisible = false
        target.gameMode = GameMode.SPECTATOR
        policy.canView(viewer, target) shouldBe false
        target.gameMode = GameMode.SURVIVAL

        val otherWorld = paper.addSimpleWorld("other")
        target.teleport(Location(otherWorld, 0.0, 64.0, 0.0))
        policy.canView(viewer, target) shouldBe false
    }

    "native visibility policy can hide targets outside the configured camera cone" {
        val viewer = paper.addPlayer("Viewer")
        val target = paper.addPlayer("Target")
        val world = viewer.world
        val policy = ViewAlignedPaperNameplateVisibilityPolicy(
            delegate = NativePaperNameplateVisibilityPolicy(
                PaperNameplateOptions(
                    maxDistance = 64.0,
                    requireLineOfSight = false,
                ),
            ),
            minimumAlignment = 0.5,
        )
        target.teleport(Location(world, 0.0, 64.0, 12.0))

        viewer.teleport(Location(world, 0.0, 64.0, 0.0, 0F, 0F))
        policy.canView(viewer, target) shouldBe true

        viewer.teleport(Location(world, 0.0, 64.0, 0.0, 90F, 0F))
        policy.canView(viewer, target) shouldBe false

        val unrestricted = ViewAlignedPaperNameplateVisibilityPolicy(
            delegate = NativePaperNameplateVisibilityPolicy(
                PaperNameplateOptions(maxDistance = 64.0, requireLineOfSight = false),
            ),
            minimumAlignment = -1.0,
        )
        unrestricted.canView(viewer, target) shouldBe true

        runCatching { ViewAlignedPaperNameplateVisibilityPolicy(unrestricted, 1.01) }.isFailure shouldBe true
        runCatching { ViewAlignedPaperNameplateVisibilityPolicy(unrestricted, Double.NaN) }.isFailure shouldBe true
    }

    "a repeated platform failure is isolated and logged once until recovery" {
        val target = paper.addPlayer("Target")
        val registry = PlayerNameplateRegistry()
        registry.upsert(
            target.uniqueId,
            NameplateLayer(NameplateLayerKey("arcevents", "state"), 0, Component.text("В бою")),
        )
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.message.startsWith("ARC_NAMEPLATE")) records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        plugin.logger.addHandler(handler)
        try {
            val nameplates = PaperPlayerNameplates.open(
                plugin = plugin,
                registry = registry,
                scheduler = BukkitTaskScheduler(plugin),
                displays = PaperNameplateDisplayFactory { _, _ -> error("display unavailable") },
                visibility = PaperNameplateVisibilityPolicy { _, _ -> false },
            )

            nameplates.refreshNow()
            nameplates.refreshNow()

            records.size shouldBe 1
            records.single().message shouldBe "ARC_NAMEPLATE outcome=reconcile_failed reason=IllegalStateException"
            nameplates.activeDisplayCount shouldBe 0
            nameplates.close()
        } finally {
            plugin.logger.removeHandler(handler)
        }
    }
})

private class ControlledVisibilityPolicy : PaperNameplateVisibilityPolicy {
    private val allowed = hashSetOf<Pair<UUID, UUID>>()

    fun allow(
        viewerId: UUID,
        targetId: UUID,
    ) {
        allowed += viewerId to targetId
    }

    fun deny(
        viewerId: UUID,
        targetId: UUID,
    ) {
        allowed -= viewerId to targetId
    }

    override fun canView(
        viewer: Player,
        target: Player,
    ): Boolean = viewer.uniqueId to target.uniqueId in allowed
}

private fun plain(component: Component): String = PlainTextComponentSerializer.plainText().serialize(component)
