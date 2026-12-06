package app.moroshka.notes

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Writes to a user-selected writable Android calendar; its account owns sync. */
internal class CalendarBridge(private val activity: Activity) {
    companion object {
        const val REQUEST = 61
        // Only unambiguous date + time without a timezone suffix. No inferred year or time.
        private val timestamp = Regex("(?<![0-9])(\\d{4}-\\d{2}-\\d{2}|\\d{2}\\.\\d{2}\\.\\d{4})[ T](\\d{2}:\\d{2})(?![0-9:+Zz-])(?!\\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\\b)", RegexOption.IGNORE_CASE)
        private val namedUtc = Regex("(?<![0-9])(\\d{4}-\\d{2}-\\d{2}|\\d{2}\\.\\d{2}\\.\\d{4})[ T](\\d{2}:\\d{2})\\s*(?:UTC|GMT)\\b(?!\\s*[+\\-\\d])", RegexOption.IGNORE_CASE)
        private val offsetTime = Regex("(?<![0-9])\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(?::\\d{2})?(?:Z|[+-]\\d{2}:\\d{2})(?![0-9])")
        private val russian = Regex("(?<![0-9])(\\d{1,2})\\s+(января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)\\s+(\\d{4})(?:\\s+года)?\\s*(?:,|в)\\s*(полдень|\\d{1,2}:\\d{2})(?![0-9:+Zz-])(?!\\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\\b)", RegexOption.IGNORE_CASE)
        private val months = listOf("января","февраля","марта","апреля","мая","июня","июля","августа","сентября","октября","ноября","декабря")
        data class Interval(val start: Long, val end: Long)
        private val numericInterval = Regex("""(?<![0-9])(\d{4}-\d{2}-\d{2}|\d{2}\.\d{2}\.\d{4})[ T](\d{2}):(\d{2})(?:\s*[–—]\s*|\s+-\s*|\s+(?:до|по|to|until)\s+)(\d{2}):(\d{2})(?![0-9:+Zz-])(?!\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\b)""", RegexOption.IGNORE_CASE)
        private val russianInterval = Regex("""(?<![0-9])(\d{1,2})\s+(января|февраля|марта|апреля|мая|июня|июля|августа|сентября|октября|ноября|декабря)\s+(\d{4})(?:\s+года)?\s*(?:,|в)\s*(\d{1,2}):(\d{2})(?:\s*[–—]\s*|\s+-\s*|\s+(?:до|по|to|until)\s+)(\d{1,2}):(\d{2})(?![0-9:+Zz-])(?!\s*(?:UTC|GMT|MSK|PST|PDT|EST|EDT|CET|CEST|EET|EEST)\b)""", RegexOption.IGNORE_CASE)
        private fun dateSource(text: String) = MarkdownMetadata.proseLines(text).joinToString("\n") { (_, line) -> MarkdownMetadata.outsideInlineCode(line) }
        // DST gaps and overlaps have zero or two valid offsets; never guess one.
        internal fun localMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long? = runCatching {
            require(year in 1000..9999)
            val local = java.time.LocalDateTime.of(year, month, day, hour, minute)
            val offsets = java.time.ZoneId.systemDefault().rules.getValidOffsets(local)
            if (offsets.size == 1) local.toInstant(offsets.single()).toEpochMilli() else null
        }.getOrNull()
        private fun localDate(date: String, hour: String, minute: String): Long? = runCatching {
            val parts = date.split(if ('-' in date) '-' else '.').map { it.toInt() }
            val (year, month, day) = if ('-' in date) parts else listOf(parts[2], parts[1], parts[0])
            localMillis(year, month, day, hour.toInt(), minute.toInt())
        }.getOrNull()
        fun explicitIntervals(text: String): List<Interval> {
            val source = dateSource(text); val result = mutableListOf<Interval>()
            fun add(start: Long?, end: Long?) { if (start != null && end != null && end > start) result.add(Interval(start, end)) }
            for (m in numericInterval.findAll(source)) {
                add(localDate(m.groupValues[1], m.groupValues[2], m.groupValues[3]), localDate(m.groupValues[1], m.groupValues[4], m.groupValues[5]))
            }
            for (m in russianInterval.findAll(source)) {
                val year=m.groupValues[3].toInt(); val month=months.indexOf(m.groupValues[2].lowercase(Locale.ROOT))+1; val day=m.groupValues[1].toInt()
                add(localMillis(year, month, day, m.groupValues[4].toInt(), m.groupValues[5].toInt()),
                    localMillis(year, month, day, m.groupValues[6].toInt(), m.groupValues[7].toInt()))
            }
            return result.distinct().take(11)
        }
        fun timeRangeCount(text: String): Int {
            val source = dateSource(text)
            val full = Regex("""(?<!\d)\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})?(?:\s*[–—]\s*|\s+-\s*|\s+(?:до|по|to|until)\s+)\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}(?::\d{2})?(?:Z|[+-]\d{2}:\d{2})?""", RegexOption.IGNORE_CASE)
            val fullCount = full.findAll(source).take(2).count()
            val remaining = source.replace(full, " ").replace(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2})?[+-]\d{2}:\d{2}"""), " ")
            return minOf(2, fullCount + Regex("""(?<!\d)(?:\d{1,2}:\d{2}|полдень)\s*(?:[-–—]|до|по|to|until)\s*(?:\d{1,2}:\d{2}|\d{1,2}(?:\s*час(?:а|ов)?)?|полдень)(?!\d)""", RegexOption.IGNORE_CASE).findAll(remaining).take(2).count())
        }
        fun hasDurationHint(text: String): Boolean = Regex("""(?:^|[\s,.;(])(?:(?:\d{1,3}|полтора|два|две|три|четыре|пять|half|one|two|three)\s*(?:an?\s+)?(?:час(?:а|ов)?|ч\.?|минут(?:а|ы)?|мин\.?|д(?:ень|ня|ней)|hours?|hrs?|minutes?|mins?|days?)|полчаса|полдня|сутки)(?=$|[\s,.;)!])""", RegexOption.IGNORE_CASE).containsMatchIn(dateSource(text))
        private fun interval(text: String, times: List<Long>): Interval? {
            val value = explicitIntervals(text).singleOrNull() ?: return null
            return value.takeIf { timeRangeCount(text) == 1 && times.all { time -> time == it.start } }
        }
        internal fun needsEndReview(noteText: String, dateSource: String): Boolean {
            if (noteText == dateSource) return false
            val quoteInterval = interval(dateSource, explicitTimes(dateSource))
            return (hasDurationHint(noteText) && !hasDurationHint(dateSource)) ||
                (timeRangeCount(noteText) > 0 && quoteInterval == null)
        }
        private val importedMetadata = Regex("^<!-- moroshka-(?:(?:import-path|keep-json|evernote-json)-base64: [A-Za-z0-9+/=]+|photo: [0-9a-f]{64}|note: created=[0-9]{1,16} pinned=[01] favorite=[01]) -->\\r?$")
        /** Keep user Markdown, but do not leak internal import metadata to calendar services. */
        fun eventDescription(text: String): String {
            val source = NoteState.display(PhotoStore.strip(text))
            val prose = MarkdownMetadata.proseLines(source).map { it.first }.toSet()
            return source.split('\n').mapIndexedNotNull { index, line ->
                if (index in prose && importedMetadata.matches(line)) null else line
            }.joinToString("\n").trim()
        }
        fun handoffIntent(note: Note, title: String, dateSource: String, location: String?, requireEndReview: Boolean = false): Intent {
            val intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.Events.DESCRIPTION, eventDescription(note.text))
            val times = explicitTimes(dateSource)
            val range = interval(dateSource, times)
            val start = if (requireEndReview || hasDurationHint(dateSource)) null else (range?.start ?: if (timeRangeCount(dateSource) == 0) times.singleOrNull() else null)
            if (start != null) {
                val end = range?.end ?: runCatching { Math.addExact(start, 60 * 60 * 1000L) }.getOrNull()
                if (end != null) {
                    intent.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    intent.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                }
            }
            location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
            return intent
        }
        fun explicitTimes(text: String): List<Long> {
            val source = dateSource(text)
            val result = mutableListOf<Long>()
            for (m in timestamp.findAll(source)) {
                val time = m.groupValues[2].split(':')
                localDate(m.groupValues[1], time[0], time[1])?.let(result::add)
            }
            for (m in namedUtc.findAll(source)) {
                val format = if ('-' in m.groupValues[1]) "yyyy-MM-dd HH:mm" else "dd.MM.yyyy HH:mm"
                runCatching { SimpleDateFormat(format, Locale.ROOT).apply { isLenient = false; timeZone = TimeZone.getTimeZone("UTC") }.parse(m.groupValues[1] + " " + m.groupValues[2])?.time }.getOrNull()?.let(result::add)
            }
            for (m in offsetTime.findAll(source)) runCatching { java.time.OffsetDateTime.parse(m.value).toInstant().toEpochMilli() }.getOrNull()?.let(result::add)
            for (m in russian.findAll(source)) {
                val month = months.indexOf(m.groupValues[2].lowercase(Locale.ROOT)) + 1
                val time = if (m.groupValues[4].equals("полдень", true)) listOf("12", "00") else m.groupValues[4].split(':')
                localMillis(m.groupValues[3].toInt(), month, m.groupValues[1].toInt(), time[0].toInt(), time[1].toInt())?.let(result::add)
            }
            return result.distinct().take(11)
        }
    }
    private data class Pending(val note: Note, val title: String, val dateSource: String, val location: String?, val choose: Boolean, val requireEndReview: Boolean)
    private data class Choice(val id: Long, val name: String, val account: String)
    private val prefs = activity.getSharedPreferences("calendar_selection", Activity.MODE_PRIVATE)
    private var pending: Pending? = null
    private var inserting = false

    fun add(note: Note, title: String? = null, dateSource: String = note.text, location: String? = null, choose: Boolean = false) {
        if (inserting) {
            android.widget.Toast.makeText(activity, "Сохраняем событие. Повторите после завершения.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        pending = Pending(note, title ?: note.title.takeUnless { it == "Без названия" } ?: "Заметка", dateSource, location, choose, needsEndReview(note.text, dateSource))
        if (allowed()) proceed() else AlertDialog.Builder(activity).setTitle("Добавить в календарь")
            .setMessage("Выберите доступный для записи календарь один раз. Android предоставит доступ только после вашего разрешения; синхронизацией с Google, Яндексом, Nextcloud или другим сервисом управляет приложение этого календаря. Если окончание не указано, продолжительность по умолчанию — один час.")
            .setNegativeButton("Открыть календарь") { _, _ -> handoff() }
            .setPositiveButton("Разрешить") { _, _ -> activity.requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), REQUEST) }
            .setOnCancelListener { pending = null }.show()
    }
    fun permissionResult() {
        if (pending == null) return
        if (allowed()) proceed() else handoff()
    }
    private fun allowed() = activity.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        activity.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
    private fun handoff() {
        val p = pending ?: return
        pending = null
        try {
            activity.startActivity(handoffIntent(p.note, p.title, p.dateSource, p.location, p.requireEndReview))
        } catch (_: Exception) { show("Не найдено приложение календаря. Подключите календарь или установите приложение.") }
    }
    private fun proceed() {
        val p = pending ?: return
        val calendars = try {
            val columns = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)
            val result = mutableListOf<Choice>()
            activity.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) if (c.getInt(3) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR)
                    result.add(Choice(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty()))
            }
            result
        } catch (_: SecurityException) { handoff(); return }
        val saved = calendars.firstOrNull { it.id == prefs.getLong("calendar", -1) }
        if (!p.choose && saved != null) { chooseTime(saved, p); return }
        if (calendars.isEmpty()) {
            AlertDialog.Builder(activity).setTitle("Нет подключённых календарей")
                .setMessage("Подключите календарь к Android или откройте приложение календаря для добавления события.")
                .setNegativeButton("Отмена") { _, _ -> pending = null }
                .setPositiveButton("Открыть календарь") { _, _ -> handoff() }.show()
            return
        }
        val labels = calendars.map { (it.name.ifBlank { "Календарь" }) + if (it.account.isBlank()) "" else " · " + it.account } + "Другое приложение…"
        AlertDialog.Builder(activity).setTitle("Выберите календарь")
            .setItems(labels.toTypedArray()) { _, index ->
                if (index == calendars.size) handoff() else {
                    prefs.edit().putLong("calendar", calendars[index].id).apply()
                    chooseTime(calendars[index], p)
                }
            }.setNegativeButton("Отмена") { _, _ -> pending = null }.show()
    }
    private fun chooseTime(calendar: Choice, p: Pending) {
        val times = explicitTimes(p.dateSource)
        val range = interval(p.dateSource, times)
        if (p.requireEndReview) { pickTime(calendar, p, true, times.singleOrNull()); return }
        if (range != null && !hasDurationHint(p.dateSource)) { insert(calendar, p, range.start, range.end); return }
        if (timeRangeCount(p.dateSource) > 0 || hasDurationHint(p.dateSource)) { pickTime(calendar, p, true, times.singleOrNull()); return }
        when (times.size) {
            1 -> insert(calendar, p, times.first(), Math.addExact(times.first(), 3600000L))
            in 2..10 -> {
                val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
                AlertDialog.Builder(activity).setTitle("Выберите время события")
                    .setItems(times.map { format.format(java.util.Date(it)) }.toTypedArray()) { _, index -> insert(calendar, p, times[index], Math.addExact(times[index], 3600000L)) }
                    .setNegativeButton("Другое время") { _, _ -> pickTime(calendar, p) }.show()
            }
            else -> pickTime(calendar, p)
        }
    }
    private fun pickTime(calendar: Choice, p: Pending, askEnd: Boolean = false, initial: Long? = null) {
        val value = Calendar.getInstance().apply { if (initial != null) timeInMillis = initial }
        DatePickerDialog(activity, { _, year, month, day ->
            TimePickerDialog(activity, { _, hour, minute ->
                val start = localMillis(year, month + 1, day, hour, minute)
                if (start == null) show("Это местное время отсутствует или повторяется из-за перевода часов. Выберите другое или укажите часовой пояс в заметке.")
                else if (askEnd) pickEnd(calendar, p, start) else insert(calendar, p, start, Math.addExact(start, 3600000L))
            }, value.get(Calendar.HOUR_OF_DAY), value.get(Calendar.MINUTE), true).show()
        }, value.get(Calendar.YEAR), value.get(Calendar.MONTH), value.get(Calendar.DAY_OF_MONTH)).show()
    }
    private fun pickEnd(calendar: Choice, p: Pending, start: Long) {
        val value = Calendar.getInstance().apply { timeInMillis = Math.addExact(start, 3600000L) }
        DatePickerDialog(activity, { _, year, month, day ->
            TimePickerDialog(activity, { _, hour, minute ->
                val end = localMillis(year, month + 1, day, hour, minute)
                if (end == null || end <= start) {
                    val message = if (end == null) "Это местное время отсутствует или повторяется из-за перевода часов. Выберите другое." else "Окончание должно быть позже начала события."
                    AlertDialog.Builder(activity).setMessage(message)
                        .setNegativeButton("Отмена") { _, _ -> pending = null }
                        .setPositiveButton("Выбрать") { _, _ -> pickEnd(calendar, p, start) }.show()
                } else insert(calendar, p, start, end)
            }, value.get(Calendar.HOUR_OF_DAY), value.get(Calendar.MINUTE), true).apply { setTitle("Окончание события") }.show()
        }, value.get(Calendar.YEAR), value.get(Calendar.MONTH), value.get(Calendar.DAY_OF_MONTH)).apply { setTitle("Дата окончания") }.show()
    }
    private data class Insertion(val uri: android.net.Uri, val duplicate: Boolean, val remembered: Boolean)
    private fun eventKey(calendar: Choice, p: Pending, start: Long, end: Long): String = "event:" +
        KnowledgeApi.revision("moroshka-calendar-v1\n" + calendar.id + "\n" + p.note.id + "\n" + p.title + "\n" + start + "\n" + end)

    /** Query the calendar: an edited event still exists and must not silently duplicate. */
    private fun existingEvent(calendar: Choice, p: Pending, start: Long, end: Long): android.net.Uri? {
        val id = prefs.getLong(eventKey(calendar, p, start, end), -1L)
        if (id < 0) return null
        val uri = android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)
        val columns = arrayOf(CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.DELETED)
        val cursor = requireNotNull(activity.contentResolver.query(uri, columns, null, null, null)) { "Не удалось проверить событие в календаре" }
        return cursor.use {
            if (it.moveToFirst() && it.getLong(0) == calendar.id && it.getInt(1) == 0) uri else null
        }
    }
    private fun insert(calendar: Choice, p: Pending, start: Long, end: Long, allowDuplicate: Boolean = false) {
        if (inserting) return
        inserting = true
        Thread {
            val result = runCatching {
                val previous = if (allowDuplicate) null else existingEvent(calendar, p, start, end)
                if (previous != null) return@runCatching Insertion(previous, true, true)
                val values = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, calendar.id)
                    put(CalendarContract.Events.TITLE, p.title)
                    put(CalendarContract.Events.DESCRIPTION, eventDescription(p.note.text))
                    put(CalendarContract.Events.DTSTART, start)
                    put(CalendarContract.Events.DTEND, end)
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                    p.location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
                }
                val uri = requireNotNull(activity.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)) { "Календарь не сохранил событие" }
                val id = runCatching { android.content.ContentUris.parseId(uri) }.getOrNull()
                val remembered = id != null && id >= 0 && prefs.edit().putLong(eventKey(calendar, p, start, end), id).commit()
                Insertion(uri, false, remembered)
            }
            activity.runOnUiThread {
                inserting = false; pending = null
                if (!activity.isFinishing && !activity.isDestroyed) result.onSuccess { outcome ->
                    if (outcome.duplicate) {
                        AlertDialog.Builder(activity).setTitle("Событие уже создано")
                            .setMessage("Ранее для этой заметки уже было добавлено событие. Оно могло быть изменено в календаре.")
                            .setNegativeButton("Закрыть", null)
                            .setNeutralButton("Добавить ещё") { _, _ -> insert(calendar, p, start, end, true) }
                            .setPositiveButton("Открыть") { _, _ ->
                                try { activity.startActivity(Intent(Intent.ACTION_VIEW).setData(outcome.uri)) }
                                catch (_: Exception) { show("Не удалось открыть событие в приложении календаря") }
                            }.show()
                    } else {
                        val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        val whenText = format.format(java.util.Date(start)) + " — " + format.format(java.util.Date(end))
                        val message = if (outcome.remembered) "В календаре: $whenText. Синхронизация зависит от сервиса."
                            else "Событие сохранено, но повторное нажатие может создать копию"
                        android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }.onFailure { show(it.message ?: "Не удалось сохранить событие") }
            }
        }.start()
    }
    private fun show(message: String) { AlertDialog.Builder(activity).setMessage(message).setPositiveButton("Закрыть", null).show() }
}
