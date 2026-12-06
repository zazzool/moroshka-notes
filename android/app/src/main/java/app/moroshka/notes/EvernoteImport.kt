package app.moroshka.notes

import android.text.Html
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.util.Base64
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID

/** ENEX import; resources that cannot be represented are reported, never discarded silently. */
internal object EvernoteImport {
    private const val maxBytes = 24 * 1024 * 1024
    private const val maxNotes = 1024
    private const val maxResourceText = 12 * 1024 * 1024
    private data class Resource(val mime: String, val filename: String, val data: ByteArray?)
    private data class Draft(val title: String, val enml: String, val tags: List<String>, val created: String, val updated: String, val resources: List<Resource>)
    private fun skip(parser: XmlPullParser) {
        val depth = parser.depth
        while (parser.next() != XmlPullParser.END_DOCUMENT && !(parser.eventType == XmlPullParser.END_TAG && parser.depth == depth)) Unit
    }
    private fun resource(parser: XmlPullParser): Resource {
        val depth = parser.depth; var mime = ""; var name = ""; var bytes: ByteArray? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "mime" -> mime = parser.nextText()
                "data" -> {
                    val encoded = parser.nextText()
                    if (encoded.length <= maxResourceText) bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                }
                "file-name" -> name = parser.nextText()
            }
        }
        return Resource(mime, name, bytes)
    }
    private fun note(parser: XmlPullParser): Draft {
        val depth = parser.depth; var title = ""; var content = ""; var created = ""; var updated = ""
        val tags = mutableListOf<String>(); val resources = mutableListOf<Resource>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "title" -> title = parser.nextText()
                "content" -> content = parser.nextText()
                "tag" -> tags.add(parser.nextText())
                "created" -> created = parser.nextText()
                "updated" -> updated = parser.nextText()
                "resource" -> resources.add(resource(parser))
            }
        }
        require(title.length <= 2048 && content.toByteArray(Charsets.UTF_8).size <= 384 * 1024 && tags.size <= 1024 && resources.size <= 128) { "Заметка Evernote слишком велика" }
        return Draft(title, content, tags, created, updated, resources)
    }
    internal fun markdown(enml: String): String {
        var html = enml.replace(Regex("(?is)<h([1-6])\\b[^>]*>")) { "<p>" + "#".repeat(it.groupValues[1].toInt()) + " " }
            .replace(Regex("(?is)</h[1-6]\\s*>"), "</p>")
            .replace(Regex("(?is)<\\?xml[^?]*\\?>"), "")
            .replace(Regex("(?is)<!DOCTYPE\\s+en-note\\s+[^>]*>"), "")
            .replace(Regex("(?i)<en-note[^>]*>"), "<div>")
            .replace(Regex("(?i)</en-note\\s*>"), "</div>")
        html = html.replace(Regex("(?i)<en-todo\\b([^>]*)/?>")) { m ->
            val checked = Regex("(?i)checked\\s*=\\s*['\"]true['\"]").containsMatchIn(m.groupValues[1])
            if (checked) "- [x] " else "- [ ] "
        }.replace(Regex("(?i)<en-media\\b[^>]*/?>"), "Фотография или вложение")
        @Suppress("DEPRECATION")
        val rendered = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
        val edits = mutableListOf<Triple<Int, Int, String>>()
        for (span in rendered.getSpans(0, rendered.length, URLSpan::class.java)) {
            val start = rendered.getSpanStart(span); val end = rendered.getSpanEnd(span); val url = span.url.orEmpty()
            if (start >= 0 && end > start && (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("evernote:")) && ')' !in url) {
                val label = rendered.subSequence(start, end).toString()
                if (']' !in label && '\n' !in label) edits.add(Triple(start, end, "[$label]($url)"))
            }
        }
        for (span in rendered.getSpans(0, rendered.length, StyleSpan::class.java)) {
            val start = rendered.getSpanStart(span); val end = rendered.getSpanEnd(span)
            if (start < 0 || end <= start || edits.any { start < it.second && end > it.first }) continue
            val value = rendered.subSequence(start, end).toString()
            if ('\n' in value || value.isBlank()) continue
            val marker = when (span.style) { android.graphics.Typeface.BOLD -> "**"; android.graphics.Typeface.ITALIC -> "*"; else -> "" }
            if (marker.isNotEmpty()) edits.add(Triple(start, end, marker + value + marker))
        }
        val output = StringBuilder(rendered.toString())
        for ((start, end, value) in edits.sortedByDescending { it.first }) output.replace(start, end, value)
        return output.toString().trim()
    }
    fun parse(input: InputStream, sourceName: String): MarkdownImport.Result {
        val bytes = PhotoStore.bounded(input, maxBytes)
        val original = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val root = original.indexOf("<en-export")
        require(root >= 0) { "Не найден корень ENEX" }
        val prolog = original.substring(0, root)
        require(!prolog.contains("<!ENTITY", true) && !prolog.contains('[')) { "Небезопасное объявление XML" }
        val cleaned = prolog.replace(Regex("(?is)<!DOCTYPE\\s+en-export\\s+SYSTEM\\s+['\"]https?://xml\\.evernote\\.com/pub/evernote-export[0-9]+\\.dtd['\"]\\s*>"), "") + original.substring(root)
        require(!cleaned.substringBefore("<en-export").contains("<!DOCTYPE", true)) { "Неподдерживаемый DOCTYPE" }
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(StringReader(cleaned))
        val drafts = mutableListOf<Draft>()
        var rootSeen = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (!rootSeen) { require(parser.name == "en-export") { "Некорректный архив ENEX" }; rootSeen = true; continue }
            if (parser.name == "note") {
                require(drafts.size < maxNotes) { "В архиве слишком много заметок" }
                drafts.add(note(parser))
            } else skip(parser)
        }
        require(drafts.isNotEmpty()) { "В ENEX нет заметок" }
        val images = linkedMapOf<String, ByteArray>(); val attachments = linkedMapOf<String, ByteArray>(); var unsupported = 0
        val notes = drafts.mapIndexed { index, item ->
            val title = item.title.replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").trim().take(160).ifBlank { "Заметка Evernote" }
            val used = linkedSetOf<String>(); val usedAssets = linkedMapOf<String, String>(); val media = Regex("(?i)<en-media\\b[^>]*\\bhash\\s*=\\s*['\"]([0-9a-f]{32})['\"][^>]*/?>")
                .findAll(item.enml).map { it.groupValues[1].lowercase() }.toSet()
            val resources = JSONArray(); val seenMedia = mutableSetOf<String>()
            for (resource in item.resources) {
                val data = resource.data
                val md5 = data?.let { MessageDigest.getInstance("MD5").digest(it).joinToString("") { byte -> "%02x".format(byte) } }
                if (md5 != null) seenMedia.add(md5)
                val jpeg = data != null && md5 in media && resource.mime.equals("image/jpeg", true) &&
                    runCatching { PhotoStore.verify(PhotoStore.hash(data), data) }.isSuccess
                val imageId = if (jpeg) PhotoStore.hash(requireNotNull(data)) else null
                if (imageId != null) { images[imageId] = requireNotNull(data); used.add(imageId) }
                else if (data != null && data.isNotEmpty() && data.size <= AttachmentStore.maxBytes) {
                    val assetId = PhotoStore.hash(data); attachments[assetId] = data
                    usedAssets[assetId] = resource.filename.ifBlank { "evernote-" + (md5 ?: assetId.take(12)) }
                } else unsupported++
                resources.put(JSONObject().put("mime", resource.mime).put("filename", resource.filename).put("md5", md5 ?: "").put("image", imageId ?: ""))
            }
            unsupported += media.count { it !in seenMedia }
            val tags = item.tags.filter { it.matches(Regex("[\\p{L}\\p{N}_][\\p{L}\\p{N}_-]{0,39}")) }.distinct()
            val body = markdown(item.enml)
            val metadata = JSONObject().put("enml", item.enml).put("created", item.created).put("updated", item.updated)
                .put("tags", JSONArray(item.tags)).put("resources", resources).toString()
            val source = Base64.encodeToString(sourceName.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val encoded = Base64.encodeToString(metadata.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val md = "<!-- moroshka-import-path-base64: $source -->\n<!-- moroshka-evernote-json-base64: $encoded -->\n\n# $title\n\n" + body +
                if (tags.isEmpty()) "" else "\n\n" + tags.joinToString(" ") { "#$it" }
            val declarations = usedAssets.map { (id, filename) -> AttachmentStore.declaration(id, filename) }.joinToString("\n\n")
            val text = PhotoStore.compose(md + if (declarations.isEmpty()) "" else "\n\n" + declarations, used.toList())
            require(text.toByteArray(Charsets.UTF_8).size <= 512 * 1024) { "Заметка Evernote после преобразования больше 512 КиБ" }
            val id = UUID.nameUUIDFromBytes(("moroshka-enex-import-v1\n" + sourceName + "\n" + index + "\n" + metadata).toByteArray(Charsets.UTF_8)).toString()
            Note(id, text)
        }
        return MarkdownImport.Result(notes, images, unsupported, 0, attachments)
    }
}
