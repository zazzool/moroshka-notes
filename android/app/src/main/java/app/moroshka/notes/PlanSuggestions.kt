package app.moroshka.notes

import android.content.Intent
import org.json.JSONObject

/** Treat model and server responses as untrusted until checked against the pinned note. */
internal object PlanSuggestions {
    data class Item(val kind: String, val title: String, val quote: String)
    fun parse(note: Note, reply: JSONObject): List<Item> {
        require(reply.optString("id") == note.id && reply.optString("revision") == KnowledgeApi.revision(note.text)) { "Получена другая редакция заметки" }
        val items = reply.getJSONArray("items")
        require(items.length() <= 10) { "Слишком много предложений" }
        return (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val kind = item.getString("kind")
            val title = item.getString("title").trim()
            val quote = item.getString("quote")
            require(kind in listOf("task", "event") && title.isNotEmpty() && title.length <= 160 &&
                title.none { it.code < 32 || it.code == 127 } && quote.isNotBlank() && quote.length <= 1000 && note.text.contains(quote)) {
                "Предложение не соответствует исходной заметке"
            }
            Item(kind, title, quote)
        }
    }
    fun share(item: Item): Intent {
        require(item.kind == "task")
        return Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, item.title)
            .putExtra(Intent.EXTRA_TEXT, if (item.quote == item.title) item.title else item.title + "\n\n" + item.quote)
    }
}
