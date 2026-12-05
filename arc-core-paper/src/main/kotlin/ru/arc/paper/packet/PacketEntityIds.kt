@file:Suppress("DEPRECATION")

package ru.arc.paper.packet

import org.bukkit.Bukkit
import org.bukkit.UnsafeValues
import org.bukkit.World
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

private val allocator = resolvePacketEntityIdAllocator(UnsafeValues::class.java)

/** Allocate on the owning thread in the spawn world. Paper 26.3 checks that world's live IDs. */
internal fun nextPacketEntityId(world: World): Int = allocator.invokeExact(Bukkit.getUnsafe(), world) as Int

internal fun resolvePacketEntityIdAllocator(unsafeType: Class<*>): MethodHandle {
    val lookup = MethodHandles.publicLookup()
    val signature = MethodType.methodType(Int::class.java)
    return try {
        lookup.findVirtual(unsafeType, "nextEntityId", signature.appendParameterTypes(World::class.java))
    } catch (_: NoSuchMethodException) {
        val legacy = lookup.findVirtual(unsafeType, "nextEntityId", signature)
        MethodHandles.dropArguments(legacy, 1, World::class.java)
    }
}
