package ru.arc.paper.chunk

import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.World
import java.util.Collections

/**
 * One loaded-only snapshot request. Submit [step] to the caller's owning-thread budget
 * with its lifecycle and request fences. Each step visits at most one chunk coordinate.
 * Unloaded chunks are absent from [snapshots]; a failed native capture fails the request.
 * The caller supplies the complete finite set of keys from [Chunk.getChunkKey] and keeps
 * the array unchanged until completion.
 */
class PaperChunkSnapshotCapture(
    private val world: World,
    private val chunkKeys: LongArray,
    private val includeHeightMap: Boolean = false,
    private val includeLightData: Boolean = true,
) {
    private val captured = HashMap<Long, ChunkSnapshot>()
    private var next = 0

    /** Run only on the owning Paper thread. Returns true when every coordinate has been visited. */
    fun step(): Boolean {
        if (next == chunkKeys.size) return true
        val key = chunkKeys[next]
        val x = key.toInt()
        val z = (key shr 32).toInt()
        if (world.isChunkLoaded(x, z)) {
            val chunk = world.getChunkAt(x, z)
            captured[key] = if (includeLightData) chunk.getChunkSnapshot(includeHeightMap, false, false)
            else chunk.getChunkSnapshot(includeHeightMap, false, false, false)
        }
        next++
        return next == chunkKeys.size
    }

    /** Publish only after successful queue completion. The read-only view can be read on a worker. */
    fun snapshots(): Map<Long, ChunkSnapshot> {
        check(next == chunkKeys.size) { "Chunk snapshot capture is incomplete" }
        return Collections.unmodifiableMap(captured)
    }
}
