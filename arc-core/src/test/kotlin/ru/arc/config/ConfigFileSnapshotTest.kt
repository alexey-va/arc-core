package ru.arc.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class ConfigFileSnapshotTest : FreeSpec({
    "parsers see only captured bytes and the revision detects edits, creation and deletion" {
        val root = Files.createTempDirectory("config-file-snapshot")
        try {
            val settings = root.resolve("settings.yml")
            val optional = root.resolve("local.yml")
            val source = "value: original\n"
            Files.writeString(settings, source)
            val snapshot = ConfigFileSnapshot.capture(mapOf(settings to source.length, optional to 128))
            Files.writeString(settings, "value: changed!\n")
            snapshot.revision.firstChanged() shouldBe settings
            snapshot.config(settings).string("value", "") shouldBe "original"
            Files.writeString(settings, source)
            snapshot.revision.firstChanged() shouldBe null
            Files.createFile(optional)
            snapshot.revision.firstChanged() shouldBe optional
            snapshot.open(optional) shouldBe null
            Files.delete(optional)
            Files.delete(settings)
            snapshot.revision.firstChanged() shouldBe settings
            snapshot.open(settings)!!.use { it.readBytes().decodeToString() } shouldBe source
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "oversized files, non-files, undeclared inputs and invalid limits are rejected" {
        val root = Files.createTempDirectory("config-file-limits")
        try {
            val path = Files.writeString(root.resolve("one"), "ab")
            shouldThrow<IllegalArgumentException> { ConfigFileSnapshot.capture(mapOf(path to 1)) }
            shouldThrow<IllegalArgumentException> { ConfigFileSnapshot.capture(mapOf(path to 0)) }
            shouldThrow<IllegalArgumentException> { ConfigFileSnapshot.capture(mapOf(root to 16)) }
            val snapshot = ConfigFileSnapshot.capture(mapOf(path to 2))
            shouldThrow<NoSuchElementException> { snapshot.open(root.resolve("unknown")) }
            Files.writeString(path, "abc")
            snapshot.revision.firstChanged() shouldBe path
        } finally {
            root.toFile().deleteRecursively()
        }
    }
})
