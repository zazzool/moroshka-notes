package app.moroshka.notes

/** Portable per-note metadata, stored in the Markdown rather than a database. */
internal object NoteInfo {
    data class Data(val created: Long = 0, val pinned: Boolean = false, val favorite: Boolean = false)
    private val prefix = Regex("^((?:!\\[Фото]\\(moroshka-media:[0-9a-f]{64}\\)\\n)+\\n)?(<!-- moroshka:completed -->\\n\\n)?")
    private val marker = Regex("^<!-- moroshka-note: created=(0|[1-9]\\d{0,15}) pinned=([01]) favorite=([01]) -->\\n\\n")
    fun get(text: String): Data {
        val at = prefix.find(text)!!.value.length
        val match = marker.find(text.substring(at)) ?: return Data()
        val created = match.groupValues[1].toLongOrNull()?.takeIf { it <= 253_402_300_799_999L } ?: return Data()
        return Data(created, match.groupValues[2] == "1", match.groupValues[3] == "1")
    }
    fun has(text: String): Boolean {
        val at = prefix.find(text)!!.value.length
        val match = marker.find(text.substring(at)) ?: return false
        return match.groupValues[1].toLongOrNull()?.let { it <= 253_402_300_799_999L } == true
    }
    fun strip(text: String): String {
        val at = prefix.find(text)!!.value.length
        val match = marker.find(text.substring(at)) ?: return text
        if (match.groupValues[1].toLongOrNull()?.let { it <= 253_402_300_799_999L } != true) return text
        return text.removeRange(at, at + match.value.length)
    }
    fun put(text: String, data: Data): String {
        require(data.created >= 0 && data.created <= 253_402_300_799_999L)
        val clean = strip(text)
        val at = prefix.find(clean)!!.value.length
        val value = "<!-- moroshka-note: created=${data.created} pinned=${if (data.pinned) 1 else 0} favorite=${if (data.favorite) 1 else 0} -->\n\n"
        return clean.substring(0, at) + value + clean.substring(at)
    }
}
