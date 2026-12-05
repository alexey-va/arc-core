package ru.arc.config

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * One worker-side capture of explicitly named configuration files. Each path has its own byte
 * limit. A missing file stays missing in this snapshot; an unreadable or oversized file fails
 * capture. Parsers can reopen the captured bytes without touching the filesystem.
 */
class ConfigFileSnapshot private constructor(
    private val contents: Map<Path, ByteArray?>,
    val revision: Revision,
) {
    /** Returns null for a captured missing path. An undeclared path is a caller error. */
    fun open(path: Path): InputStream? = contents.getValue(path)?.let(::ByteArrayInputStream)

    /** Parses a required captured YAML with the ordinary Config parser, without disk I/O. */
    fun config(path: Path): Config {
        val bytes = requireNotNull(contents.getValue(path)) { "Missing configuration file: ${path.fileName}" }
        return Config(path.toAbsolutePath().parent, path.fileName.toString(), bytes.toString(Charsets.UTF_8))
    }

    /** Retains only sizes and fingerprints, so a deferred reload need not hold configuration bytes. */
    class Revision internal constructor(private val files: Map<Path, Pair<Int, ByteArray?>>) {
        /** Blocking, bounded worker read. Equal content is current even if it was replaced on disk. */
        fun firstChanged(): Path? = files.entries.firstOrNull { (path, entry) ->
            val (size, fingerprint) = entry
            val same = inspect(path) { attributes ->
                attributes.isRegularFile && attributes.size() == size.toLong() &&
                    readFile(path, size, keepBytes = false).fingerprint.contentEquals(fingerprint)
            } ?: (fingerprint == null)
            !same
        }?.key
    }

    companion object {
        fun capture(maxBytesByPath: Map<Path, Int>): ConfigFileSnapshot {
            val contents = linkedMapOf<Path, ByteArray?>()
            val fingerprints = linkedMapOf<Path, Pair<Int, ByteArray?>>()
            for ((path, limit) in maxBytesByPath) {
                require(limit > 0) { "Configuration file limit must be positive" }
                val file = inspect(path) { attributes ->
                    require(attributes.isRegularFile) { "Expected a regular configuration file: ${path.fileName}" }
                    require(attributes.size() <= limit) { "Configuration file exceeds $limit bytes: ${path.fileName}" }
                    readFile(path, attributes.size().toInt(), keepBytes = true)
                }
                contents[path] = file?.bytes
                fingerprints[path] = (file?.bytes?.size ?: -1) to file?.fingerprint
            }
            return ConfigFileSnapshot(contents, Revision(fingerprints))
        }

        private class ReadFile(val bytes: ByteArray?, val fingerprint: ByteArray)

        private inline fun <T> inspect(path: Path, read: (BasicFileAttributes) -> T): T? =
            try { read(Files.readAttributes(path, BasicFileAttributes::class.java)) }
            catch (_: NoSuchFileException) { null }

        private fun readFile(path: Path, size: Int, keepBytes: Boolean): ReadFile {
            val buffer = ByteArray(if (keepBytes) size else minOf(size, DEFAULT_BUFFER_SIZE))
            val digest = MessageDigest.getInstance("SHA-256")
            DataInputStream(Files.newInputStream(path)).use { input ->
                var read = 0
                while (read < size) {
                    val offset = if (keepBytes) read else 0
                    val count = minOf(size - read, buffer.size)
                    input.readFully(buffer, offset, count)
                    digest.update(buffer, offset, count)
                    read += count
                }
                require(input.read() == -1) { "Configuration file changed while being read: ${path.fileName}" }
            }
            return ReadFile(if (keepBytes) buffer else null, digest.digest())
        }
    }
}
