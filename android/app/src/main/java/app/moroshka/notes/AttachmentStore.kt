package app.moroshka.notes

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Immutable content-addressed user attachments. Names live in Markdown, never in paths. */
internal class AttachmentStore(context: Context) {
    data class Ref(val id: String, val name: String)
    companion object {
        const val maxBytes = 8 * 1024 * 1024
        private val valid = Regex("[0-9a-f]{64}")
        private val declaration = Regex("^\\[Вложение: ([^]\\r\\n]{1,160})]\\(moroshka-asset:([0-9a-f]{64})\\)[ \\t]*\\r?$")
        fun refs(text: String): List<Ref> = MarkdownMetadata.proseLines(text).mapNotNull { (_, line) ->
            declaration.matchEntire(line)?.let { Ref(it.groupValues[2], it.groupValues[1]) }
        }.distinct()
        fun safeName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\]\\r\\n\\p{Cntrl}]"), "_").trim().take(160).ifBlank { "файл" }
        fun declaration(id: String, name: String): String {
            require(valid.matches(id))
            return "[Вложение: " + safeName(name) + "](moroshka-asset:" + id + ")"
        }
        fun verify(id: String, data: ByteArray) {
            require(valid.matches(id) && data.isNotEmpty() && data.size <= maxBytes && PhotoStore.hash(data) == id) { "Некорректное вложение или контрольная сумма" }
        }
        fun decode(data: String): ByteArray {
            require(data.length <= ((maxBytes + 2) / 3) * 4 && data.matches(Regex("[A-Za-z0-9+/]+={0,2}"))) { "Некорректные данные вложения" }
            val bytes = Base64.decode(data, Base64.NO_WRAP)
            require(Base64.encodeToString(bytes, Base64.NO_WRAP) == data) { "Некорректный Base64 вложения" }
            return bytes
        }
    }
    private val dir = File(context.filesDir, "attachments-v1").apply { mkdirs() }
    fun file(id: String): File { require(Regex("[0-9a-f]{64}").matches(id)); return File(dir, "$id.bin") }
    fun read(id: String): ByteArray? {
        val file = file(id)
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        val data = AtomicFile(file).openRead().use { PhotoStore.bounded(it, maxBytes) }
        verify(id, data); return data
    }
    /** Decode a bounded thumbnail without modifying the original attachment. */
    fun thumbnail(id: String, maxSide: Int): android.graphics.Bitmap? {
        require(maxSide in 1..2048)
        val data = read(id) ?: return null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide * 2 && sample <= (1 shl 29)) sample *= 2
        return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }
    fun save(data: ByteArray, id: String = PhotoStore.hash(data)): String {
        verify(id, data)
        if (read(id) != null) return id
        val file = AtomicFile(file(id)); val stream = file.startWrite()
        try { stream.write(data); file.finishWrite(stream) } catch (error: Exception) { file.failWrite(stream); throw error }
        check(read(id) != null) { "Не удалось сохранить вложение" }
        return id
    }
    fun pull(text: String, api: (String, JSONObject?, String) -> JSONObject, checkpoint: () -> Unit = {}) {
        for (id in refs(text).map { it.id }.distinct()) {
            checkpoint(); if (read(id) != null) continue
            val response = api("/api/assets/" + id, null, "GET"); checkpoint()
            check(response.getString("id") == id)
            save(decode(response.getString("data")), id)
        }
    }
    fun push(text: String, api: (String, JSONObject?, String) -> JSONObject, checkpoint: () -> Unit = {}) {
        val ids = refs(text).map { it.id }.distinct()
        if (ids.isEmpty()) return
        require(ids.size <= 128) { "Не более 128 вложений в заметке" }
        checkpoint()
        val response = api("/api/assets/missing", JSONObject().put("ids", JSONArray(ids)), "POST").getJSONArray("missing")
        checkpoint()
        val missing = (0 until response.length()).map { response.getString(it) }
        check(missing.distinct().size == missing.size && missing.all { it in ids })
        for (id in missing) {
            val bytes = requireNotNull(read(id)) { "Не найден локальный файл вложения" }
            checkpoint()
            val stored = api("/api/assets/" + id, JSONObject().put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)), "PUT")
            checkpoint(); check(stored.getString("id") == id)
        }
    }
}
