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
    data class Result(val notes: List<Note>, val unsupported: Int, val unresolved: Int)
    private const val maxTotal = 24 * 1024 * 1024
    private const val maxFile = 512 * 1024
    private const val maxEntries = 1024
    private val internalLink = Regex("(?<!!)\\[([^]\\n]+)]\\(([^)\\n]+)\\)")
    private fun path(name: String): String {
        require(name.isNotEmpty() && !name.startsWith('/') && !name.contains('\\') && name.none { it.code < 32 }) { "Некорректный путь в архиве" }
        val parts = name.split('/')
        require(parts.none { it == ".." || it == "." || it.isEmpty() }) { "Некорректный путь в архиве" }
        return parts.joinToString("/")
    }
    private fun resolve(base: String, relative: String): String? {
        val decoded = try { java.net.URI(relative).path ?: return null } catch (_: Exception) { return null }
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
        var total = 0; var entries = 0; var unsupported = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= maxEntries) { "В архиве слишком много файлов" }
                if (entry.isDirectory) { zip.closeEntry(); continue }
                val name = path(entry.name)
                val supported = name.endsWith(".md", true) || name.endsWith(".markdown", true) || name.endsWith(".txt", true)
                val bytes = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) {
                    val count = zip.read(buffer); if (count < 0) break
                    total += count
                    require(total <= maxTotal) { "Распакованный архив слишком велик" }
                    if (supported) {
                        require(bytes.size() + count <= maxFile) { "Заметка в архиве больше 512 КиБ" }
                        bytes.write(buffer, 0, count)
                    }
                }
                if (supported) {
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                    require(files.put(name, text) == null) { "В архиве повторяется путь заметки" }
                } else unsupported++
                zip.closeEntry()
            }
        }
        require(files.isNotEmpty()) { "В архиве не найдены Markdown или текстовые заметки" }
        val titles = files.mapValues { (name, text) ->
            val title = MarkdownMetadata.title(text)
            if (title == "Без названия") name.substringAfterLast('/').substringBeforeLast('.') else title
        }
        val counts = titles.values.groupingBy { it.lowercase() }.eachCount()
        val finalTitles = titles.mapValues { (name, title) -> if (counts.getValue(title.lowercase()) == 1) title else name.substringBeforeLast('.') }
        val finalCounts = finalTitles.values.groupingBy { it.lowercase() }.eachCount()
        var unresolved = 0
        val notes = files.map { (name, original) ->
            val prose = MarkdownMetadata.proseLines(original).map { it.first }.toSet()
            val linkSafe = original.split('\n').mapIndexed { index, line ->
                if (index !in prose || '`' in line) line else internalLink.replace(line) { match ->
                    val target = match.groupValues[2]
                    if (target.startsWith("http:") || target.startsWith("https:") || target.startsWith("mailto:") || target.startsWith('#')) match.value
                    else {
                        val found = resolve(name, target)?.let { finalTitles[it] }
                        if ('#' !in target && '?' !in target && found != null && match.groupValues[1] == found && finalCounts[found.lowercase()] == 1 && ']' !in found && '|' !in found) "[[" + found + "]]"
                        else { unresolved++; match.value }
                    }
                }
            }.joinToString("\n")
            val title = finalTitles.getValue(name)
            val withTitle = if (MarkdownMetadata.title(linkSafe) != title) "# " + title + "\n\n" + linkSafe else linkSafe
            val source = Base64.encodeToString(name.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val text = "<!-- moroshka-import-path-base64: $source -->\n\n" + withTitle
            val id = UUID.nameUUIDFromBytes(("moroshka-markdown-import-v1\n" + name + "\n" + original).toByteArray(Charsets.UTF_8)).toString()
            Note(id, text)
        }
        return Result(notes, unsupported, unresolved)
    }
}
