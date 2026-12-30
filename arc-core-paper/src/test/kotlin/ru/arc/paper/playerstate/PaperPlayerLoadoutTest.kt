package ru.arc.paper.playerstate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import ru.arc.paper.testing.MockBukkitTestRuntime

class PaperPlayerLoadoutTest : FreeSpec({
    "both native player views batch all storage positions and never touch other equipment or crafting inputs" {
        MockBukkitTestRuntime.open().use { runtime ->
            val owner = runtime.addPlayer("Loadout")
            val inventory = owner.inventory
            for (type in listOf(InventoryType.CRAFTING, InventoryType.CREATIVE)) {
                val writes = mutableListOf<Int>()
                val view = mockk<InventoryView>()
                every { view.type } returns type
                every { view.topInventory.type } returns InventoryType.CRAFTING
                every { view.bottomInventory } returns inventory
                every { view.countSlots() } returns 46
                every { view.getInventory(any()) } returns inventory
                every { view.convertSlot(any()) } answers { firstArg<Int>().let { if (it >= 36) it - 36 else it } }
                every { view.setItem(any(), any()) } answers {
                    val raw = firstArg<Int>()
                    writes.add(raw)
                    inventory.setItem(view.convertSlot(raw), secondArg<ItemStack?>())
                }
                var syncs = 0
                val player = object : Player by owner {
                    override fun getOpenInventory() = view
                    override fun updateInventory() { syncs++ }
                }
                val storage = (0 until 36).associateWith { ItemStack.of(Material.STONE, it + 1) }
                inventory.setHelmet(ItemStack.of(Material.IRON_HELMET))
                inventory.setItemInOffHand(ItemStack.of(Material.SHIELD))
                inventory.heldItemSlot = 7
                player.setItemOnCursor(ItemStack.of(Material.REDSTONE))
                PaperPlayerLoadout.replace(player, storage)
                syncs shouldBe 1
                writes shouldBe (36..44).toList() + (9..35).toList()
                inventory.storageContents.toList() shouldBe storage.values.toList()
                (inventory.helmet?.isEmpty ?: true) shouldBe true
                inventory.itemInOffHand.isEmpty shouldBe true
                inventory.heldItemSlot shouldBe 7
                player.itemOnCursor.type shouldBe Material.REDSTONE
                writes.clear()
                PaperPlayerLoadout.replace(player, storage)
                syncs shouldBe 1
                writes.size shouldBe 0
                storage.getValue(0).amount = 32
                inventory.getItem(0)?.amount shouldBe 1
                shouldThrow<IllegalArgumentException> { PaperPlayerLoadout.replace(player, mapOf(41 to ItemStack.of(Material.DIRT))) }
                syncs shouldBe 1
                PaperPlayerLoadout.replace(player)
                writes.size shouldBe 36
                syncs shouldBe 2
                inventory.storageContents.all { it == null || it.isEmpty } shouldBe true
            }
        }
    }

    "a foreign window, inventory or slot mapping only writes the real player slot" {
        MockBukkitTestRuntime.open().use { runtime ->
            val inventory = runtime.addPlayer("Slots").inventory
            val foreign = runtime.addPlayer("Foreign").inventory
            val item = ItemStack.of(Material.EMERALD)
            val view = mockk<InventoryView>()
            every { view.type } returns InventoryType.CHEST
            PaperPlayerLoadout.writeSlot(inventory, view, 0, item)
            inventory.getItem(0) shouldBe item
            every { view.type } returns InventoryType.CRAFTING
            every { view.topInventory.type } returns InventoryType.CRAFTING
            every { view.bottomInventory } returns foreign
            PaperPlayerLoadout.writeSlot(inventory, view, 1, item)
            inventory.getItem(1) shouldBe item
            every { view.bottomInventory } returns inventory
            every { view.countSlots() } returns 46
            every { view.getInventory(38) } returns foreign
            PaperPlayerLoadout.writeSlot(inventory, view, 2, item)
            inventory.getItem(2) shouldBe item
            every { view.getInventory(39) } returns inventory
            every { view.convertSlot(39) } returns 8
            PaperPlayerLoadout.writeSlot(inventory, view, 3, item)
            inventory.getItem(3) shouldBe item
            every { view.countSlots() } returns 40
            PaperPlayerLoadout.writeSlot(inventory, view, 4, item)
            inventory.getItem(4) shouldBe item
            verify(exactly = 0) { view.setItem(any(), any()) }
            foreign.contents.all { it == null || it.isEmpty } shouldBe true
        }
    }

    "preparation never clears extra body or saddle slots absent from the escrow format" {
        MockBukkitTestRuntime.open().use { runtime ->
            val owner = runtime.addPlayer("Additional")
            val extra = ItemStack.of(Material.SADDLE)
            val inventory = object : PlayerInventory by owner.inventory {
                override fun getSize() = 43
                override fun getItem(index: Int): ItemStack? = if (index >= 41) extra else owner.inventory.getItem(index)
                override fun setItem(index: Int, item: ItemStack?) {
                    require(index < 41)
                    owner.inventory.setItem(index, item)
                }
            }
            val player = object : Player by owner { override fun getInventory(): PlayerInventory = inventory }
            owner.inventory.setItem(0, ItemStack.of(Material.DIAMOND))
            PaperPlayerLoadout.replace(player)
            (owner.inventory.getItem(0)?.isEmpty ?: true) shouldBe true
            inventory.getItem(41) shouldBe extra
            inventory.getItem(42) shouldBe extra
        }
    }
})
