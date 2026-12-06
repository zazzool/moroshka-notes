package app.moroshka.notes

/** Photo files keep their existing references; position markers survive older clients and backups. */
internal object InlineMedia {
    private val marker = Regex("^<!-- moroshka-photo: ([0-9a-f]{64}) -->[ \\t]*\\r?$")
    data class Position(val label: String, val line: Int)
    sealed class Part {
        data class Text(val text: String) : Part()
        data class Photo(val id: String) : Part()
        data class Attachment(val ref: AttachmentStore.Ref) : Part()
    }
    fun marker(id: String): String {
        require(id.matches(Regex("[0-9a-f]{64}")))
        return "<!-- moroshka-photo: $id -->"
    }
    fun withoutMarker(text: String, id: String): String {
        val indexes = MarkdownMetadata.proseLines(text).filter { marker.matchEntire(it.second)?.groupValues?.get(1) == id }.map { it.first }.toSet()
        return text.split('\n').filterIndexed { index, _ -> index !in indexes }.joinToString("\n")
    }
    fun positions(text: String, id: String): List<Position> = positionsIn(withoutMarker(text, id), id)
    private fun positionsIn(clean: String, id: String): List<Position> {
        val lines = clean.split('\n')
        val prose = MarkdownMetadata.proseLines(clean).map { it.first }.toSet()
        val heading = lines.indices.firstOrNull { it in prose && lines[it].matches(Regex("^ {0,3}# .+")) }
        val start = if (heading == null) {
            if (lines.firstOrNull() == "<!-- moroshka:completed -->" && lines.getOrNull(1)?.isBlank() == true) 2 else 0
        } else heading + 1
        val result = mutableListOf(Position(if (heading == null) "В начале текста" else "Сразу после заголовка", start))
        for (i in start until lines.size) {
            if (result.size >= 32) break
            val line = lines[i].trim()
            if (i !in prose || line.isBlank() || line.startsWith("<!--") || CaptureLocation.coordinateLine.matches(line)) continue
            if (i + 1 < lines.size && lines[i + 1].isNotBlank()) continue
            result.add(Position("После: " + line.take(55), i + 1))
        }
        var end = lines.indices.firstOrNull { it in prose && CaptureLocation.coordinateLine.matches(lines[it].trim()) } ?: lines.size
        fun safe(index: Int): Boolean {
            val candidate = lines.toMutableList().apply { add(index, marker(id)) }.joinToString("\n")
            return MarkdownMetadata.proseLines(candidate).any { it.first == index }
        }
        while (end > 0 && !safe(end)) end--
        result.add(Position("В конце текста", end))
        return result.filter { safe(it.line) }.distinctBy { it.line }
    }
    fun move(text: String, id: String, line: Int): String {
        val clean = withoutMarker(text, id)
        val lines = clean.split('\n').toMutableList()
        require(line in 0..lines.size)
        lines.add(line, marker(id))
        return lines.joinToString("\n")
    }
    fun append(text: String, id: String): String {
        val choices = positions(text, id)
        return move(text, id, choices.last().line)
    }
    private fun withoutAttachment(text: String, ref: AttachmentStore.Ref): String {
        val declaration = AttachmentStore.declaration(ref.id, ref.name)
        val index = MarkdownMetadata.proseLines(text).firstOrNull { it.second.trim() == declaration }?.first ?: return text
        return text.split('\n').filterIndexed { i, _ -> i != index }.joinToString("\n")
    }
    fun attachmentPositions(text: String, ref: AttachmentStore.Ref) = positionsIn(withoutAttachment(text, ref), ref.id)
    fun moveAttachment(text: String, ref: AttachmentStore.Ref, line: Int): String {
        val lines = withoutAttachment(text, ref).split('\n').toMutableList()
        require(line in 0..lines.size)
        lines.add(line, AttachmentStore.declaration(ref.id, ref.name))
        return lines.joinToString("\n")
    }
    fun parts(text: String, ids: List<String>, attachments: List<AttachmentStore.Ref> = emptyList()): List<Part> {
        val known = ids.toSet()
        var lines = text.split('\n').toMutableList()
        val prose = MarkdownMetadata.proseLines(text).map { it.first }.toSet()
        val marked = lines.mapIndexedNotNull { index, line ->
            if (index in prose) marker.matchEntire(line)?.groupValues?.get(1) else null
        }.filter { it in known }.toSet()
        // Pre-marker photos remain visible in the body without changing their source.
        val missing = ids.filter { it !in marked }.distinct()
        if (missing.isNotEmpty()) {
            val heading = lines.indices.firstOrNull { it in prose && lines[it].matches(Regex("^ {0,3}# .+")) }
            val index = if (heading == null) 0 else heading + 1
            lines.addAll(index, missing.map(::marker))
        }
        val prepared = lines.joinToString("\n")
        val prose2 = MarkdownMetadata.proseLines(prepared).map { it.first }.toSet()
        val result = mutableListOf<Part>()
        val buffer = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        fun flush() { if (buffer.isNotEmpty()) { result.add(Part.Text(buffer.joinToString("\n"))); buffer.clear() } }
        for ((index, line) in lines.withIndex()) {
            val match = if (index in prose2) marker.matchEntire(line) else null
            val asset = if (index in prose2) attachments.firstOrNull { line.trim() == AttachmentStore.declaration(it.id, it.name) } else null
            when {
                match != null -> {
                    val id = match.groupValues[1]
                    if (id in known && seen.add(id)) { flush(); result.add(Part.Photo(id)) }
                }
                asset != null -> { flush(); result.add(Part.Attachment(asset)) }
                else -> buffer.add(line)
            }
        }
        flush()
        if (result.none { it is Part.Text }) result.add(0, Part.Text(""))
        return result
    }
}
