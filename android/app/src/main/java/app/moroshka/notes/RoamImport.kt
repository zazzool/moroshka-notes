package app.moroshka.notes

import android.util.Base64
import org.json.JSONArray
import java.util.UUID

/** Roam Research JSON exports: outline hierarchy is represented as nested Markdown bullets. */
internal object RoamImport {
    fun parse(source: String, path: String, pages: JSONArray): MarkdownImport.Result {
        require(pages.length() in 1..10000) { "В архиве слишком много страниц" }
        val raw = source.toByteArray(Charsets.UTF_8)
        val asset = PhotoStore.hash(raw)
        val notes = mutableListOf<Note>()
        var blockCount = 0
        for (index in 0 until pages.length()) {
            val page = pages.optJSONObject(index) ?: error("Некорректная страница Roam")
            val title = page.optString("title").replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").trim().take(160)
            require(title.isNotEmpty()) { "У страницы Roam нет заголовка" }
            val lines = mutableListOf("# $title", "")
            fun children(items: JSONArray, depth: Int) {
                require(depth <= 32) { "Слишком глубокая структура Roam" }
                for (i in 0 until items.length()) {
                    require(++blockCount <= 100000) { "Слишком много блоков Roam" }
                    val block = items.optJSONObject(i) ?: error("Некорректный блок Roam")
                    val value = block.optString("string").replace('\r', ' ').replace('\n', ' ')
                    lines.add("  ".repeat(depth) + "- " + value)
                    block.optJSONArray("children")?.let { children(it, depth + 1) }
                }
            }
            page.optJSONArray("children")?.let { children(it, 0) }
            val path64 = Base64.encodeToString(path.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val content = "<!-- moroshka-import-path-base64: $path64 -->\n\n" + lines.joinToString("\n") + "\n\n" + AttachmentStore.declaration(asset, path.substringAfterLast('/'))
            require(content.toByteArray(Charsets.UTF_8).size <= 512 * 1024) { "Страница Roam слишком велика" }
            val id = UUID.nameUUIDFromBytes(("moroshka-roam-v1\n" + path + "\n" + index + "\n" + page.toString()).toByteArray(Charsets.UTF_8)).toString()
            notes.add(Note(id, content))
        }
        return MarkdownImport.Result(notes, emptyMap(), 0, 0, mapOf(asset to raw))
    }
}
