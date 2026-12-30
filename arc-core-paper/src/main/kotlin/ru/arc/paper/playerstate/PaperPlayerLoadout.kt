package ru.arc.paper.playerstate

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory

/** Primary-thread changes to the slots covered by [PaperPlayerStateSnapshot].
 * The caller still owns escrow. Extra equipment slots, cursor and selection are not part of this operation.
 */
object PaperPlayerLoadout {
    /** Replace a saved loadout with the given storage items (empty by default), clearing armour and offhand. */
    fun replace(player: Player, storage: Map<Int, ItemStack> = emptyMap()) {
        check(Bukkit.isPrimaryThread()) { "Player loadout changes require the primary thread" }
        require(storage.keys.all { it in 0 until PaperPlayerStateSnapshot.STORAGE_SLOT_COUNT })
        val inventory = player.inventory
        val view = player.openInventory
        var changed = false
        for (slot in 0 until PaperPlayerStateSnapshot.STORAGE_SLOT_COUNT + PaperPlayerStateSnapshot.ARMOR_SLOT_COUNT) {
            val item = storage[slot]?.takeUnless(ItemStack::isEmpty)
            if (inventory.getItem(slot)?.takeUnless(ItemStack::isEmpty) == item) continue
            writeSlot(inventory, view, slot, item?.clone())
            changed = true
        }
        if (!inventory.itemInOffHand.isEmpty) {
            inventory.setItemInOffHand(ItemStack.empty())
            changed = true
        }
        if (changed) player.updateInventory()
    }

    // A closing view can have no top inventory. Only write through a complete player grid.
    private fun isPlayerGrid(top: Inventory?): Boolean = top?.type == InventoryType.CRAFTING

    /**
     * Paper's PlayerInventory.setItem sends a packet per write. In the player's own crafting view
     * the public view setter changes the backing slot directly. The caller must sync once after
     * the batch. Never address a foreign window, crafting input, armour or future equipment by raw ID.
     */
    internal fun writeSlot(inventory: PlayerInventory, view: InventoryView, slot: Int, item: ItemStack?) {
        if (slot in 0 until PaperPlayerStateSnapshot.STORAGE_SLOT_COUNT &&
            (view.type == InventoryType.CRAFTING || view.type == InventoryType.CREATIVE) &&
            view.bottomInventory === inventory && isPlayerGrid(view.topInventory)
        ) {
            val raw = if (slot < 9) slot + 36 else slot
            if (raw < view.countSlots() && view.getInventory(raw) === inventory && view.convertSlot(raw) == slot) {
                view.setItem(raw, item)
                return
            }
        }
        inventory.setItem(slot, item)
    }
}
