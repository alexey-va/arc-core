package ru.arc.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files

class ConfigTest : FreeSpec({
    "Config" - {
        "failed reads must not replace a shared file with one plugin's defaults" {
            val root = Files.createTempDirectory("arc-core-invalid-merge")
            val resource = "config/merge-defaults.yml"
            val target = root.resolve(resource)
            Files.createDirectories(target.parent)
            for (invalid in listOf("menus: [unterminated", "- existing\n- operator\n", "existing scalar\n", "", "  \t\n", "# operator\n", "null\n")) {
                Files.writeString(target, invalid)
                shouldThrow<Exception> { Config.loadWithBundledDefaults(root, resource) }
                Files.readString(target) shouldBe invalid
            }
        }

        "missing bundled defaults must not leave a placeholder on first installation" {
            val root = Files.createTempDirectory("arc-core-no-defaults")
            val resource = "config/missing-catalog.yml"
            shouldThrow<IllegalArgumentException> { Config.loadWithBundledDefaults(root, resource) }
            Files.exists(root.resolve(resource)) shouldBe false
        }

        "a filtered catalog stays private across initial installation and subsequent updates" {
            val root = Files.createTempDirectory("arc-core-catalog-merge")
            val resource = "config/merge-defaults.yml"
            val target = root.resolve(resource)
            Config.loadWithBundledDefaults(root, resource).exists("feature") shouldBe true
            Files.writeString(target, "operator: keep\nfeature: {enabled: false}\n")
            val view = Config.loadWithBundledDefaults(root, resource)
            view.boolean("feature.enabled", true) shouldBe false
            view.removeKey("operator")
            val saved = Files.readString(target)
            val next = Config.loadWithBundledDefaults(root, resource)
            next.stringOrNull("operator") shouldBe "keep"
            next.stringOrNull("new-section.message") shouldBe "Added safely"
            Files.readString(target) shouldBe saved
        }

        "section lookups preserve key order and scalar presence across reloads" {
            val dir = Files.createTempDirectory("arc-core-section")
            val yaml = dir.resolve("nested.yml")
            Files.writeString(yaml, """
                menus:
                  second: {rows: [1, 2]}
                  first: {}
                  42: []
                  blank:
                  disabled: false
            """.trimIndent())
            val config = ConfigManager.of(dir, "nested.yml")
            val keys = config.keys("menus")
            keys.toList() shouldBe listOf("second", "first", "42", "blank", "disabled")
            config.keys("menus.second").toList() shouldBe listOf("rows")
            config.keys("menus.second.rows") shouldBe emptySet()
            keys.forEach { config.exists("menus.$it") shouldBe true }
            config.exists("menus.second.rows") shouldBe true
            config.exists("menus.disabled.child") shouldBe false
            config.exists("menus.missing") shouldBe false
            Files.writeString(yaml, "menus: {third: 3}")
            config.load()
            config.keys("menus") shouldBe setOf("third")
            config.exists("menus.second") shouldBe false
            keys.first() shouldBe "second"
        }

        "should read int and string from yaml" {
            val dir = Files.createTempDirectory("arc-core-config")
            val yaml = dir.resolve("test.yml")
            Files.writeString(
                yaml,
                """
                server-name: proxy-test
                nested:
                  count: 42
                """.trimIndent(),
            )
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "test.yml")
            config.load()

            config.string("server-name", "default") shouldBe "proxy-test"
            config.int("nested.count", 0) shouldBe 42
        }

        "should inject missing keys with defaults" {
            val dir = Files.createTempDirectory("arc-core-config-defaults")
            val yaml = dir.resolve("empty.yml")
            Files.writeString(yaml, "{}\n")

            ConfigManager.clear()
            val config = ConfigManager.of(dir, "empty.yml")

            config.boolean("feature.enabled", true) shouldBe true
            config.string("feature.name", "ProxyARC") shouldBe "ProxyARC"
            config.exists("feature.enabled") shouldBe true
            config.exists("feature.name") shouldBe true
        }

        "should preserve yaml comments after reload" {
            val dir = Files.createTempDirectory("arc-core-config-comments")
            val yaml = dir.resolve("comments.yml")
            Files.writeString(
                yaml,
                """
                # header comment
                key: value
                """.trimIndent(),
            )
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "comments.yml")
            config.load()
            config.string("key", "") shouldBe "value"
            config.save()
            config.load()

            Files.readString(yaml) shouldContain "header comment"
        }

        "should load synthetic emoji yaml fixture" {
            val dir = Files.createTempDirectory("arc-core-config-emoji")
            val resource =
                java.util.Objects.requireNonNull(
                    javaClass.classLoader.getResourceAsStream("config/config-emoji.yml"),
                ) { "config/config-emoji.yml fixture missing" }
            resource.use { Files.copy(it, dir.resolve("config.yml")) }
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "config.yml")
            config.load()
            config.string("message") shouldBe "Готово 💰"
        }

        "should load emoji when its high surrogate lands on the SnakeYAML buffer edge" {
            val dir = Files.createTempDirectory("arc-core-config-surrogate-boundary")
            val yaml = dir.resolve("boundary.yml")
            val prefix = "main-server: true\nvalue: '"
            val emoji = "\uD83D\uDCB2"
            val filler = "a".repeat(1024 - prefix.length)
            val content = "$prefix$filler$emoji'\n"
            content.indexOf(emoji.first()) shouldBe 1024
            Files.writeString(yaml, content)
            ConfigManager.clear()

            val config = ConfigManager.of(dir, "boundary.yml")

            config.bool("main-server", false) shouldBe true
            config.string("value") shouldBe filler + emoji
        }

        "should merge a bundled yaml whose emoji splits the SnakeYAML reader buffer" {
            val dir = Files.createTempDirectory("arc-core-config-bundled-surrogate-boundary")
            val resource = "config/generated-surrogate-boundary.yml"
            val prefix = "main-server: true\nvalue: '"
            val emoji = "\uD83D\uDCB2"
            val filler = "a".repeat(1024 - prefix.length)
            val content = "$prefix$filler$emoji'\n"
            content.indexOf(emoji.first()) shouldBe 1024

            val thread = Thread.currentThread()
            val parent = checkNotNull(thread.contextClassLoader)
            val resourceClassLoader = object : ClassLoader(parent) {
                override fun getResourceAsStream(name: String): java.io.InputStream? =
                    if (name == resource) content.byteInputStream(Charsets.UTF_8) else super.getResourceAsStream(name)
            }
            val previousClassLoader = thread.contextClassLoader
            thread.contextClassLoader = resourceClassLoader
            ConfigManager.clear()
            try {
                val config = ConfigManager.of(dir, "merged.yml")

                config.mergeMissingFromBundled(resource) shouldBe true
                config.boolean("main-server", false) shouldBe true
                config.string("value") shouldBe filler + emoji
            } finally {
                thread.contextClassLoader = previousClassLoader
                ConfigManager.clear()
            }
        }

        "should atomically persist a validated structured subtree" {
            val dir = Files.createTempDirectory("arc-core-config-structured")
            val yaml = dir.resolve("structured.yml")
            Files.writeString(yaml, "content: {}\n")
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "structured.yml")

            config.setStructured(
                "content.reward",
                mapOf(
                    "material" to "DIAMOND",
                    "amount" to 3,
                    "lore" to listOf("<gray>One", "<gold>Two"),
                    "customData" to mapOf("arc:key" to "reward"),
                ),
            )
            config.saveStrict()
            config.reload()

            config.string("content.reward.material") shouldBe "DIAMOND"
            config.int("content.reward.amount") shouldBe 3
            config.stringList("content.reward.lore") shouldBe listOf("<gray>One", "<gold>Two")
            config.string("content.reward.customData.arc:key") shouldBe "reward"
            Files
                .list(dir)
                .use { stream -> stream.noneMatch { it.fileName.toString().endsWith(".tmp") } } shouldBe true
        }

        "should reject unsupported structured values" {
            val dir = Files.createTempDirectory("arc-core-config-unsupported")
            Files.writeString(dir.resolve("test.yml"), "{}\n")
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "test.yml")

            runCatching {
                config.setStructured("bad", java.math.BigDecimal.ONE)
            }.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()
        }

        "should merge new bundled keys without replacing operator values" {
            val dir = Files.createTempDirectory("arc-core-config-merge")
            val yaml = dir.resolve("module.yml")
            Files.writeString(
                yaml,
                """
                feature:
                  enabled: false
                  operator-note: keep-me
                list:
                  - operator-value
                unknown:
                  nested: 42
                """.trimIndent() + "\n",
            )
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "module.yml")

            config.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe true
            config.boolean("feature.enabled", true) shouldBe false
            config.string("feature.operator-note") shouldBe "keep-me"
            config.string("feature.title") shouldBe "Bundled title"
            config.stringList("list") shouldBe listOf("operator-value")
            config.int("unknown.nested") shouldBe 42
            config.string("new-section.message") shouldBe "Added safely"

            val afterFirstMerge = Files.readString(yaml)
            config.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe false
            Files.readString(yaml) shouldBe afterFirstMerge

            ConfigManager.clear()
            val reloaded = ConfigManager.of(dir, "module.yml")
            reloaded.boolean("feature.enabled", true) shouldBe false
            reloaded.string("feature.title") shouldBe "Bundled title"
            reloaded.string("new-section.message") shouldBe "Added safely"
        }

        "merging defaults keeps commented flow mappings in a block list readable" {
            val dir = Files.createTempDirectory("arc-core-config-flow-comments")
            val file = dir.resolve("module.yml")
            Files.writeString(
                file,
                """
                display:
                  props:
                    # First group
                    - {item: 'demo:lamp', x: 1.5}
                    - {item: 'demo:lamp', x: 2.5}
                    # Second group
                    - {item: 'demo:bell', x: 3.5}
                """.trimIndent(),
            )
            val config = Config(dir, "module.yml")
            val props = config.list<Map<String, Any>>("display.props")
            props.size shouldBe 3

            config.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe true

            val saved = Files.readString(file)
            val reloaded = Config(dir, "module.yml", saved)
            reloaded.list<Map<String, Any>>("display.props") shouldBe props
            reloaded.stringOrNull("new-section.message") shouldBe "Added safely"
            saved shouldContain "# First group"
            saved shouldContain "# Second group"
            reloaded.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe false
            Files.readString(file) shouldBe saved
        }

        "saving nested flow collections preserves empty values, existing notes and ordinary list items" {
            val dir = Files.createTempDirectory("arc-core-config-flow-save")
            val file = dir.resolve("module.yml")
            Files.writeString(
                file,
                """
                layout:
                  items:
                    # Empty mapping
                    - {} # Operator note

                    # Empty sequence
                    - []
                    # Pair
                    - [1, 2]
                    - {ordinary: true}
                    # Block mapping
                    - key: value
                """.trimIndent(),
            )
            var config = Config(dir, "module.yml")
            val expected = config.map
            config.list<Any>("layout.items").size shouldBe 5
            repeat(2) {
                config.saveStrict()
                val saved = Files.readString(file)
                config = Config(dir, "module.yml", saved)
                config.map shouldBe expected
                for (note in listOf("Empty mapping", "Operator note", "Empty sequence", "Pair", "Block mapping")) {
                    saved shouldContain "# $note"
                }
                saved shouldContain "- {ordinary: true}"
            }
        }

        "should preserve paired MiniMessage hex tags while merging bundled defaults" {
            val dir = Files.createTempDirectory("arc-core-config-merge-minimessage")
            val yaml = dir.resolve("module.yml")
            val title = "<#92bed8>Пользовательский вызов</#92bed8>"
            Files.writeString(
                yaml,
                """
                feature:
                  enabled: false
                  title: '$title'
                """.trimIndent() + "\n",
            )
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "module.yml")

            config.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe true
            config.string("feature.title") shouldBe "<color:#92bed8>Пользовательский вызов</color>"

            ConfigManager.clear()
            ConfigManager.of(dir, "module.yml").string("feature.title") shouldBe
                "<color:#92bed8>Пользовательский вызов</color>"
        }

        "should preserve an explicit type conflict for feature validation" {
            val dir = Files.createTempDirectory("arc-core-config-merge-conflict")
            val yaml = dir.resolve("module.yml")
            Files.writeString(yaml, "feature: operator-scalar\n")
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "module.yml")

            config.mergeMissingFromBundled("config/merge-defaults.yml") shouldBe true
            config.string("feature") shouldBe "operator-scalar"
            config.stringOrNull("feature.title") shouldBe null
            config.string("new-section.message") shouldBe "Added safely"
        }

        "should exclude operator-owned root sections from an additive merge" {
            val dir = Files.createTempDirectory("arc-core-config-merge-excluded")
            val yaml = dir.resolve("module.yml")
            Files.writeString(
                yaml,
                """
                feature:
                  enabled: false
                """.trimIndent() + "\n",
            )
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "module.yml")

            config.mergeMissingFromBundled(
                "config/merge-defaults.yml",
                excludedRootKeys = setOf("feature", "excluded-section"),
            ) shouldBe true
            config.boolean("feature.enabled", true) shouldBe false
            config.stringOrNull("feature.title") shouldBe null
            config.exists("excluded-section") shouldBe false
            config.string("new-section.message") shouldBe "Added safely"
            val afterFirstMerge = Files.readString(yaml)
            config.mergeMissingFromBundled(
                "config/merge-defaults.yml",
                excludedRootKeys = setOf("feature", "excluded-section"),
            ) shouldBe false
            Files.readString(yaml) shouldBe afterFirstMerge
        }

        "should fail without mutating the file when bundled defaults are missing" {
            val dir = Files.createTempDirectory("arc-core-config-merge-missing")
            val yaml = dir.resolve("module.yml")
            Files.writeString(yaml, "feature: true\n")
            ConfigManager.clear()
            val config = ConfigManager.of(dir, "module.yml")

            runCatching {
                config.mergeMissingFromBundled("config/not-packaged.yml")
            }.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()
            Files.readString(yaml) shouldBe "feature: true\n"
        }
    }
})
