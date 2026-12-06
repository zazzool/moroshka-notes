package app.moroshka.notes

import android.content.Context
import android.net.Uri
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.SoftBreakAddsNewLinePlugin
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TableAwareMovementMethod
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.html.HtmlPlugin

/** CommonMark renderer using native Android spans; local links are explicitly routed. */
internal class RichMarkdown(context: Context, design: Design, onLink: (String, String) -> Unit) {
    private val markwon = Markwon.builder(context)
        .usePlugin(SoftBreakAddsNewLinePlugin.create())
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(TablePlugin.create(context))
        .usePlugin(TaskListPlugin.create(design.secondary, design.muted, design.surface))
        .usePlugin(HtmlPlugin.create())
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureTheme(builder: MarkwonTheme.Builder) {
                builder.linkColor(design.secondary).blockQuoteColor(design.secondary).codeBackgroundColor(design.tint)
            }
            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.linkResolver { _, target ->
                    val uri = runCatching { Uri.parse(target) }.getOrNull() ?: return@linkResolver
                    when (uri.scheme?.lowercase(java.util.Locale.ROOT)) {
                        "moroshka" -> if (uri.host in listOf("note", "tag", "geo")) uri.getQueryParameter("value")?.let { onLink(requireNotNull(uri.host), it) }
                        "moroshka-asset" -> uri.schemeSpecificPart?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }?.let { onLink("asset", it) }
                        "http", "https", "mailto", "tel", "geo" -> onLink("url", target)
                    }
                }
            }
        }).build()

    fun setText(view: TextView, source: String, addresses: Map<String, String>) {
        view.movementMethod = TableAwareMovementMethod.create()
        markwon.setMarkdown(view, prepare(source, addresses, hideLocations = true))
    }

    companion object {
        // Existing Markdown links and inline code are protected from custom wiki/tag expansion.
        private val token = Regex("`+[^`\\n]*`+|!?\\[[^]\\n]*]\\([^\\n)]*\\)|(?<![!\\\\])\\[\\[([^]\\n]+)]]|(?<!\\S)#([\\p{L}\\p{N}_][\\p{L}\\p{N}_-]{0,39})")
        private val heading = Regex("^ {0,3}#{1,6}(?:[ \\t]|$)")
        private val coordinates = Regex("Место записи: (-?\\d{1,2}\\.\\d{6}), (-?\\d{1,3}\\.\\d{6})")
        private fun label(value: String) = value.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]").replace("\n", " ")
        private fun link(text: String, type: String, value: String) = "[" + label(text) + "](moroshka://" + type + "?value=" + Uri.encode(value) + ")"
        fun prepare(source: String, addresses: Map<String, String>, hideLocations: Boolean = false): String {
            val text = CaptureText.display(NoteInfo.strip(NoteState.display(PhotoStore.strip(source))))
            val prose = MarkdownMetadata.proseLines(text).map { it.first }.toSet()
            return text.split('\n').mapIndexed { index, line ->
                if (index !in prose) line else {
                    val location = coordinates.matchEntire(line.trim())
                    if (location != null && hideLocations) ""
                    else if (location != null) {
                        val value = location.groupValues[1] + "," + location.groupValues[2]
                        link("📍 " + (addresses[value] ?: "Открыть место на карте"), "geo", value)
                    } else token.replace(line) { m ->
                        when {
                            m.groupValues[1].isNotEmpty() -> {
                                val raw = m.groupValues[1]
                                val target = raw.substringBefore('|').substringBefore('#').trim()
                                if (target.isBlank()) m.value else link(raw.substringAfter('|', raw), "note", target)
                            }
                            m.groupValues[2].isNotEmpty() && !heading.containsMatchIn(line) -> link("#" + m.groupValues[2], "tag", m.groupValues[2])
                            else -> m.value
                        }
                    }
                }
            }.joinToString("\n")
        }
    }
}
