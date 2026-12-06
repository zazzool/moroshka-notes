package app.moroshka.notes

/** Promote the first line to a heading without losing long or specially formatted input. */
internal object CaptureText {
    private val structural = Regex("^(?:[-*+]\\s|\\d+[.)]\\s|>|`{3,}|~{3,}|!\\[|<)")
    private fun plain(value: String) = !structural.containsMatchIn(value)
    fun compose(draft: String, fallback: String = "Новая заметка"): String {
        val first = draft.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val title = first.removePrefix("# ").take(80).trim().ifBlank { fallback }
        if (first.isEmpty()) return "# $title\n\n$draft"
        val lines = draft.split('\n').toMutableList()
        val index = lines.indexOfFirst { it.isNotBlank() }
        if ((first == title && plain(first)) || first == "# $title") {
            lines.removeAt(index)
            // Tags in headings are not indexed; retain them in the body as tags.
            val bodyTags = MarkdownMetadata.tags(lines.joinToString("\n")).map { it.lowercase() }.toSet()
            val missing = MarkdownMetadata.tags(title).filter { it.lowercase() !in bodyTags }
            if (missing.isNotEmpty()) {
                if (lines.any { it.isNotBlank() }) lines.add("")
                lines.add(missing.joinToString(" ") { "#$it" })
            }
        }
        return "# $title\n\n" + lines.joinToString("\n")
    }

    /** Suppress only the exact old quick-capture duplication in the rendered view. */
    fun display(text: String): String {
        val lines = text.split('\n').toMutableList()
        if (lines.size < 3) return text
        val heading = Regex("^# (.+)$").matchEntire(lines[0])?.groupValues?.get(1) ?: return text
        var index = 1
        var blank = false
        while (index < lines.size && (lines[index].isBlank() || lines[index].matches(Regex("^<!-- moroshka-photo: [0-9a-f]{64} -->$")))) {
            blank = blank || lines[index].isBlank()
            index++
        }
        if (!blank || index >= lines.size || lines[index].trim() != heading || !plain(heading)) return text
        lines.removeAt(index)
        val existing = MarkdownMetadata.tags(lines.drop(1).joinToString("\n")).map { it.lowercase() }.toSet()
        val missing = MarkdownMetadata.tags(heading).filter { it.lowercase() !in existing }
        if (missing.isNotEmpty()) lines.add(index, missing.joinToString(" ") { "#$it" })
        return lines.joinToString("\n")
    }
}
