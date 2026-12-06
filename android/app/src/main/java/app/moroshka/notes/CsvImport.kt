package app.moroshka.notes

/** Converts a bounded RFC 4180-style table to Markdown without interpreting formulas. */
internal object CsvImport {
    fun markdown(source: String, filename: String): String {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false; var afterQuote = false; var i = 0
        fun finishField() { row.add(field.toString()); field.setLength(0); afterQuote = false; require(row.size <= 256) { "В таблице слишком много столбцов" } }
        fun finishRow() { finishField(); rows.add(row.toList()); row.clear(); require(rows.size <= 10000) { "В таблице слишком много строк" } }
        while (i < source.length) {
            val c = source[i++]
            if (quoted) {
                if (c == '"') {
                    if (i < source.length && source[i] == '"') { field.append('"'); i++ }
                    else { quoted = false; afterQuote = true }
                } else field.append(c)
            } else when (c) {
                '"' -> { require(field.isEmpty() && !afterQuote) { "Некорректные кавычки CSV" }; quoted = true }
                ',' -> finishField()
                '\n' -> finishRow()
                '\r' -> { if (i < source.length && source[i] == '\n') i++; finishRow() }
                else -> { require(!afterQuote) { "Некорректный CSV после кавычек" }; field.append(c) }
            }
        }
        require(!quoted) { "Незакрытые кавычки CSV" }
        if (field.isNotEmpty() || row.isNotEmpty() || afterQuote) finishRow()
        require(rows.isNotEmpty()) { "Пустая таблица CSV" }
        val columns = rows.maxOf { it.size }
        fun cell(value: String) = value.replace("\\", "\\\\").replace("|", "\\|").replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        fun line(values: List<String>) = "| " + (0 until columns).joinToString(" | ") { cell(values.getOrElse(it) { "" }) } + " |"
        val title = filename.substringAfterLast('/').substringBeforeLast('.').replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").take(160).ifBlank { "Таблица" }
        return buildString {
            append("# ").append(title).append("\n\n").append(line(rows.first())).append('\n')
            append("| ").append((0 until columns).joinToString(" | ") { "---" }).append(" |\n")
            for (entry in rows.drop(1)) append(line(entry)).append('\n')
        }
    }
}
