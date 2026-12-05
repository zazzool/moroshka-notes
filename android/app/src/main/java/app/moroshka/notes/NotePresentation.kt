package app.moroshka.notes

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View

/** A portable, reversible marker in the Markdown itself, including backups and sync. */
internal object NoteState {
    private const val marker = "<!-- moroshka:completed -->\n\n"
    private val photos = Regex("^(?:!\\[Фото]\\(moroshka-media:[0-9a-f]{64}\\)\\n)+\\n")
    private fun position(text: String) = photos.find(text)?.range?.last?.plus(1) ?: 0
    fun completed(text: String) = text.startsWith(marker, position(text))
    fun display(text: String): String {
        val at = position(text)
        return if (text.startsWith(marker, at)) text.removeRange(at, at + marker.length) else text
    }
    fun setCompleted(text: String, completed: Boolean): String {
        val original = display(text)
        val at = position(original)
        return if (completed) original.substring(0, at) + marker + original.substring(at) else original
    }
}

/** Read-only rendering; never changes the stored Markdown. */
internal object NotePresentation {
    private val inline = Regex("\\[\\[([^]\\n]+)]]|\\[([^]\\n]+)]\\((https?://[^\\s)]+)\\)|(?<!\\S)#([\\p{L}\\p{N}_][\\p{L}\\p{N}_-]{0,39})|\\*\\*([^*\\n]+)\\*\\*|`([^`\\n]+)`|(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)|~~([^~\\n]+)~~")
    private val heading = Regex("^ {0,3}(#{1,6})[ \\t]+(.+?)\\s*$")
    private val coordinates = Regex("Место записи: (-?\\d{1,2}\\.\\d{6}), (-?\\d{1,3}\\.\\d{6})")
    private val importPath = Regex("^<!-- moroshka-import-path-base64: [A-Za-z0-9+/=]+ -->$")
    private val keepMetadata = Regex("^<!-- moroshka-(?:keep|evernote)-json-base64: [A-Za-z0-9+/=]+ -->$")
    fun locations(markdown: String): List<String> = MarkdownMetadata.proseLines(markdown).mapNotNull { (_, line) ->
        coordinates.matchEntire(line.trim())?.let { it.groupValues[1] + "," + it.groupValues[2] }
    }.distinct()
    fun render(markdown: String, color: Int, addresses: Map<String, String> = emptyMap(), onLink: (String, String) -> Unit): CharSequence {
        val out = SpannableStringBuilder()
        var fence: String? = null
        fun link(text: String, kind: String, value: String) {
            val start = out.length; out.append(text)
            out.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = onLink(kind, value)
                override fun updateDrawState(ds: TextPaint) { ds.color = color; ds.isUnderlineText = true }
            }, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val lines = NoteState.display(PhotoStore.strip(markdown)).split('\n')
        for ((index, raw) in lines.withIndex()) {
            if ((index == 0 && raw.matches(importPath)) || (index == 1 && raw.matches(keepMetadata))) continue
            val trimmed = raw.trimStart()
            val open = Regex("^(`{3,}|~{3,})").find(trimmed)?.value
            if (open != null) {
                if (fence == null) { fence = open; continue }
                if (open.first() == fence.first() && open.length >= fence.length && trimmed.removePrefix(open).isBlank()) { fence = null; continue }
            }
            if (index > 0 && out.isNotEmpty()) out.append('\n')
            val start = out.length
            if (fence != null) { out.append(raw); out.setSpan(android.text.style.TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); continue }
            val h = heading.matchEntire(raw)
            val line = h?.groupValues?.get(2) ?: raw
            val place = coordinates.matchEntire(line.trim())
            if (place != null) {
                val location = place.groupValues[1] + "," + place.groupValues[2]
                link("📍 " + (addresses[location] ?: "Открыть место на карте · " + location.replace(",", ", ")), "geo", location)
            } else {
                val prefix = Regex("^(\\s*)[-*] \\[([ xX])] ").find(line)
                val body = if (prefix != null) { out.append(if (prefix.groupValues[2] == " ") "☐ " else "☑ "); line.substring(prefix.range.last + 1) }
                    else line.replaceFirst(Regex("^(\\s*)[-*] "), "$1• ")
                var cursor = 0
                for (match in inline.findAll(body)) {
                    out.append(body.substring(cursor, match.range.first))
                    when {
                        match.groupValues[1].isNotEmpty() -> link(match.groupValues[1].substringAfter('|', match.groupValues[1]), "note", match.groupValues[1].substringBefore('|').substringBefore('#').trim())
                        match.groupValues[2].isNotEmpty() -> link(match.groupValues[2], "url", match.groupValues[3])
                        match.groupValues[4].isNotEmpty() -> link("#" + match.groupValues[4], "tag", match.groupValues[4])
                        match.groupValues[5].isNotEmpty() -> { val b=out.length; out.append(match.groupValues[5]); out.setSpan(StyleSpan(Typeface.BOLD), b, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                        match.groupValues[6].isNotEmpty() -> { val b=out.length; out.append(match.groupValues[6]); out.setSpan(android.text.style.TypefaceSpan("monospace"), b, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                        match.groupValues[7].isNotEmpty() -> { val b=out.length; out.append(match.groupValues[7]); out.setSpan(StyleSpan(Typeface.ITALIC), b, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                        else -> { val b=out.length; out.append(match.groupValues[8]); out.setSpan(android.text.style.StrikethroughSpan(), b, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                    }
                    cursor = match.range.last + 1
                }
                out.append(body.substring(cursor))
            }
            if (h != null && out.length > start) {
                out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(if (h.groupValues[1].length == 1) 1.5f else 1.2f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return out
    }
}
