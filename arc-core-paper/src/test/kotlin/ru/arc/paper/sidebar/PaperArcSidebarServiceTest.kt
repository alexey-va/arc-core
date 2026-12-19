package ru.arc.paper.sidebar

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.papermc.paper.scoreboard.numbers.NumberFormat
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import org.bukkit.scoreboard.Criteria
import org.bukkit.scoreboard.DisplaySlot
import org.bukkit.scoreboard.Objective
import org.bukkit.scoreboard.Score
import org.bukkit.scoreboard.Scoreboard
import org.bukkit.scoreboard.ScoreboardManager
import org.bukkit.scoreboard.Team
import ru.arc.paper.api.ArcSidebarFrame
import ru.arc.paper.api.ArcSidebarPriorities
import ru.arc.paper.api.ArcSidebarSelectionSnapshot
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class PaperArcSidebarServiceTest : FreeSpec({
    "highest active priority wins and closing it reveals the lower source" {
        withSidebar { runtime, host, service ->
            val farms = runtime.createSimplePlugin("ArcFarms")
            val player = runtime.addPlayer("Farmer")
            val base = service.register(host, "base", ArcSidebarPriorities.BASE)
            val activity = service.register(farms, "worksite", ArcSidebarPriorities.ACTIVITY)

            base.show(player, frame("Base", "Online"))
            activity.show(player, frame("Farm", "Harvest"))

            service.active(player.uniqueId) shouldBe
                ArcSidebarSelectionSnapshot("ArcFarms", "worksite", ArcSidebarPriorities.ACTIVITY)
            player.scoreboard.getObjective(DisplaySlot.SIDEBAR)!!.displayName() shouldBe Component.text("Farm")

            activity.close()

            service.active(player.uniqueId) shouldBe
                ArcSidebarSelectionSnapshot("ARC", "base", ArcSidebarPriorities.BASE)
            player.scoreboard.getObjective(DisplaySlot.SIDEBAR)!!.displayName() shouldBe Component.text("Base")
        }
    }

    "dynamic and blank rows stay distinct and stale rows are removed" {
        withSidebar { runtime, plugin, service ->
            val player = runtime.addPlayer("Rows")
            val source = service.register(plugin, "dungeon", ArcSidebarPriorities.DUNGEON)

            source.show(
                player,
                ArcSidebarFrame(
                    Component.text("Dungeon"),
                    listOf(Component.text("Party"), Component.empty(), Component.empty(), Component.text("Mana")),
                ),
            )
            player.scoreboard.entries.size shouldBe 4

            source.show(player, frame("Dungeon", "Mana"))
            player.scoreboard.entries.size shouldBe 1
        }
    }

    "event frame can hide participant name tags on the same physical scoreboard" {
        withSidebar { runtime, plugin, service ->
            val player = runtime.addPlayer("Viewer")
            val source = service.register(plugin, "ttt", ArcSidebarPriorities.EVENT)

            source.show(
                player,
                ArcSidebarFrame(
                    Component.text("TTT"),
                    listOf(Component.text("Role")),
                    setOf("Alpha", "Bravo"),
                ),
            )

            val team = player.scoreboard.getTeam("arc_hidden_names")!!
            team.getOption(Team.Option.NAME_TAG_VISIBILITY) shouldBe Team.OptionStatus.NEVER
            team.entries.sorted() shouldContainExactly listOf("Alpha", "Bravo")
            source.show(player, ArcSidebarFrame(Component.empty(), emptyList(), setOf("Bravo", "Charlie")))
            player.scoreboard.getObjective(DisplaySlot.SIDEBAR) shouldBe null
            team.entries.sorted() shouldContainExactly listOf("Bravo", "Charlie")
            source.show(player, frame("TTT", "Role"))
            player.scoreboard.getObjective(DisplaySlot.SIDEBAR)!!.getScore("§0").customName() shouldBe Component.text("Role")
            team.entries.size shouldBe 0
        }
    }

    "repeated full frames write no title or row fields and a changed label writes only itself" {
        withSidebar { runtime, plugin, service ->
            val player = runtime.addPlayer("Stable")
            val source = service.register(plugin, "base", ArcSidebarPriorities.BASE)
            fun fullFrame(first: String) = ArcSidebarFrame(
                Component.text("Sidebar"),
                List(ArcSidebarFrame.MAX_ROWS) { Component.text(if (it == 0) first else "Row $it") },
            )

            source.show(player, fullFrame("Online"))
            val board = player.scoreboard as RecordingBoard
            val objective = board.getObjective(DisplaySlot.SIDEBAR)!!
            objective.displayName() shouldBe Component.text("Sidebar")
            board.entries.size shouldBe ArcSidebarFrame.MAX_ROWS
            board.entries.forEach { entry ->
                val rank = ArcSidebarFrame.MAX_ROWS - entry.last().digitToInt(16)
                objective.getScore(entry).score shouldBe rank
                objective.getScore(entry).numberFormat() shouldBe NumberFormat.blank()
            }
            board.writes.clear()
            repeat(20) { source.show(player, fullFrame("Online")) }
            board.writes.size shouldBe 0
            source.show(player, fullFrame("Offline"))
            board.writes shouldContainExactly listOf("name")
            objective.getScore("§0").customName() shouldBe Component.text("Offline")
        }
    }

    "an identical frame repairs foreign changes and reset rows and a new session starts fresh" {
        withSidebar { runtime, plugin, service ->
            val player = runtime.addPlayer("Restore")
            val original = player.scoreboard
            val source = service.register(plugin, "base", ArcSidebarPriorities.BASE)
            val content = frame("Title", "Row")
            source.show(player, content)
            val board = player.scoreboard as RecordingBoard
            val objective = board.getObjective(DisplaySlot.SIDEBAR)!!
            objective.displayName(Component.text("Foreign"))
            val row = objective.getScore("§0")
            row.score = 42
            row.customName(Component.text("Other"))
            row.numberFormat(NumberFormat.fixed(Component.text("Visible")))
            player.scoreboard = original

            source.show(player, content)
            player.scoreboard shouldBe board
            objective.displayName() shouldBe content.title
            row.score shouldBe 1
            row.customName() shouldBe content.rows.single()
            row.numberFormat() shouldBe NumberFormat.blank()
            board.resetScores("§0")
            source.show(player, content)
            objective.getScore("§0").score shouldBe 1
            objective.getScore("§0").customName() shouldBe content.rows.single()
            objective.getScore("§0").numberFormat() shouldBe NumberFormat.blank()

            service.onQuit(PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
            service.active(player.uniqueId) shouldBe null
            player.scoreboard = original
            source.show(player, content)
            (player.scoreboard === board) shouldBe false
            player.scoreboard.getObjective(DisplaySlot.SIDEBAR)!!.getScore("§0").customName() shouldBe content.rows.single()
            source.hide(player)
            player.scoreboard shouldBe original
        }
    }

    "registration snapshots expose deterministic priority order" {
        withSidebar { _, plugin, service ->
            service.register(plugin, "base", ArcSidebarPriorities.BASE)
            service.register(plugin, "dungeon", ArcSidebarPriorities.DUNGEON)

            service.registrations().map { it.id } shouldContainExactly listOf("dungeon", "base")
        }
    }
})

private fun frame(title: String, row: String): ArcSidebarFrame =
    ArcSidebarFrame(Component.text(title), listOf(Component.text(row)))

private fun withSidebar(block: (MockBukkitTestRuntime, Plugin, PaperArcSidebarService) -> Unit) =
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open().use { runtime ->
            val host = runtime.createSimplePlugin("ARC")
            val manager = requireNotNull(Bukkit.getScoreboardManager())
            val boards = object : ScoreboardManager by manager {
                override fun getNewScoreboard(): Scoreboard = RecordingBoard(manager.newScoreboard)
            }
            PaperArcSidebarService(host, boards).use { block(runtime, host, it) }
        }
    }

