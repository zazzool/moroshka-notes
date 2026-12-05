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
        private val importedMetadata = Regex("^<!-- moroshka-(?:import-path|keep-json|evernote-json)-base64: [A-Za-z0-9+/=]+ -->\\r?$")
        /** Keep user Markdown, but do not leak internal import metadata to calendar services. */
        fun eventDescription(text: String): String {
            val source = NoteState.display(PhotoStore.strip(text))
            val prose = MarkdownMetadata.proseLines(source).map { it.first }.toSet()
            return source.split('\n').mapIndexedNotNull { index, line ->
                if (index in prose && importedMetadata.matches(line)) null else line
            }.joinToString("\n").trim()
        }
        fun handoffIntent(note: Note, title: String, dateSource: String, location: String?): Intent {
            val intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.Events.DESCRIPTION, eventDescription(note.text))
            val start = explicitTimes(dateSource).singleOrNull()
            if (start != null) {
                val end = runCatching { Math.addExact(start, 60 * 60 * 1000L) }.getOrNull()
                if (end != null) {
                    intent.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    intent.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                }
            }
            location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
            return intent
        }
        fun explicitTimes(text: String): List<Long> {
            val source = MarkdownMetadata.proseLines(text).joinToString("\n") { (_, line) -> MarkdownMetadata.outsideInlineCode(line) }
            val result = mutableListOf<Long>()
            for (m in timestamp.findAll(source)) {
                val format = if ('-' in m.groupValues[1]) "yyyy-MM-dd HH:mm" else "dd.MM.yyyy HH:mm"
                runCatching { SimpleDateFormat(format, Locale.ROOT).apply { isLenient = false }.parse(m.groupValues[1] + " " + m.groupValues[2])?.time }.getOrNull()?.let(result::add)
            }
            for (m in namedUtc.findAll(source)) {
                val format = if ('-' in m.groupValues[1]) "yyyy-MM-dd HH:mm" else "dd.MM.yyyy HH:mm"
                runCatching { SimpleDateFormat(format, Locale.ROOT).apply { isLenient = false; timeZone = TimeZone.getTimeZone("UTC") }.parse(m.groupValues[1] + " " + m.groupValues[2])?.time }.getOrNull()?.let(result::add)
            }
            for (m in offsetTime.findAll(source)) runCatching { java.time.OffsetDateTime.parse(m.value).toInstant().toEpochMilli() }.getOrNull()?.let(result::add)
            for (m in russian.findAll(source)) runCatching {
                val month = months.indexOf(m.groupValues[2].lowercase(Locale.ROOT))
                val time = if (m.groupValues[4].equals("полдень", true)) listOf("12", "00") else m.groupValues[4].split(':')
                Calendar.getInstance().apply {
                    clear(); isLenient = false
                    set(m.groupValues[3].toInt(), month, m.groupValues[1].toInt(), time[0].toInt(), time[1].toInt(), 0)
                }.timeInMillis
            }.getOrNull()?.let(result::add)
            return result.distinct().take(11)
        }
    }
    private data class Pending(val note: Note, val title: String, val dateSource: String, val location: String?, val choose: Boolean)
    private data class Choice(val id: Long, val name: String, val account: String)
    private val prefs = activity.getSharedPreferences("calendar_selection", Activity.MODE_PRIVATE)
    private var pending: Pending? = null
    private var inserting = false

    fun add(note: Note, title: String? = null, dateSource: String = note.text, location: String? = null, choose: Boolean = false) {
        if (inserting) return
        pending = Pending(note, title ?: note.title.takeUnless { it == "Без названия" } ?: "Заметка", dateSource, location, choose)
        if (allowed()) proceed() else AlertDialog.Builder(activity).setTitle("Добавить в календарь")
            .setMessage("Выберите доступный для записи календарь один раз. Android предоставит доступ только после вашего разрешения; синхронизацией с Google, Яндексом, Nextcloud или другим сервисом управляет приложение этого календаря. Для указанного в заметке времени продолжительность события по умолчанию — один час.")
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
            activity.startActivity(handoffIntent(p.note, p.title, p.dateSource, p.location))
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
        when (times.size) {
            1 -> insert(calendar, p, times.first())
            in 2..10 -> {
                val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
                AlertDialog.Builder(activity).setTitle("Выберите время события")
                    .setItems(times.map { format.format(java.util.Date(it)) }.toTypedArray()) { _, index -> insert(calendar, p, times[index]) }
                    .setNegativeButton("Другое время") { _, _ -> pickTime(calendar, p) }.show()
            }
            else -> pickTime(calendar, p)
        }
    }
    private fun pickTime(calendar: Choice, p: Pending) {
        val value = Calendar.getInstance()
        DatePickerDialog(activity, { _, year, month, day ->
            TimePickerDialog(activity, { _, hour, minute ->
                val selected = Calendar.getInstance().apply { isLenient = false; set(year, month, day, hour, minute, 0); set(Calendar.MILLISECOND, 0) }
                try { insert(calendar, p, selected.timeInMillis) } catch (_: IllegalArgumentException) { show("Это местное время недоступно. Выберите другое.") }
            }, value.get(Calendar.HOUR_OF_DAY), value.get(Calendar.MINUTE), true).show()
        }, value.get(Calendar.YEAR), value.get(Calendar.MONTH), value.get(Calendar.DAY_OF_MONTH)).show()
    }
    private data class Insertion(val uri: android.net.Uri, val duplicate: Boolean, val remembered: Boolean)
    private fun eventKey(calendar: Choice, p: Pending, start: Long): String = "event:" +
        KnowledgeApi.revision("moroshka-calendar-v1\n" + calendar.id + "\n" + p.note.id + "\n" + p.title + "\n" + start)

    /** Query the calendar, not just preferences: an event may have been deleted or edited. */
    private fun existingEvent(calendar: Choice, p: Pending, start: Long): android.net.Uri? {
        val id = prefs.getLong(eventKey(calendar, p, start), -1L)
        if (id < 0) return null
        val uri = android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)
        val columns = arrayOf(CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART, CalendarContract.Events.DELETED)
        val cursor = requireNotNull(activity.contentResolver.query(uri, columns, null, null, null)) { "Не удалось проверить событие в календаре" }
        return cursor.use {
            if (it.moveToFirst() && it.getLong(0) == calendar.id && it.getString(1) == p.title &&
                it.getLong(2) == start && it.getInt(3) == 0) uri else null
        }
    }
    private fun insert(calendar: Choice, p: Pending, start: Long, allowDuplicate: Boolean = false) {
        if (inserting) return
        inserting = true
        Thread {
            val result = runCatching {
                val previous = if (allowDuplicate) null else existingEvent(calendar, p, start)
                if (previous != null) return@runCatching Insertion(previous, true, true)
                val values = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, calendar.id)
                    put(CalendarContract.Events.TITLE, p.title)
                    put(CalendarContract.Events.DESCRIPTION, eventDescription(p.note.text))
                    put(CalendarContract.Events.DTSTART, start)
                    put(CalendarContract.Events.DTEND, Math.addExact(start, 60 * 60 * 1000L))
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                    p.location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
                }
                val uri = requireNotNull(activity.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)) { "Календарь не сохранил событие" }
                val id = runCatching { android.content.ContentUris.parseId(uri) }.getOrNull()
                val remembered = id != null && id >= 0 && prefs.edit().putLong(eventKey(calendar, p, start), id).commit()
                Insertion(uri, false, remembered)
            }
            activity.runOnUiThread {
                inserting = false; pending = null
                if (!activity.isFinishing && !activity.isDestroyed) result.onSuccess { outcome ->
                    if (outcome.duplicate) {
                        AlertDialog.Builder(activity).setTitle("Событие уже создано")
                            .setMessage("Эта заметка уже добавлена в выбранный календарь на то же время.")
                            .setNegativeButton("Закрыть", null)
                            .setNeutralButton("Добавить ещё") { _, _ -> insert(calendar, p, start, true) }
                            .setPositiveButton("Открыть") { _, _ ->
                                try { activity.startActivity(Intent(Intent.ACTION_VIEW).setData(outcome.uri)) }
                                catch (_: android.content.ActivityNotFoundException) { show("Не найдено приложение для просмотра события") }
                            }.show()
                    } else {
                        val message = if (outcome.remembered) "Сохранено в календарь на устройстве на 1 час; синхронизация зависит от сервиса"
                            else "Событие сохранено, но повторное нажатие может создать копию"
                        android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }.onFailure { show(it.message ?: "Не удалось сохранить событие") }
            }
        }.start()
    }
    private fun show(message: String) { AlertDialog.Builder(activity).setMessage(message).setPositiveButton("Закрыть", null).show() }
}
