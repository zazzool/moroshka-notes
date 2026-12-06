package app.moroshka.notes

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.ZipInputStream

/** Bounded, add-only Markdown ZIP import. Never extracts archive paths to disk. */
internal object MarkdownImport {
    data class Result(val notes: List<Note>, val images: Map<String, ByteArray>, val unsupported: Int, val unresolved: Int, val attachments: Map<String, ByteArray> = emptyMap())
    private const val maxTotal = 24 * 1024 * 1024
    private const val maxFile = 512 * 1024
    private const val maxEntries = 1024
    private val internalLink = Regex("(?<!!)\\[([^]\\n]+)]\\(([^)\\n]+)\\)")
    private val imageLink = Regex("!\\[([^]\\n]*)]\\(([^)\\n]+)\\)|!\\[\\[([^]\\n]+)]]")
    private val wikiLink = Regex("(?<![!\\\\])\\[\\[([^]\\n]+)]]")
    private fun path(name: String): String {
        require(name.isNotEmpty() && !name.startsWith('/') && !name.contains('\\') && name.none { it.code < 32 }) { "Некорректный путь в архиве" }
        val parts = name.split('/')
        require(parts.none { it == ".." || it == "." || it.isEmpty() }) { "Некорректный путь в архиве" }
        return parts.joinToString("/")
    }
    private fun resolve(base: String, relative: String): String? {
        val parsed = try { android.net.Uri.parse(relative) } catch (_: Exception) { return null }
        if (parsed.scheme != null || parsed.authority != null || parsed.query != null || parsed.fragment != null) return null
        val decoded = parsed.path ?: return null
        if (decoded.startsWith('/') || decoded.contains('\\')) return null
        val result = base.substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }.toMutableList()
        for (part in decoded.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (result.isEmpty()) return null else result.removeAt(result.lastIndex)
            else -> result.add(part)
        }
        return result.joinToString("/")
    }
    fun parse(input: InputStream): Result {
        val files = linkedMapOf<String, String>()
        val keepFiles = linkedMapOf<String, Pair<String, org.json.JSONObject>>()
        val enexFiles = linkedMapOf<String, ByteArray>()
        val roamFiles = linkedMapOf<String, Pair<String, org.json.JSONArray>>()
        val images = linkedMapOf<String, ByteArray>()
        val assets = linkedMapOf<String, ByteArray>()
        val seen = mutableSetOf<String>()
        var total = 0; var entries = 0; var unsupported = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= maxEntries) { "В архиве слишком много файлов" }
                if (entry.isDirectory) { zip.closeEntry(); continue }
                val name = path(entry.name)
                require(seen.add(name)) { "В архиве повторяется путь файла" }
                val note = name.endsWith(".md", true) || name.endsWith(".markdown", true) || name.endsWith(".txt", true)
                val csv = name.endsWith(".csv", true)
                val html = name.endsWith(".html", true) || name.endsWith(".htm", true)
                val json = name.endsWith(".json", true)
                val enex = name.endsWith(".enex", true)
                val image = name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)
                val bytes = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) {
                    val count = zip.read(buffer); if (count < 0) break
                    total += count
                    require(total <= maxTotal) { "Распакованный архив слишком велик" }
                    require(bytes.size() + count <= if (note || json || html || csv) maxFile else if (enex) maxTotal else AttachmentStore.maxBytes) { "Файл в архиве слишком велик" }
                    bytes.write(buffer, 0, count)
                }
                if (note || html || csv) {
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                    files[name] = if (html) EvernoteImport.markdown(text) else if (csv) CsvImport.markdown(text, name) else text
                    if ((html || csv) && bytes.size() > 0) assets[name] = bytes.toByteArray()
                } else if (json) {
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                    val obj = runCatching {
                        val parser = org.json.JSONTokener(text)
                        val value = parser.nextValue()
                        if (parser.nextClean() != '\u0000') null else value
                    }.getOrNull()
                    if (obj is org.json.JSONObject && obj.opt("title") is String && (obj.opt("textContent") is String || obj.opt("listContent") is org.json.JSONArray) && !obj.optBoolean("isTrashed"))
                        keepFiles[name] = text to obj
                    else if (obj is org.json.JSONArray && obj.length() > 0 && obj.optJSONObject(0)?.opt("title") is String)
                        roamFiles[name] = text to obj
                    else if (bytes.size() > 0) assets[name] = bytes.toByteArray() else unsupported++
                } else if (enex) {
                    enexFiles[name] = bytes.toByteArray()
                } else if (image) {
                    val content = bytes.toByteArray()
                    if (runCatching { PhotoStore.verify(PhotoStore.hash(content), content) }.isSuccess) images[name] = content else if (content.isNotEmpty()) assets[name] = content else unsupported++
                } else if (bytes.size() > 0) assets[name] = bytes.toByteArray() else unsupported++
                zip.closeEntry()
            }
        }
        require(files.isNotEmpty() || keepFiles.isNotEmpty() || enexFiles.isNotEmpty() || roamFiles.isNotEmpty()) { "В архиве не найдены заметки поддерживаемых форматов" }
        val titles = files.mapValues { (name, text) ->
            val title = MarkdownMetadata.title(text)
            if (title == "Без названия") name.substringAfterLast('/').substringBeforeLast('.') else title
        }
        val counts = titles.values.groupingBy { it.lowercase() }.eachCount()
        val finalTitles = titles.mapValues { (name, title) -> if (counts.getValue(title.lowercase()) == 1) title else name.substringBeforeLast('.') }
        val finalCounts = finalTitles.values.groupingBy { it.lowercase() }.eachCount()
        val paths = files.keys.groupBy { it.lowercase(java.util.Locale.ROOT) }
        val basenames = files.keys.groupBy { it.substringAfterLast('/').substringBeforeLast('.').lowercase(java.util.Locale.ROOT) }
        fun targetTitle(base: String, target: String): String? {
            val name = target.substringBefore('#')
            if (name.isBlank()) return null
            val relative = resolve(base, name) ?: return null
            val candidates = listOf(relative, "$relative.md", "$relative.markdown", "$relative.txt", "$relative.html", "$relative.htm", "$relative.csv")
                .flatMap { paths[it.lowercase(java.util.Locale.ROOT)].orEmpty() }.distinct()
            val found = if (candidates.size == 1) candidates.single() else if (candidates.isEmpty() && '/' !in name)
                basenames[name.lowercase(java.util.Locale.ROOT)]?.singleOrNull() else null
            val title = found?.let { finalTitles[it] } ?: return null
            return title.takeIf { finalCounts[it.lowercase()] == 1 && ']' !in it && '|' !in it }
        }
        var unresolved = 0
        val importedImages = linkedMapOf<String, ByteArray>()
        val importedAssets = linkedMapOf<String, ByteArray>()
        val usedPaths = mutableSetOf<String>()
        val notes = files.map { (name, original) ->
            val prose = MarkdownMetadata.proseLines(original).map { it.first }.toSet()
            val noteImages = linkedSetOf<String>()
            val noteAssets = linkedMapOf<String, String>()
            fun attach(path: String): Boolean {
                val content = assets[path] ?: return false
                val id = PhotoStore.hash(content)
                importedAssets[id] = content; usedPaths.add(path); noteAssets[id] = path.substringAfterLast('/')
                return true
            }
            if (name.endsWith(".html", true) || name.endsWith(".htm", true) || name.endsWith(".csv", true)) attach(name)
            val linkSafe = original.split('\n').mapIndexed { index, line ->
                if (index !in prose || '`' in line) line else {
                    val withWiki = wikiLink.replace(line) { match ->
                        val raw = match.groupValues[1]
                        val target = raw.substringBefore('|')
                        val found = targetTitle(name, target)
                        if (found == null) { unresolved++; match.value }
                        else {
                            val fragment = if ('#' in target) "#" + target.substringAfter('#') else ""
                            val alias = if ('|' in raw) "|" + raw.substringAfter('|') else if (target.substringBefore('#') != found) "|" + target.substringBefore('#') else ""
                            "[[" + found + fragment + alias + "]]"
                        }
                    }
                    val withImages = imageLink.replace(withWiki) { match ->
                        val target = match.groupValues[2].ifBlank { match.groupValues[3].substringBefore('|') }
                        val sourcePath = resolve(name, target)
                        val content = sourcePath?.let { images[it] }
                        if (content == null && sourcePath != null && attach(sourcePath)) "Вложение: " + sourcePath.substringAfterLast('/')
                        else if (content == null) { unresolved++; match.value }
                        else {
                            val id = PhotoStore.hash(content)
                            importedImages[id] = content; usedPaths.add(requireNotNull(sourcePath)); noteImages.add(id)
                            val caption = match.groupValues[1].ifBlank { match.groupValues[3].substringAfter('|', "") }.trim()
                            if (caption.isBlank()) "Фотография" else "Фотография: " + caption
                        }
                    }
                    internalLink.replace(withImages) { match ->
                    val target = match.groupValues[2]
                    if (target.startsWith("http:") || target.startsWith("https:") || target.startsWith("mailto:") || target.startsWith('#')) match.value
                    else {
                        val assetPath = resolve(name, target)
                        if (assetPath != null && attach(assetPath)) return@replace match.groupValues[1]
                        val found = if ('?' !in target) targetTitle(name, target) else null
                        if (found != null && '|' !in match.groupValues[1]) {
                            val fragment = if ('#' in target) "#" + target.substringAfter('#') else ""
                            val alias = if (match.groupValues[1] == found) "" else "|" + match.groupValues[1]
                            "[[" + found + fragment + alias + "]]"
                        }
                        else { unresolved++; match.value }
                    }
                    }
                }
            }.joinToString("\n")
            val title = finalTitles.getValue(name)
            val withTitle = if (MarkdownMetadata.title(linkSafe) != title) "# " + title + "\n\n" + linkSafe else linkSafe
            val source = Base64.encodeToString(name.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val declarations = noteAssets.map { (id, filename) -> AttachmentStore.declaration(id, filename) }.joinToString("\n\n")
            val body = "<!-- moroshka-import-path-base64: $source -->\n\n" + withTitle + if (declarations.isEmpty()) "" else "\n\n" + declarations
            val text = PhotoStore.compose(body, noteImages.toList())
            val id = UUID.nameUUIDFromBytes(("moroshka-markdown-import-v1\n" + name + "\n" + original).toByteArray(Charsets.UTF_8)).toString()
            Note(id, text)
        }.toMutableList()
        for ((name, pair) in keepFiles) {
            val (original, obj) = pair
            val title = obj.optString("title").replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").trim().take(160)
                .ifBlank { name.substringAfterLast('/').substringBeforeLast('.') }
            val lines = mutableListOf("# $title", "")
            obj.optString("textContent").takeIf { it.isNotBlank() }?.let { lines.add(it); lines.add("") }
            val list = obj.optJSONArray("listContent")
            if (list != null) for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val value = item.optString("text").replace('\n', ' ').replace('\r', ' ')
                lines.add((if (item.optBoolean("isChecked")) "- [x] " else "- [ ] ") + value)
            }
            val labels = obj.optJSONArray("labels")
            val names = if (labels == null) emptyList() else (0 until labels.length()).mapNotNull { i ->
                labels.optJSONObject(i)?.optString("name")?.takeIf { it.matches(Regex("[\\p{L}\\p{N}_][\\p{L}\\p{N}_-]{0,39}")) }
            }.distinct()
            if (names.isNotEmpty()) { lines.add(""); lines.add(names.joinToString(" ") { "#$it" }) }
            val noteImages = linkedSetOf<String>()
            val noteAssets = linkedMapOf<String, String>()
            val attachments = obj.optJSONArray("attachments")
            if (attachments != null) for (i in 0 until attachments.length()) {
                val target = attachments.optJSONObject(i)?.optString("filePath").orEmpty()
                val sourcePath = resolve(name, target)
                val content = sourcePath?.let { images[it] }
                if (content == null && sourcePath != null && assets[sourcePath] != null) {
                    val data = assets.getValue(sourcePath); val id = PhotoStore.hash(data)
                    importedAssets[id] = data; usedPaths.add(sourcePath); noteAssets[id] = sourcePath.substringAfterLast('/')
                } else if (content == null) unresolved++ else {
                    val id = PhotoStore.hash(content)
                    importedImages[id] = content; usedPaths.add(requireNotNull(sourcePath)); noteImages.add(id)
                }
            }
            for ((id, filename) in noteAssets) { lines.add(""); lines.add(AttachmentStore.declaration(id, filename)) }
            val source = Base64.encodeToString(name.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val metadata = Base64.encodeToString(original.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val text = PhotoStore.compose("<!-- moroshka-import-path-base64: $source -->\n<!-- moroshka-keep-json-base64: $metadata -->\n\n" + lines.joinToString("\n"), noteImages.toList())
            val id = UUID.nameUUIDFromBytes(("moroshka-keep-import-v1\n" + name + "\n" + original).toByteArray(Charsets.UTF_8)).toString()
            notes.add(Note(id, text))
        }
        for ((name, pair) in roamFiles) {
            val converted = RoamImport.parse(pair.first, name, pair.second)
            notes.addAll(converted.notes); importedAssets.putAll(converted.attachments)
        }
        for ((name, data) in enexFiles) {
            val converted = EvernoteImport.parse(data.inputStream(), name)
            notes.addAll(converted.notes)
            importedImages.putAll(converted.images)
            importedAssets.putAll(converted.attachments)
            unsupported += converted.unsupported
            unresolved += converted.unresolved
        }
        require(notes.size <= 10000) { "В архиве слишком много заметок" }
        // Preserve unreferenced files too: formats such as Notion databases or
        // auxiliary files may not have a Markdown link, but still belong to the export.
        val orphans = (images.filterKeys { it !in usedPaths } + assets.filterKeys { it !in usedPaths }).toSortedMap()
        if (orphans.isNotEmpty()) {
            val lines = mutableListOf("# Файлы из архива", "", "Эти файлы не были связаны с заметкой автоматически.")
            for ((path, data) in orphans) {
                val id = PhotoStore.hash(data); importedAssets[id] = data
                val encoded = Base64.encodeToString(path.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                lines.add(""); lines.add("<!-- moroshka-import-path-base64: $encoded -->")
                lines.add(AttachmentStore.declaration(id, path.substringAfterLast('/')))
            }
            val text = lines.joinToString("\n")
            require(text.toByteArray(Charsets.UTF_8).size <= maxFile) { "Список файлов архива слишком велик" }
            val id = UUID.nameUUIDFromBytes(("moroshka-import-orphans-v1\n" + text).toByteArray(Charsets.UTF_8)).toString()
            notes.add(Note(id, text))
        }
        return Result(notes, importedImages, unsupported, unresolved, importedAssets)
    }
}