// MockBukkit 4.116.3 omits score names, number formats and objective rows in getEntries().
// Keep its real objective, slot, team and player lifecycle and record the writes Paper receives.
private class RecordingBoard(private val board: Scoreboard) : Scoreboard by board {
    val writes = mutableListOf<String>()
    private val rows = mutableMapOf<String, Score>()

    override fun getEntries(): Set<String> = board.entries + rows.keys
    override fun resetScores(entry: String) {
        if (rows.remove(entry) != null) board.resetScores(entry)
    }

    override fun registerNewObjective(name: String, criteria: Criteria, displayName: Component?): Objective =
        record(board.registerNewObjective(name, criteria, displayName))

    override fun getObjective(name: String): Objective? = board.getObjective(name)?.let(::record)
    override fun getObjective(slot: DisplaySlot): Objective? = board.getObjective(slot)?.let(::record)

    private fun record(objective: Objective) = object : Objective by objective {
        override fun displayName(displayName: Component?) {
            writes += "title"
            objective.displayName(displayName)
        }

        override fun getScore(entry: String): Score = rows.getOrPut(entry) { record(objective.getScore(entry)) }
        override fun unregister() {
            objective.unregister()
            rows.clear()
        }
    }

    private fun record(original: Score) = object : Score by original {
        private var label: Component? = null
        private var format: NumberFormat? = null
        override fun setScore(value: Int) { writes += "score"; original.score = value }
        override fun customName(): Component? = label
        override fun customName(name: Component?) { writes += "name"; label = name }
        override fun numberFormat(): NumberFormat? = format
        override fun numberFormat(numberFormat: NumberFormat?) { writes += "format"; format = numberFormat }
    }
}
