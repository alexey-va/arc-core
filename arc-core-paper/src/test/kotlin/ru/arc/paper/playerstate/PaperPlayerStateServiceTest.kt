package ru.arc.paper.playerstate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PaperPlayerStateServiceTest : FreeSpec({
    lateinit var paper: MockBukkitTestRuntime

    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    "unchanged empty and full inventories only need the final client sync" {
        val player = paper.server.addPlayer("Unchanged")
        val service = PaperPlayerStateService(primaryThread = { true }, persistPlayerData = {})
        val inventory = player.inventory
        val empty = service.capture(player, 1_787_730_000_000)
        val emptySpy = InventorySpy(player)
        service.restoreInventoryAndVerify(emptySpy, empty)
        emptySpy.calls.shouldContainExactly("close", "sync")

        repeat(36) { inventory.setItem(it, ItemStack.of(Material.STONE, it + 1)) }
        inventory.setBoots(ItemStack.of(Material.IRON_BOOTS))
        inventory.setLeggings(ItemStack.of(Material.IRON_LEGGINGS))
        inventory.setChestplate(ItemStack.of(Material.IRON_CHESTPLATE))
        inventory.setHelmet(ItemStack.of(Material.IRON_HELMET))
        inventory.setItemInOffHand(ItemStack.of(Material.SHIELD))
        inventory.heldItemSlot = 8
        val full = service.capture(player, 1_787_730_000_000)
        val fullSpy = InventorySpy(player)
        service.restoreInventoryAndVerify(fullSpy, full)
        fullSpy.calls.shouldContainExactly("close", "sync")
    }

    "restoration writes only changed slots and clones the restored stacks" {
        val player = paper.server.addPlayer("Changed")
        val inventory = player.inventory
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(primaryThread = { true }, persistPlayerData = { persisted.incrementAndGet() })
        inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        inventory.setItem(1, ItemStack.of(Material.GOLD_INGOT))
        inventory.setItem(35, ItemStack.of(Material.APPLE))
        inventory.setBoots(ItemStack.of(Material.IRON_BOOTS))
        inventory.setHelmet(ItemStack.of(Material.IRON_HELMET))
        inventory.setItemInOffHand(ItemStack.of(Material.TORCH, 5))
        inventory.heldItemSlot = 4
        player.setItemOnCursor(ItemStack.of(Material.BREAD))
        val snapshot = service.capture(player, 1_787_730_000_000)

        inventory.setItem(0, ItemStack.of(Material.DIAMOND, 2))
        inventory.setItem(9, ItemStack.of(Material.DIRT))
        inventory.setItem(35, ItemStack.of(Material.POTATO))
        inventory.setBoots(null)
        inventory.setChestplate(ItemStack.of(Material.IRON_CHESTPLATE))
        inventory.setItemInOffHand(ItemStack.empty())
        inventory.heldItemSlot = 0
        player.setItemOnCursor(ItemStack.empty())
        val spy = InventorySpy(player)
        service.restoreInventoryAndVerify(spy, snapshot)
        spy.calls.shouldContainExactly("close", "slot 0", "slot 9", "slot 35", "slot 36", "slot 38", "offHand", "cursor", "held", "sync")
        (spy.writes[0] !== snapshot.storage[0]) shouldBe true
        (spy.writes[36] !== snapshot.armor[0]) shouldBe true
        (spy.offHand !== snapshot.offHand) shouldBe true
        (spy.cursor !== snapshot.cursor) shouldBe true
        spy.calls.clear()
        service.restoreInventoryAndVerify(spy, snapshot)
        // Closing the MockBukkit view clears its cursor. This is the only item that needs restoring again.
        spy.calls.shouldContainExactly("close", "cursor", "sync")
        persisted.get() shouldBe 2
    }

    "a dropped slot write fails post-restore verification before persistence" {
        val player = paper.server.addPlayer("DroppedWrite")
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(primaryThread = { true }, persistPlayerData = { persisted.incrementAndGet() })
        val snapshot = service.capture(player, 1_787_730_000_000)
        player.inventory.setItem(9, ItemStack.of(Material.DIRT))
        val spy = InventorySpy(player, dropSlot = 9)

        val failure = shouldThrow<IllegalStateException> { service.restoreInventoryAndVerify(spy, snapshot) }
        failure.message shouldBe "Player-state inventory verification failed: storage"
        persisted.get() shouldBe 0
    }

    "legacy persistence callback keeps its defaulted source contract" {
        val player = paper.server.addPlayer("LegacyPersistence")
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(
            primaryThread = { true },
            persistPlayerData = { persisted.incrementAndGet() },
        )
        val snapshot = service.capture(player, 1_787_730_000_000)

        service.restoreInventoryAndVerify(player, snapshot)

        persisted.get() shouldBe 1
    }

    "captures, restores, verifies and persists complete supported player state" {
        val server = paper.server
        val world = server.addSimpleWorld("state-service")
        val player = server.addPlayer("Stateful")
        player.teleport(Location(world, 2.0, 70.0, -4.0, 45f, 5f))
        player.compassTarget = Location(world, 20.0, 80.0, 20.0)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        player.inventory.setHelmet(ItemStack.of(Material.IRON_HELMET))
        player.inventory.setItemInOffHand(ItemStack.of(Material.TORCH, 8))
        player.setItemOnCursor(ItemStack.of(Material.APPLE))
        player.inventory.heldItemSlot = 4
        player.health = 17.0
        player.absorptionAmount = 2.0
        player.foodLevel = 12
        player.saturation = 3.0f
        player.exhaustion = 1.0f
        player.level = 5
        player.exp = 0.25f
        player.totalExperience = 100
        player.gameMode = GameMode.ADVENTURE
        player.allowFlight = true
        player.isFlying = true
        player.flySpeed = 0.2f
        player.walkSpeed = 0.3f
        player.fireTicks = 5
        player.fallDistance = 1.5f
        player.maximumAir = 300
        player.remainingAir = 200
        player.noDamageTicks = 3
        player.freezeTicks = 2
        player.isSprinting = true

        val persisted = AtomicInteger()
        val codec = PaperPlayerStateCodec(SimpleItemCodec)
        val service = PaperPlayerStateService(
            codec,
            primaryThread = { true },
            playerDataPersistence = PaperPlayerDataPersistence { persisted.incrementAndGet() },
        )
        val envelope = service.captureEnvelope(player, 1_787_730_000_000)
        val expected = codec.decode(envelope)

        player.inventory.clear()
        player.inventory.setHelmet(null)
        player.inventory.setItemInOffHand(ItemStack.empty())
        player.setItemOnCursor(ItemStack.empty())
        player.inventory.heldItemSlot = 0
        player.teleport(Location(world, 100.0, 100.0, 100.0))
        player.health = 5.0
        player.absorptionAmount = 0.0
        player.foodLevel = 20
        player.gameMode = GameMode.SURVIVAL
        player.allowFlight = false
        player.isSprinting = false

        val receipt = service.restoreAndVerify(player, envelope)
        receipt.playerId shouldBe player.uniqueId
        receipt.envelopeSha256 shouldBe envelope.sha256
        persisted.get() shouldBe 1
        service.mismatches(player, expected) shouldBe emptyList()
    }

    "wrong identity and off-thread access fail before persistence" {
        val server = paper.server
        val first = server.addPlayer("FirstState")
        val second = server.addPlayer("SecondState")
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(
            PaperPlayerStateCodec(SimpleItemCodec),
            primaryThread = { true },
            playerDataPersistence = PaperPlayerDataPersistence { persisted.incrementAndGet() },
        )
        val snapshot = service.capture(first, 1_787_730_000_000)
        shouldThrow<IllegalArgumentException> { service.restoreAndVerify(second, snapshot) }
        persisted.get() shouldBe 0

        val offThread = PaperPlayerStateService(primaryThread = { false })
        shouldThrow<IllegalStateException> { offThread.capture(first, 1_787_730_000_000) }
    }

    "failed teleport never reports restoration or persists playerdata" {
        val server = paper.server
        val player = server.addPlayer("TeleportFailure")
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(
            PaperPlayerStateCodec(SimpleItemCodec),
            primaryThread = { true },
            playerDataPersistence = PaperPlayerDataPersistence { persisted.incrementAndGet() },
        )
        val snapshot = service.capture(player, 1_787_730_000_000)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        shouldThrow<IllegalStateException> { service.restoreAndVerify(player, snapshot) { _, _ -> false } }
        persisted.get() shouldBe 0
        player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
    }

    "unrestorable health fails instead of silently acknowledging a lossy restore" {
        val server = paper.server
        val player = server.addPlayer("HealthMismatch")
        val persisted = AtomicInteger()
        val service = PaperPlayerStateService(
            PaperPlayerStateCodec(SimpleItemCodec),
            primaryThread = { true },
            playerDataPersistence = PaperPlayerDataPersistence { persisted.incrementAndGet() },
        )
        val snapshot = service.capture(player, 1_787_730_000_000).copy(health = 30.0)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        shouldThrow<IllegalArgumentException> { service.restoreAndVerify(player, snapshot) }
        persisted.get() shouldBe 0
        player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
    }

    "mismatch diagnostics expose bounded field names rather than item contents" {
        val server = paper.server
        val player = server.addPlayer("MismatchState")
        val service = PaperPlayerStateService(
            PaperPlayerStateCodec(SimpleItemCodec),
            primaryThread = { true },
            playerDataPersistence = PaperPlayerDataPersistence {},
        )
        val snapshot = service.capture(player, 1_787_730_000_000)
        player.inventory.setItem(0, ItemStack.of(Material.NETHERITE_SWORD))
        service.mismatches(player, snapshot).shouldContainExactly("storage")
    }

    "durable restore applies a client-bound compass target without requiring a getter round trip" {
        val server = paper.server
        val world = server.addSimpleWorld("client-bound-compass")
        val player = server.addPlayer("CompassRestore")
        player.compassTarget = Location(world, 18.0, 75.0, -6.0)
        val persisted = AtomicInteger()
        val restoredTarget = AtomicReference<Location?>()
        val service =
            PaperPlayerStateService(
                primaryThread = { true },
                persistPlayerData = { persisted.incrementAndGet() },
                compassTargetRestorer = PaperCompassTargetRestorer { _, target -> restoredTarget.set(target.clone()) },
            )
        val snapshot = service.capture(player, 1_787_730_000_000)
        player.compassTarget = Location(world, -30.0, 70.0, 25.0)

        service.restoreNonInventoryStateAtCurrentLocationAndVerify(player, snapshot)

        restoredTarget.get()?.x shouldBe 18.0
        restoredTarget.get()?.y shouldBe 75.0
        restoredTarget.get()?.z shouldBe -6.0
        persisted.get() shouldBe 1
        service.nonInventoryStateMismatches(player, snapshot).shouldContainExactly("compassTarget")
    }

    "partial recovery preserves live items and can resolve an unavailable origin world explicitly" {
        val server = paper.server
        val fallback = server.addSimpleWorld("arena-fallback")
        val player = server.addPlayer("PartialState")
        player.teleport(Location(fallback, 4.0, 72.0, -3.0))
        player.foodLevel = 12
        val persisted = AtomicInteger()
        val service =
            PaperPlayerStateService(
                PaperPlayerStateCodec(SimpleItemCodec),
                primaryThread = { true },
                playerDataPersistence = PaperPlayerDataPersistence { persisted.incrementAndGet() },
            )
        val captured = service.capture(player, 1_787_730_000_000)
        val unavailable =
            captured.copy(
                location = captured.location.copy(worldId = UUID.randomUUID(), worldName = "missing-origin"),
                compassTarget = captured.compassTarget.copy(worldId = UUID.randomUUID(), worldName = "missing-origin"),
            )
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 2))
        player.foodLevel = 20

        service.restoreWithoutInventoryAndVerify(player, unavailable, fallbackWorld = fallback) { target, destination ->
            target.teleport(destination)
        }

        player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 2)
        player.foodLevel shouldBe 12
        player.world shouldBe fallback
        persisted.get() shouldBe 1
    }
}) {
    companion object {
        private class InventorySpy(private val real: Player, dropSlot: Int? = null) : Player by real {
            val calls = mutableListOf<String>()
            val writes = mutableMapOf<Int, ItemStack?>()
            var offHand: ItemStack? = null
            var cursor: ItemStack? = null

            private val observed = object : PlayerInventory by real.inventory {
                override fun setStorageContents(items: Array<out ItemStack?>) = error("Unexpected bulk storage write")
                override fun setArmorContents(items: Array<out ItemStack?>) = error("Unexpected bulk armor write")

                override fun setItem(index: Int, item: ItemStack?) {
                    calls += "slot $index"
                    writes[index] = item
                    if (index != dropSlot) real.inventory.setItem(index, item)
                }

                override fun setItemInOffHand(item: ItemStack?) {
                    calls += "offHand"
                    offHand = item
                    real.inventory.setItemInOffHand(item)
                }

                override fun setHeldItemSlot(slot: Int) {
                    calls += "held"
                    real.inventory.heldItemSlot = slot
                }
            }

            override fun getInventory(): PlayerInventory = observed

            override fun setItemOnCursor(item: ItemStack?) {
                calls += "cursor"
                cursor = item
                real.setItemOnCursor(item)
            }

            override fun closeInventory() {
                calls += "close"
                real.closeInventory()
            }

            override fun updateInventory() {
                calls += "sync"
                real.updateInventory()
            }
        }

        private object SimpleItemCodec : PaperItemStackBinaryCodec {
            override fun encodeItems(items: List<ItemStack?>): ByteArray = ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeInt(items.size)
                    items.forEach { item ->
                        val normalized = item?.takeUnless(ItemStack::isEmpty)
                        output.writeBoolean(normalized != null)
                        if (normalized != null) {
                            output.writeUTF(normalized.type.name)
                            output.writeInt(normalized.amount)
                        }
                    }
                }
                bytes.toByteArray()
            }

            override fun decodeItems(payload: ByteArray): List<ItemStack?> = DataInputStream(ByteArrayInputStream(payload)).use { input ->
                val count = input.readInt().also { require(it in 0..64) }
                List(count) {
                    if (!input.readBoolean()) null
                    else ItemStack.of(Material.valueOf(input.readUTF()), input.readInt())
                }.also { require(input.read() == -1) }
            }

            override fun encodeItem(item: ItemStack): ByteArray = encodeItems(listOf(item))

            override fun decodeItem(payload: ByteArray): ItemStack = requireNotNull(decodeItems(payload).single())
        }
    }
}
