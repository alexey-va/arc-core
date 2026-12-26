package ru.arc.paper.menu

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component

/**
 * Opt-in heading faces in the RusCrafting pack, measured by [DialogTextLayout].
 * Use a single line with vertical clearance for [height] and keep the original
 * component for external titles and viewers without the pack.
 */
enum class DialogHeading(val font: Key, val height: Int) {
    H1(Key.key("arc:h1"), 24),
    H2(Key.key("arc:h2"), 16),
    H3(Key.key("arc:h3"), 12);

    /** Set the inherited face. Explicit fonts on children (e.g. icons) survive. */
    fun apply(text: Component): Component = text.font(font)
}
