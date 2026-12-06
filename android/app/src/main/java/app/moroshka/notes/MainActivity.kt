package app.moroshka.notes

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Geocoder
import java.util.Locale
import android.speech.RecognizerIntent
import android.graphics.Color
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import java.net.URI
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var vault: Vault
    private val captureLocation by lazy { CaptureLocation(this) }
    private val calendarBridge by lazy { CalendarBridge(this) }
    private lateinit var wallpaper: FrameLayout
    private lateinit var root: LinearLayout
    private val settings by lazy { getSharedPreferences("connection", MODE_PRIVATE) }
    private val processing by lazy { ProcessingPrefs(this) }
    private val localOcr by lazy { LocalOcr(applicationContext) }
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var current: String? = null
    private var editor: EditText? = null
    private var sourceMode = false
    private var dirty = false
    private var syncing = false
    private var visible = false
    private var wasStopped = false
    private val syncOwner = Any()
    private var pendingShare: String? = null
    private var exportId: String? = null
    private var placeField: AutoCompleteTextView? = null
    private val design by lazy { Design(this) }
    private val drafts by lazy { getSharedPreferences("capture_draft", MODE_PRIVATE) }
    private var captureDraft = ""
    private var photoTarget: String? = null
    private var editorImages = emptyList<String>()
    private var editorInfo = NoteInfo.Data()
    private var editorHasInfo = false
    private var feedLimit = 40
    private var favoriteOnly = false
    private val photoWorker = Executors.newFixedThreadPool(2)
    private val addressWorker = Executors.newSingleThreadExecutor()
    private val addresses = mutableMapOf<String, String>()
    private val requestedAddresses = mutableSetOf<String>()
    private var addressViewRefresh: (() -> Unit)? = null
    private var page = "home"
    private var search = ""
    private var tasks = false
    private val autoSave = Runnable { safely { flush() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        SyncAccess.enter(syncOwner)
        vault = Vault(this)
        captureDraft = drafts.getString("text", "").orEmpty()
        page = state?.getString("page") ?: "home"
        root = column()
        root.setBackgroundColor(design.background)
        root.setPadding(dp(16), dp(8), dp(16), dp(8))
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(dp(16), dp(8) + insets.systemWindowInsetTop, dp(16), dp(8) + insets.systemWindowInsetBottom)
            insets
        }
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (night) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        wallpaper = homeWallpaper()
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(design.background)
            addView(wallpaper)
            addView(root)
        })
        exportId = state?.getString("export")
        photoTarget = state?.getString("photoTarget")
        val restore = state?.getString("note")
        if (restore != null) edit(vault.read(restore), state?.getBoolean("sourceMode") == true) else library()
        if (state == null) receive(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); SyncAccess.enter(syncOwner); receive(intent) }
    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        if (syncing) pendingShare = text else safely { flush(); edit(vault.create(text)) }
    }
    override fun onStart() {
        super.onStart()
        SyncAccess.enter(syncOwner)
        visible = true
        captureLocation.warmUp()
        if (wasStopped && !syncing && !dirty) safely {
            val id = current
            if (id == null) library()
            else {
                val fresh = vault.all().firstOrNull { it.id == id }
                if (fresh == null) library()
                else if (NoteInfo.strip(PhotoStore.strip(fresh.text)) != editor?.text.toString() || PhotoStore.refs(fresh.text) != editorImages || NoteInfo.has(fresh.text) != editorHasInfo || NoteInfo.get(fresh.text) != editorInfo) edit(fresh)
            }
        }
        wasStopped = false
    }
    override fun onPause() { safely { flush() }; super.onPause() }
    override fun onStop() {
        visible = false; wasStopped = true
        captureLocation.close()
        releaseBackground()
        super.onStop()
    }
    private fun releaseBackground() {
        if (visible || syncing || dirty) return
        SyncAccess.leave(syncOwner)
        runCatching { BackgroundSync.schedule(applicationContext) }.onFailure {
            BackgroundSync.record(applicationContext, "Не удалось запланировать автоматический обмен")
        }
    }
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out); out.putString("note", current); out.putString("export", exportId); out.putString("page", page); out.putString("photoTarget",photoTarget); out.putBoolean("sourceMode", sourceMode)
    }
    override fun onDestroy() {
        captureLocation.close()
        handler.removeCallbacks(autoSave)
        val context = applicationContext
        // If a manual exchange/archive is still running, release only after its queued work.
        worker.execute {
            SyncAccess.leave(syncOwner)
            runCatching { BackgroundSync.schedule(context) }
        }
        worker.shutdown()
        photoWorker.shutdownNow()
        addressWorker.shutdownNow()
        addressViewRefresh = null
        super.onDestroy()
    }
    @Deprecated("Activity back navigation")
    override fun onBackPressed() {
        if (syncing) return
        if (current != null) safely { flush(); if (sourceMode) edit(vault.read(requireNotNull(current))) else library() }
        else if (page != "home") { page = "home"; library() }
        else super.onBackPressed()
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun label(text: String, size: Float) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(design.text)
        typeface = if (size >= 18) design.semibold else design.regular
    }
    private val ink get() = design.text
    private val muted get() = design.muted
    private val pale get() = design.tint
    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        setTextColor(ink)
        background = design.panel(pale, 16)
        minHeight = dp(48); minWidth = dp(48)
        typeface = design.semibold
        stateListAnimator = null
        foreground = design.feedback()
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { safely(action) }
    }
    private fun Button.icon(resource: Int, color: Int = design.text, above: Boolean = false) {
        val drawable = getDrawable(resource)!!.mutate().apply {
            setTint(color)
            setBounds(0, 0, dp(20), dp(20))
        }
        if (above) setCompoundDrawables(null, drawable, null, null)
        else setCompoundDrawablesRelative(drawable, null, null, null)
        compoundDrawablePadding = dp(4)
    }
    private fun decorative(resource: Int, height: Int) = ImageView(this).apply {
        setImageResource(resource)
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = design.panel(design.surface, 16)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(height))
    }
    private val appearance by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private lateinit var scenery: ImageView

    private fun wallpaperResource(): Int {
        val month = java.util.Calendar.getInstance().get(java.util.Calendar.MONTH)
        return when (appearance.getInt("wallpaper", 0)) {
            1 -> R.drawable.arctic_summer
            2 -> R.drawable.arctic_winter
            else -> if (month in java.util.Calendar.APRIL..java.util.Calendar.SEPTEMBER)
                R.drawable.arctic_summer else R.drawable.arctic_winter
        }
    }

    private fun homeWallpaper() = FrameLayout(this).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val height = dp(236)
        scenery = ImageView(this@MainActivity).apply {
            setImageResource(wallpaperResource())
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        addView(scenery, FrameLayout.LayoutParams(MATCH_PARENT, height))
        addView(View(this@MainActivity).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x55000000, design.background and 0x00FFFFFF, design.background))
        }, FrameLayout.LayoutParams(MATCH_PARENT, height))
    }

    private fun headerButton(resource: Int, description: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(resource)
        imageTintList = ColorStateList.valueOf(ink)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        background = design.panel(design.surface, 12)
        foreground = design.feedback()
        setPadding(0, 0, 0, 0)
        setOnClickListener { safely(action) }
    }
    private fun safely(action: () -> Unit) {
        try { action() } catch (e: Exception) { notice(e.message ?: "Не удалось выполнить действие") }
    }
    private fun notice(text: String) { AlertDialog.Builder(this).setMessage(text).setPositiveButton("Закрыть", null).show() }
    private fun changes(field: EditText, action: () -> Unit) {
        field.addTextChangedListener(object: TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = action()
            override fun afterTextChanged(s: Editable?) {}
        })
    }
    private fun flush() {
        handler.removeCallbacks(autoSave)
        if (dirty) {
            val content=PhotoStore.compose(requireNotNull(editor).text.toString(),editorImages)
            vault.save(Note(requireNotNull(current), if(editorHasInfo) NoteInfo.put(content,editorInfo) else content)); dirty = false
        }
    }
    private fun library() {
        current = null
        editor = null
        sourceMode = false
        addressViewRefresh = null
        editorImages = emptyList()
        editorInfo = NoteInfo.Data(); editorHasInfo = false
        root.removeAllViews()
        wallpaper.visibility = if (page == "home") View.VISIBLE else View.GONE
        root.setBackgroundColor(if (page == "home") Color.TRANSPARENT else design.background)
        val header = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val largeText = resources.configuration.fontScale >= 1.3f
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.cloudberry)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(8) })
        header.addView(label("Морошка", if (largeText) 18f else 24f).apply {
            setPadding(0, 0, 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            if (page == "home") {
                setTextColor(Color.WHITE)
                setShadowLayer(dp(3).toFloat(), 0f, 1f, Color.BLACK)
            }
            contentDescription = "Морошка"
        },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(headerButton(R.drawable.icon_search, "Поиск") { page = "search"; library() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(headerButton(R.drawable.icon_more, "Действия библиотеки") { menu() },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        root.addView(header)

        val content = column()
        val scroll = ScrollView(this).apply { clipToPadding = false; addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        when (page) {
            "home" -> homeContent(content)
            "search" -> searchContent(content)
            "links" -> linksContent(content)
            else -> libraryContent(content)
        }
        root.addView(capturePanel(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        val nav = column().apply {
            background = design.panel(design.surface, 20, true)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val items = listOf("home" to "Заметки", "search" to "Поиск", "links" to "Связи", "library" to "Задачи")
        val navRows = if (largeText) items.chunked(2) else listOf(items)
        for (itemsInRow in navRows) {
            val navRow = row()
            nav.addView(navRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            for ((destination, name) in itemsInRow) navRow.addView(button(name) { page = destination; if(destination=="library") tasks=true; library() }.apply {
                textSize = 13f
                setPadding(dp(2), dp(4), dp(2), dp(4))
                minHeight = dp(48)
                maxLines = 2
                icon(when (destination) {
                    "home" -> R.drawable.icon_home
                    "search" -> R.drawable.icon_search
                    "links" -> R.drawable.icon_graph
                    else -> R.drawable.icon_library
                }, if (page == destination) design.secondary else design.text, above = !largeText)
                isSelected = page == destination
                background = design.panel(if (page == destination) design.tint else design.surface, 16)
                contentDescription = if (page == destination) "$name, выбранный раздел" else name
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        // Give the editor and save action room when the soft keyboard resizes the window.
        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            val visible = android.graphics.Rect()
            root.getWindowVisibleDisplayFrame(visible)
            @Suppress("DEPRECATION")
            val screenHeight = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }.heightPixels
            val keyboardOpen = !isInMultiWindowMode && screenHeight - visible.bottom > dp(160)
            val visibility = if (keyboardOpen) View.GONE else View.VISIBLE
            if (nav.visibility != visibility) nav.visibility = visibility

        }
        val observer = nav.viewTreeObserver
        observer.addOnGlobalLayoutListener(layoutListener)
        nav.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (observer.isAlive) observer.removeOnGlobalLayoutListener(layoutListener)
            }
        })
    }

    private fun section(container: LinearLayout, title: String) {
        container.addView(label(title, 18f), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(20); bottomMargin = dp(10)
        })
    }

    private fun homeContent(content: LinearLayout) {
        val allRecent=vault.recent()
        val recent=if(favoriteOnly) allRecent.filter { NoteInfo.get(it.text).favorite } else allRecent
        content.addView(button(if (favoriteOnly) "★ Избранное · показать все" else "☆ Избранное") {
            favoriteOnly = !favoriteOnly; library()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        if (allRecent.isNotEmpty() && !DocumentBackup(this).ready) {
            val card = column().apply {
                background = design.panel(design.surface, 12, true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                tag = "backupProtection"
            }
            card.addView(label("Сохраните копию заметок", 16f))
            card.addView(label("Подключите папку, чтобы копии оставались после удаления приложения.", 14f).apply { setTextColor(design.muted) })
            card.addView(button("Выбрать папку") { chooseBackupFolder() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            content.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
        if(recent.isEmpty()){
            content.addView(label(if(favoriteOnly && allRecent.isNotEmpty()) "В избранном пока нет заметок." else "Здесь появятся ваши заметки. Запишите мысль или сделайте фото ниже.",16f).apply{
                setTextColor(design.text)
                background = design.panel(design.surface, 6)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            })
        }else{
            var previous=""
            val date=java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
            for(note in recent.take(feedLimit)){
                val info=NoteInfo.get(note.text)
                val day=(if(info.pinned) "Закреплено · " else "") + if(info.created>0) date.format(java.util.Date(info.created)) else "Дата создания неизвестна"
                if(day!=previous){
                    content.addView(label(day,13f).apply{setTextColor(design.text)
                        background = design.panel(design.surface, 6)
                        setPadding(dp(8),dp(3),dp(8),dp(3))
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        topMargin = dp(8); bottomMargin = dp(4)
                    })
                    previous=day
                }
                noteCard(content,note)
            }
            if(recent.size>feedLimit)content.addView(button("Показать ещё"){feedLimit+=40;library()})
        }
    }

    private fun capturePanel():LinearLayout {
        val capture=column().apply{
            tag="bottomCapture"
            background=design.panel(design.surface,12,true)
            setPadding(dp(8),dp(6),dp(8),dp(6))
        }
        val field=EditText(this).apply{
            hint="Записать мысль…"
            contentDescription="Текст новой заметки"
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity=android.view.Gravity.TOP
            textSize=16f;typeface=design.regular
            setTextColor(design.text);setHintTextColor(design.muted)
            background=design.panel(design.background,8)
            setPadding(dp(10),dp(8),dp(10),dp(8))
            minHeight=dp(48);minLines=1;maxLines=3
            setText(captureDraft)
        }
        capture.addView(field,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT))
        changes(field){
            captureDraft=field.text.toString()
            drafts.edit().putString("text",captureDraft).apply()
        }
        val actions=row().apply{gravity=android.view.Gravity.CENTER_VERTICAL}
        val large=resources.configuration.fontScale>=1.3f
        actions.addView(button(if(large)"Фото" else "Фото"){choosePhoto(null)}.apply{
            contentDescription="Добавить фотозаметку"
            setPadding(dp(4),0,dp(4),0)
        },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
        actions.addView(button("Голос"){voiceInput(5)}.apply{
            contentDescription="Голосовая заметка"
            setPadding(dp(4),0,dp(4),0)
            if(!large)icon(R.drawable.icon_mic)
        },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f).apply{marginStart=dp(4)})
        actions.addView(button("Сохранить"){saveCapture()}.apply{
            background=design.primary();setTextColor(Color.WHITE);setPadding(dp(4),0,dp(4),0)
        },LinearLayout.LayoutParams(0,WRAP_CONTENT,1.6f).apply{marginStart=dp(4)})
        capture.addView(actions,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply{topMargin=dp(4)})
        return capture
    }

    private fun saveCapture() {
        if (captureDraft.isBlank()) { notice("Напишите или продиктуйте мысль."); return }
        val id = storeCapture()
        captureLocation.request { suffix -> safely { attachCaptureLocation(id, suffix) } }
    }

    private fun storeCapture(): String {
        val body = NoteInfo.put(CaptureText.compose(captureDraft), NoteInfo.Data(created = System.currentTimeMillis()))
        var text = body
        var draftID = drafts.getString("id", null) ?: java.util.UUID.randomUUID().toString().also {
            check(drafts.edit().putString("id", it).commit()) { "Не удалось сохранить черновик" }
        }
        val existing = vault.all().firstOrNull { it.id == draftID }
        // A previous attempt may already have written the note before draft cleanup failed.
        val oldBody = existing?.text?.let(NoteInfo::strip)
        val newBody = NoteInfo.strip(body)
        if (existing != null && (oldBody == newBody ||
                (oldBody != null && oldBody.startsWith(newBody + "\n\n") &&
                    CaptureLocation.coordinateLine.matches(oldBody.removePrefix(newBody + "\n\n"))))) {
            text = existing.text
        } else if (existing != null) {
            draftID = java.util.UUID.randomUUID().toString()
            check(drafts.edit().putString("id", draftID).commit()) { "Не удалось сохранить черновик" }
        }
        vault.save(Note(draftID, text))
        check(drafts.edit().remove("text").remove("id").commit()) { "Не удалось обновить черновик" }
        captureDraft = ""
        Toast.makeText(this, "Заметка сохранена", Toast.LENGTH_SHORT).show()
        page="home";library()
        return draftID
    }

    /** Merge a late fix into the current revision; never revive a deleted note. */
    private fun attachCaptureLocation(id: String, suffix: String) {
        if (suffix.isBlank() || !visible || syncing) return
        if (current == id) flush()
        val field = if (current == id) editor else null
        val expected = field?.let { PhotoStore.compose(it.text.toString(), editorImages).let { content -> if(editorHasInfo) NoteInfo.put(content,editorInfo) else content } }
        vault.appendCaptureLocation(id, suffix, expected) ?: return
        if (field != null) {
            val start = field.selectionStart; val end = field.selectionEnd
            field.text.append(suffix)
            if (start >= 0 && end >= start) field.setSelection(start.coerceAtMost(field.length()), end.coerceAtMost(field.length()))
            dirty = false; handler.removeCallbacks(autoSave)
            resolveAddresses(field.text.toString())
        } else if (current == null && page == "home") library()
    }

    private fun searchContent(content: LinearLayout) {
        section(content, "Поиск")
        content.addView(button("Расширенный поиск") { showSemanticSearch() }.apply { icon(R.drawable.icon_sparkles) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        val field = EditText(this).apply {
            hint = "Найти мысль или тему"
            contentDescription = "Поиск по заметкам"
            setSingleLine(); setText(search); textSize = 16f; typeface = design.regular
            setTextColor(design.text); setHintTextColor(design.muted)
            setPadding(dp(12), 0, dp(12), 0)
            background = design.panel(design.surface, 12, true)
        }
        content.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        val results = column()
        content.addView(results, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        val notes = vault.recent()
        fun refresh() {
            results.removeAllViews()
            val matches = notes.filter { it.text.contains(search, ignoreCase = true) }
            if (matches.isEmpty()) {

                results.addView(label(if (search.isBlank()) "Заметок пока нет." else "Совпадений нет. Попробуйте другое слово.", 16f).apply { setTextColor(muted) })
            } else matches.forEach { noteCard(results, it) }
        }
        changes(field) { search = field.text.toString(); refresh() }
        refresh()
    }

    private fun libraryContent(content: LinearLayout) {
        section(content, "Задачи")
        tasks=true
        val list = column()
        content.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        fun refresh() {
            list.removeAllViews()
            for (note in vault.recent()) {
                if (!tasks) noteCard(list, note)
                else MarkdownMetadata.proseLines(note.text).forEach { (index, line) ->
                    val match = Regex("^\\s*[-*] \\[([ xX])] (.+)").find(line) ?: return@forEach
                    list.addView(CheckBox(this).apply {
                        text = match.groupValues[2] + " · " + note.title
                        setTextColor(design.text); buttonTintList = ColorStateList.valueOf(design.secondary)
                        minHeight = dp(48); isChecked = match.groupValues[1] != " "
                        setOnClickListener { safely {
                            val lines = note.text.split('\n').toMutableList()
                            lines[index] = line.replaceFirst(Regex("\\[[ xX]]"), if (isChecked) "[x]" else "[ ]")
                            vault.save(note.copy(text = lines.joinToString("\n"))); refresh()
                        } }
                    })
                }
            }
            if (list.childCount == 0) {

                list.addView(label(if (tasks) "Задач пока нет." else "Заметок пока нет.", 16f).apply { setTextColor(muted) })
            }
        }
        refresh()
    }

    private fun syncSettings() {
        val content=column().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        content.addView(button("Синхронизировать") {
            val url = settings.getString("url", "").orEmpty()
            val key = settings.getString("key", "").orEmpty()
            if (url.isNotEmpty() && key.isNotEmpty()) synchronize(url, key) else connection()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        val syncStatus = label(BackgroundSync.status(this), 13f).apply { setTextColor(muted) }
        content.addView(CheckBox(this).apply {
            text = "Автосинхронизация в фоне"
            setTextColor(design.text); buttonTintList = ColorStateList.valueOf(design.secondary)
            minHeight = dp(48); isChecked = BackgroundSync.enabled(this@MainActivity)
            setOnClickListener {
                try {
                    BackgroundSync.configure(this@MainActivity, isChecked)
                    syncStatus.text = BackgroundSync.status(this@MainActivity)
                    syncStatus.visibility = if (isChecked) View.VISIBLE else View.GONE
                } catch (error: Exception) {
                    isChecked = BackgroundSync.enabled(this@MainActivity)
                    notice(error.message ?: "Не удалось изменить настройку")
                }
            }
        })
        syncStatus.visibility = if (BackgroundSync.enabled(this)) View.VISIBLE else View.GONE
        content.addView(syncStatus)
        AlertDialog.Builder(this).setTitle("Синхронизация").setView(content).setPositiveButton("Закрыть",null).show()
    }

    private fun noteCard(container: LinearLayout, note: Note) {
        val entry = column().apply {
            background = design.panel(design.surface, 6, true)
            foreground = design.feedback()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = dp(48); isFocusable = true
            setOnClickListener { edit(note) }
            setOnLongClickListener {
                val info=NoteInfo.get(note.text)
                AlertDialog.Builder(this@MainActivity).setTitle(note.title)
                    .setItems(arrayOf("Открыть", if(info.pinned) "Открепить" else "Закрепить", if(info.favorite) "Убрать из избранного" else "В избранное", "Удалить")) { _, choice ->
                        if (choice == 0) edit(note)
                        else if (choice == 1 || choice == 2) safely {
                            val fresh=vault.read(note.id); val current=NoteInfo.get(fresh.text)
                            val next=if(choice==1)current.copy(pinned=!current.pinned) else current.copy(favorite=!current.favorite)
                            vault.save(fresh.copy(text=NoteInfo.put(fresh.text,next))); library()
                        }
                        else AlertDialog.Builder(this@MainActivity).setMessage("Удалить эту заметку?")
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Удалить") { _, _ -> safely { vault.remove(listOf(note.id)); library() } }.show()
                    }.show()
                true
            }
            val images=PhotoStore.refs(note.text)
            val body=PhotoStore.preview(NoteState.display(note.text))
            val info=NoteInfo.get(note.text)
            val time=if(info.created>0) java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
                .format(java.util.Date(info.created)) else "Дата создания неизвестна"
            val tags=MarkdownMetadata.tags(note.text)
            val context=listOf(if(info.pinned) "📌" else "", if(info.favorite) "★" else "", time,if(images.isNotEmpty())"Фото: "+images.size else "",
                if(note.links.isNotEmpty())"Связей: "+note.links.distinct().size else "",
                tags.take(3).joinToString("  "){tag->KnowledgeApi.labels[tag.removePrefix("type-")]?.takeIf{tag.startsWith("type-")} ?: "#"+tag})
                .filter{it.isNotBlank()}.joinToString(" · ")
            val line=row().apply{gravity=android.view.Gravity.TOP}
            val words=column()
            words.addView(label(body,16f).apply{
                if (NoteState.completed(note.text)) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                maxLines=4;ellipsize=android.text.TextUtils.TruncateAt.END
            })
            if(note.title!="Без названия" && note.title!=body && !body.startsWith(note.title+" ")){
                words.addView(label(note.title,12f).apply{setTextColor(muted);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
            }
            words.addView(label(context,12f).apply{
                setTextColor(muted);maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END
                setPadding(0,dp(5),0,0)
            })
            line.addView(words,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            if(images.isNotEmpty()){
                val image=thumbnail(images.first(),56)
                line.addView(image,LinearLayout.LayoutParams(dp(48),dp(48)).apply{marginStart=dp(10)})
            }
            addView(line)
            contentDescription=listOf(if (NoteState.completed(note.text)) "Выполнено" else "", body,note.title,context).filter { it.isNotBlank() }.distinct().joinToString(". ")
        }
        container.addView(entry, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
    }

    private fun linksContent(content: LinearLayout) {
        section(content, "Связи")
        val notes = vault.recent()
        if (notes.isEmpty()) {

            content.addView(label("Создайте заметки и свяжите их, чтобы увидеть граф.", 16f).apply { setTextColor(muted) })
            return
        }
        val graph = KnowledgeGraph(this, notes, { edit(it) }, { from, to ->
            notice("«" + from.title + "» содержит ссылку на «" + to.title + "».")
        })
        graph.background = design.graphPanel()
        graph.clipToOutline = true
        content.addView(graph, LinearLayout.LayoutParams(MATCH_PARENT, dp(250)))
        if (notes.size > 16) content.addView(label("На графе показаны 16 недавних заметок. Полный список ниже.", 13f).apply { setTextColor(muted) })
        section(content, "Список заметок")
        notes.forEach { note ->
            val entry = button(note.title) { edit(note) }
            entry.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            entry.background = design.panel(design.surface, 16, true)
            content.addView(entry, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            note.links.distinct().forEach { target ->
                val linked = notes.firstOrNull { it.title.equals(target, ignoreCase = true) }
                val description = if (linked == null) "Связь: ${note.title} → $target (заметка ещё не создана)"
                    else "Связь: ${note.title} → ${linked.title}"
                val edge = button(description) {
                    if (linked == null) notice("«${note.title}» содержит ссылку на ещё не созданную заметку «$target».")
                    else notice("«${note.title}» содержит ссылку на «${linked.title}».")
                }
                edge.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                content.addView(edge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
        }
    }
    private fun chooseBackupFolder() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 4)
    }
    private fun menu() {
        AlertDialog.Builder(this).setItems(arrayOf("Импорт .md", "Папка для сохранения", "Удалить заметки", "Подключить другое устройство", "Развернуть свой сервер", "Настроить сервер", "Сохранить архив библиотеки", "Восстановить из архива", "Корзина на устройстве", "Синхронизация", "Фон главного экрана", "Обработка заметок и OpenRouter", "Импорт ZIP / Evernote ENEX")) { _, index ->
            if (index == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
            else if (index == 1) chooseBackupFolder()
            else if (index == 2) deleteNotes()
            else if (index == 3) pairDevice()
            else if (index == 4) installServer()
            else if (index == 5) connection()
            else if (index == 6) {
                if (captureDraft.isNotBlank()) notice("Сначала сохраните черновик на главной. В архив входят только сохранённые заметки.")
                else AlertDialog.Builder(this).setMessage("Архив содержит все сохранённые заметки в открытом виде. Ключи и настройки подключения не включены. Храните файл в безопасном месте.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Выбрать файл") { _, _ ->
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .putExtra(Intent.EXTRA_TITLE, "Moroshka-backup.json"), 6)
                    }.show()
            } else if (index == 7) {
                AlertDialog.Builder(this).setMessage("Восстановление добавит заметки. Существующие записи не будут перезаписаны; конфликтующие версии сохранятся отдельно.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Выбрать архив") { _, _ ->
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                            .addCategory(Intent.CATEGORY_OPENABLE), 7)
                    }.show()
            } else if(index==8) safely { showTrash() }
            else if (index == 9) safely { syncSettings() }
            else if (index == 10) AlertDialog.Builder(this).setTitle("Фон главного экрана")
                .setSingleChoiceItems(arrayOf("По сезону", "Полярное лето", "Северное сияние"),
                    appearance.getInt("wallpaper", 0)) { dialog, selected ->
                    appearance.edit().putInt("wallpaper", selected).apply()
                    scenery.setImageResource(wallpaperResource())
                    dialog.dismiss()
                }.show()
            else if (index == 11) safely { processingSettings() }
            else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 11)
        }.show()
    }

    private fun showTrash() {
        val items = vault.trashEntries()
        if (items.isEmpty()) return notice("Локальная корзина пуста.")
        val format = java.text.DateFormat.getDateTimeInstance()
        val names = items.map { it.title + "\n" + format.format(java.util.Date(it.modifiedAt)) }
        AlertDialog.Builder(this).setTitle("Корзина на устройстве")
            .setItems(names.toTypedArray()) { _, index -> safely {
                val item = items[index]
                previewRevision(item.title, vault.trashText(item.name))
            } }.setNegativeButton("Закрыть", null).show()
    }

    private fun showVersions(id: String) {
        flush()
        val versions = vault.versions(id)
        if (versions.isEmpty()) return notice("На этом устройстве пока нет предыдущих сохранённых редакций.")
        val format = java.text.DateFormat.getDateTimeInstance()
        val names = versions.map { format.format(java.util.Date(it.archivedAt)) + " · " + it.revision.take(10) }
        AlertDialog.Builder(this).setTitle("История на устройстве")
            .setItems(names.toTypedArray()) { _, index -> safely {
                previewRevision("Предыдущая редакция", vault.versionText(id, versions[index].revision))
            } }.setNegativeButton("Закрыть", null).show()
    }

    private fun previewRevision(title: String, content: String) {
        val scroll = ScrollView(this)
        scroll.addView(label(NoteInfo.strip(content), 16f).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        })
        AlertDialog.Builder(this).setTitle(title).setView(scroll)
            .setNegativeButton("Закрыть", null)
            .setPositiveButton("Сохранить копию") { _, _ -> safely {
                // Never resurrect an old UUID or overwrite the current note.
                flush()
                edit(vault.create(NoteInfo.strip(content)))
            } }.show()
    }

    private fun archiveWork(message: String, operation: () -> String) {
        flush()
        syncing = true
        root.removeAllViews()
        root.addView(label(message, 22f))
        worker.execute {
            val result = runCatching(operation)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                syncing = false
                library()
                val shared = pendingShare
                if (shared != null) { pendingShare = null; safely { edit(vault.create(shared)) } }
                result.onSuccess { notice(it) }.onFailure { notice(it.message ?: "Не удалось обработать архив") }
                releaseBackground()
            }
        }
    }

    private fun importMarkdownArchive(uri: android.net.Uri) {
        if (syncing) return
        val progress = AlertDialog.Builder(this).setMessage("Проверяем архив…").setCancelable(false).create()
        progress.show(); syncing = true
        worker.execute {
            val parsed = runCatching {
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }.getOrNull()?.replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ")?.take(200).orEmpty().ifBlank { "evernote.enex" }
                requireNotNull(contentResolver.openInputStream(uri)).buffered().use { input ->
                    input.mark(4)
                    val first = input.read(); val second = input.read(); input.reset()
                    if (first == 'P'.code && second == 'K'.code) MarkdownImport.parse(input) else EvernoteImport.parse(input, name)
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                syncing = false; progress.dismiss()
                val shared = pendingShare
                if (shared != null) { pendingShare = null; safely { flush(); edit(vault.create(shared)) } }
                parsed.onFailure { notice(it.message ?: "Не удалось прочитать архив") }.onSuccess { bundle ->
                    val warning = "Заметок: ${bundle.notes.size}. Пропущено других файлов: ${bundle.unsupported}. " +
                        "Не преобразовано относительных ссылок: ${bundle.unresolved}. Пути сохранены в исходниках заметок. " +
                        "Импортируемых фотографий JPEG: ${bundle.images.size}, других вложений: ${bundle.attachments.size}. Базы Notion и некоторые форматы пока не импортируются. Существующие заметки не перезаписываются."
                    AlertDialog.Builder(this).setTitle("Импорт архива").setMessage(warning)
                        .setNegativeButton("Отмена", null).setPositiveButton("Импортировать") { _, _ ->
                            archiveWork("Импорт заметок…") {
                                val result = vault.restoreArchive(BackupArchive.encode(bundle.notes, { bundle.images[it] }, { bundle.attachments[it] }))
                                "Добавлено: ${result.added}. Уже есть: ${result.skipped}. Конфликтных копий: ${result.conflicts}."
                            }
                        }.show()
                }
                releaseBackground()
            }
        }
    }

    private fun deleteNotes() {
        val notes = vault.all()
        if (notes.isEmpty()) return notice("Нет заметок для удаления.")
        val selected = BooleanArray(notes.size)
        AlertDialog.Builder(this).setTitle("Выберите заметки")
            .setMultiChoiceItems(notes.map { it.title }.toTypedArray(), selected) { _, index, checked -> selected[index] = checked }
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                val ids = notes.filterIndexed { index, _ -> selected[index] }.map { it.id }
                if (ids.isNotEmpty()) AlertDialog.Builder(this).setMessage("Удалить заметок: ${ids.size}?")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ -> safely { vault.remove(ids); library() } }.show()
            }.show()
    }
    private fun edit(note: Note, selectTitle: Boolean = false) {
        wallpaper.visibility = View.GONE
        root.setBackgroundColor(design.background)
        flush(); current = note.id; sourceMode = selectTitle; editorImages=PhotoStore.refs(note.text); editorInfo=NoteInfo.get(note.text); editorHasInfo=NoteInfo.has(note.text); root.removeAllViews()
        val bar = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }; root.addView(bar)
        bar.addView(headerButton(R.drawable.icon_back, "Назад к заметкам") { flush(); library() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(ImageView(this).apply { setImageResource(R.drawable.cloudberry); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginStart = dp(8) })
        bar.addView(label("Заметка", 18f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8),0,0,0) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(headerButton(if (sourceMode) R.drawable.icon_check else R.drawable.icon_edit,
            if (sourceMode) "Завершить редактирование" else "Редактировать Markdown") {
            flush(); edit(vault.read(note.id), !sourceMode)
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        bar.addView(headerButton(R.drawable.icon_more, "Действия заметки") {
            flush()
            AlertDialog.Builder(this).setItems(arrayOf("Изменить заголовок", "Теги", "Удалить связь", "Локальный граф", "Экспорт .md", "Поделиться текстом", "История на устройстве", "Предложения ИИ", "Предложения связей", "Экспорт заметки с вложениями", "Краткое содержание", "Связанные заметки", "Планы и задачи ИИ", "В календарь · выбрать другой", if(NoteInfo.get(note.text).pinned) "Открепить" else "Закрепить", if(NoteInfo.get(note.text).favorite) "Убрать из избранного" else "В избранное")) { _, index ->
                safely {
                    when (index) {
                        0 -> renameTitle()
                        1 -> manageTags()
                        2 -> removeLink()
                        3 -> showLocalGraph(vault.read(note.id))
                        4 -> {
                            val fresh = vault.read(note.id)
                            fun markdownExport() {
                                exportId = note.id
                                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/markdown")
                                    .putExtra(Intent.EXTRA_TITLE, fresh.title.replace('/', '_') + ".md"), 2)
                            }
                            if (PhotoStore.refs(fresh.text).isNotEmpty() || AttachmentStore.refs(fresh.text).isNotEmpty()) {
                                AlertDialog.Builder(this).setTitle("В заметке есть вложения")
                                    .setMessage("В файл Markdown попадут только ссылки. Чтобы сохранить фотографии и другие файлы вместе с заметкой, выберите архив.")
                                    .setNegativeButton("Отмена", null)
                                    .setNeutralButton("Только .md") { _, _ -> safely { markdownExport() } }
                                    .setPositiveButton("С вложениями") { _, _ -> safely {
                                        exportId = note.id
                                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                                            .addCategory(Intent.CATEGORY_OPENABLE)
                                            .putExtra(Intent.EXTRA_TITLE, fresh.title.replace('/', '_').take(100) + ".moroshka.json"), 10)
                                    } }.show()
                            } else markdownExport()
                        }
                        5 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, CalendarBridge.eventDescription(vault.read(note.id).text)), "Поделиться заметкой"))
                        6 -> showVersions(note.id)
                        7 -> showAiSuggestions()
                        8 -> showSemanticLinks()
                        9 -> {
                            exportId = note.id
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .putExtra(Intent.EXTRA_TITLE, vault.read(note.id).title.replace('/', '_').take(100) + ".moroshka.json"), 10)
                        }
                        10 -> showSummary()
                        11 -> connections(vault.read(note.id))
                        12 -> suggestPlans()
                        13 -> addToCalendar(vault.read(note.id), chooseCalendar = true)
                        14, 15 -> {
                            val fresh=vault.read(note.id); val info=NoteInfo.get(fresh.text)
                            val next=if(index==14)info.copy(pinned=!info.pinned) else info.copy(favorite=!info.favorite)
                            val updated=vault.save(fresh.copy(text=NoteInfo.put(fresh.text,next)));edit(updated)
                        }
                    }
                }
            }.show()
        },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        val created=NoteInfo.get(note.text).created
        val dateFormat=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT)
        root.addView(label((if(created>0) "Создано: " + dateFormat.format(java.util.Date(created)) else "Дата создания неизвестна") +
            " · Изменено: " + dateFormat.format(java.util.Date(vault.modifiedAt(note.id))), 12f).apply { setTextColor(design.muted) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin=dp(8) })
        val field = EditText(this).apply {
            gravity = android.view.Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            typeface = design.regular; textSize = 16f; setText(NoteInfo.strip(PhotoStore.strip(note.text)))
            setTextColor(design.text)
            background = design.panel(design.surface, 20, true)
            setPadding(dp(16), dp(16), dp(16), dp(16)); setLineSpacing(dp(5).toFloat(), 1f)
            contentDescription = "Текст Markdown"
        }
        editor = field
        val reader = TextView(this).apply {
            setTextColor(design.text); textSize = 16f; typeface = design.regular
            setPadding(dp(20), dp(20), dp(20), dp(20)); setLineSpacing(dp(5).toFloat(), 1f)
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
            tag = "noteReader"
        }
        val richMarkdown = RichMarkdown(this, design) { kind, value -> safely {
                flush()
                when (kind) {
                    "tag" -> { search = "#" + value; page = "search"; library() }
                    "note" -> {
                        val matches = vault.all().filter { it.title.equals(value, true) }
                        when (matches.size) {
                            0 -> notice("Связанная заметка «$value» пока не создана.")
                            1 -> edit(matches.first())
                            else -> AlertDialog.Builder(this).setTitle("Выберите заметку")
                                .setItems(matches.map { it.title + " · " + it.id.take(8) }.toTypedArray()) { _, i -> edit(matches[i]) }.show()
                        }
                    }
                    "geo" -> startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$value?q=" + android.net.Uri.encode(value))))
                    "asset" -> {
                        val ref = AttachmentStore.refs(field.text.toString()).firstOrNull { it.id == value }
                        if (ref == null || vault.attachments.read(value) == null) notice("Вложение пока не загружено. Синхронизируйте библиотеку.")
                        else openAttachment(ref)
                    }
                    "url" -> startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(value)))
                }
            } }
        val attachedImages = AttachmentStore.refs(note.text).filter {
            it.name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in setOf("png", "webp", "gif", "bmp", "jpeg", "jpg")
        }.take(12)
        val locationRows = column().apply {
            setPadding(dp(20), 0, dp(20), dp(20))
            tag = "noteLocations"
        }
        val readerFlow = column().apply { tag = "noteContent" }
        fun updateReader() {
            readerFlow.removeAllViews()
            var first = true
            val source = CaptureText.display(NoteInfo.strip(NoteState.display(field.text.toString())))
            for (part in InlineMedia.parts(source, editorImages, attachedImages)) when (part) {
                is InlineMedia.Part.Text -> {
                    val text = if (first) reader else TextView(this).apply {
                        setTextColor(design.text); textSize = 16f; typeface = design.regular
                        setPadding(dp(20), dp(8), dp(20), dp(8)); setLineSpacing(dp(5).toFloat(), 1f)
                    }
                    first = false
                    text.paintFlags = if (NoteState.completed(field.text.toString()))
                        text.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                    else text.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
                    richMarkdown.setText(text, part.text, addresses)
                    readerFlow.addView(text, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                is InlineMedia.Part.Photo -> readerFlow.addView(inlinePhoto(part.id, note.id),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
                is InlineMedia.Part.Attachment -> readerFlow.addView(inlineAttachment(part.ref, note.id),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
            locationRows.removeAllViews()
            for (coordinate in NotePresentation.locations(field.text.toString()).take(4)) {
                val address = addresses[coordinate] ?: "Открыть на карте"
                val entry = row().apply {
                    tag = "noteLocation"
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = android.graphics.drawable.RippleDrawable(
                        ColorStateList.valueOf(if (design.dark) 0x33FFFFFF else 0x3348374E),
                        design.panel(design.tint, 12), null)
                    isClickable = true; isFocusable = true
                    contentDescription = "Место записи: $address. Открыть на карте"
                    setOnClickListener { safely {
                        flush()
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$coordinate?q=" + android.net.Uri.encode(coordinate))))
                    } }
                }
                entry.addView(ImageView(this).apply {
                    setImageResource(R.drawable.icon_location)
                    imageTintList = ColorStateList.valueOf(design.secondary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
                val detail = column().apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                detail.addView(label("Место записи", 12f).apply { setTextColor(design.muted) })
                detail.addView(label(address, 14f).apply { setTextColor(design.text) })
                entry.addView(detail, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                entry.addView(label("↗", 18f).apply {
                    setTextColor(design.secondary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
                locationRows.addView(entry, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            }
        }
        val readingScroll = ScrollView(this).apply {
            background = design.panel(design.surface, 20, true)
            addView(column().apply {
                addView(readerFlow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(locationRows, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            visibility = if (sourceMode) View.GONE else View.VISIBLE
        }
        field.visibility = if (sourceMode) View.VISIBLE else View.GONE
        val body = FrameLayout(this).apply {
            addView(readingScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(field, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(16); bottomMargin = dp(8) })
        updateReader()
        addressViewRefresh = {
            if (!isDestroyed && current == note.id && editor === field && reader.isAttachedToWindow) updateReader()
        }
        resolveAddresses(field.text.toString())
        if (selectTitle) { field.requestFocus(); field.setSelection(field.text.length) }
        val tools = row()
        val toolScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tools)
        }
        root.addView(toolScroll)
        toolScroll.visibility = if (sourceMode) View.VISIBLE else View.GONE
        tools.addView(button("Фото"){choosePhoto(note.id)})
        if(editorImages.isNotEmpty())tools.addView(button("Распознать текст"){
            val ids=editorImages.toList()
            if(ids.size==1)recognizePhoto(ids.first(),note.id)
            else AlertDialog.Builder(this).setTitle("Выберите фотографию")
                .setItems(ids.mapIndexed{index,_->"Фото "+(index+1)}.toTypedArray()){_,index->safely{recognizePhoto(ids[index],note.id)}}
                .setNegativeButton("Отмена",null).show()
        })
        tools.addView(button("＋ Связь") { insertLink() }.apply { icon(R.drawable.icon_link) })
        tools.addView(button("Теги") { manageTags() }.apply { icon(R.drawable.icon_tag) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        tools.addView(button("Граф") { flush(); showLocalGraph(vault.read(note.id)) }.apply { icon(R.drawable.icon_graph) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        tools.addView(button("Место") { choosePlace() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        tools.addView(button("Голос") { voiceInput() }.apply { icon(R.drawable.icon_mic) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        val actions = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL; visibility = if (sourceMode) View.GONE else View.VISIBLE }
        actions.addView(button(if (NoteState.completed(note.text)) "Вернуть в работу" else "Готово") {
            flush()
            val fresh = vault.read(note.id)
            try { vault.save(fresh.copy(text = NoteState.setCompleted(fresh.text, !NoteState.completed(fresh.text)))) }
            finally { edit(vault.read(note.id)) }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        actions.addView(button("В календарь") { addToCalendar(vault.read(note.id)) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        root.addView(actions)
        changes(field) { dirty = true; if (!sourceMode) updateReader(); handler.removeCallbacks(autoSave); handler.postDelayed(autoSave, 350) }
    }
    private fun addToCalendar(note: Note, eventTitle: String? = null, dateSource: String = note.text, chooseCalendar: Boolean = false) {
        val coordinate = CaptureLocation.coordinateLine.find(note.text)?.value?.removePrefix("Место записи: ")
        val location = coordinate?.let { addresses[it.replace(" ", "")] ?: it }
        calendarBridge.add(note, eventTitle, dateSource, location, chooseCalendar)
    }
    private fun resolveAddresses(text: String) {
        if (!Geocoder.isPresent()) return
        for (coordinate in NotePresentation.locations(text).take(4)) {
            if (addresses.containsKey(coordinate) || !requestedAddresses.add(coordinate)) continue
            val parts = coordinate.split(',')
            val lat = parts[0].toDoubleOrNull() ?: continue
            val lon = parts[1].toDoubleOrNull() ?: continue
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            val geocoder = Geocoder(applicationContext, Locale.getDefault())
            fun accept(result: List<android.location.Address>) {
                val name = result.firstOrNull()?.getAddressLine(0)?.replace(Regex("\\s+"), " ")?.trim()?.take(300)
                runOnUiThread {
                    if (!isDestroyed) {
                        if (!name.isNullOrBlank()) addresses[coordinate] = name else requestedAddresses.remove(coordinate)
                        addressViewRefresh?.invoke()
                    }
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                try { geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<android.location.Address>) = accept(addresses)
                    override fun onError(errorMessage: String?) { runOnUiThread { requestedAddresses.remove(coordinate) } }
                }) } catch (_: Exception) { requestedAddresses.remove(coordinate) }
            } else addressWorker.execute {
                @Suppress("DEPRECATION")
                runCatching { geocoder.getFromLocation(lat, lon, 1).orEmpty() }.onSuccess(::accept)
                    .onFailure { runOnUiThread { requestedAddresses.remove(coordinate) } }
            }
        }
    }
    private fun suggestPlans() {
        val note = knowledgeSource() ?: return
        AlertDialog.Builder(this).setTitle("Планы и задачи ИИ")
            .setMessage("Передать OpenRouter до 12 000 символов заметки? Запрос может быть платным. Предложения нужно проверить перед добавлением; время события выбирается в календаре.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Анализировать") { _, _ ->
                knowledgeRequest("/api/ai/plans", org.json.JSONObject().put("id", note.id)
                    .put("revision", KnowledgeApi.revision(note.text)).put("consent", true)) { reply ->
                    knowledgeUnchanged(note)
                    val items = PlanSuggestions.parse(note, reply)
                    if (items.isEmpty()) return@knowledgeRequest notice("Явных задач или событий не найдено.")
                    val labels = items.map { item ->
                        (if (item.kind == "event") "Событие: " else "Задача: ") + item.title + "\n«" + item.quote + "»"
                    }
                    AlertDialog.Builder(this).setTitle(if (reply.optBoolean("truncated")) "Первые 12 000 символов · выберите действие" else "Событие — в календарь, задача — в заметку")
                        .setItems(labels.toTypedArray()) { _, index -> safely {
                            knowledgeUnchanged(note)
                            val item = items[index]
                            val title = item.title
                            if (item.kind == "event") addToCalendar(note, title, item.quote)
                            else {
                                val line = "- [ ] " + title
                                AlertDialog.Builder(this).setTitle(title)
                                    .setMessage("Куда добавить задачу? Для передачи в другое приложение откроется системное меню; сохранение завершите в выбранном приложении.")
                                    .setNegativeButton("Отмена", null)
                                    .setNeutralButton("В приложение") { _, _ -> safely {
                                        knowledgeUnchanged(note)
                                        startActivity(Intent.createChooser(PlanSuggestions.share(item), "Передать задачу"))
                                    } }
                                    .setPositiveButton("В заметку") { _, _ -> safely {
                                        knowledgeUnchanged(note)
                                        if (note.text.lines().any { it == line }) notice("Такая задача уже есть в заметке.")
                                        else {
                                            val field = requireNotNull(editor)
                                            val existing = field.text.toString()
                                            val separator = if (existing.endsWith("\n\n")) "" else if (existing.endsWith("\n")) "\n" else "\n\n"
                                            field.setText(existing + separator + line + "\n")
                                            flush()
                                        }
                                    } }.show()
                            }
                        } }.setNegativeButton("Закрыть", null).show()
                }
            }.show()
    }
    private fun thumbnail(id:String,size:Int):ImageView {
        val view=ImageView(this).apply{
            scaleType=ImageView.ScaleType.CENTER_CROP
            background=design.panel(design.tint,8)
            clipToOutline=true
            contentDescription="Фотография"
        }
        photoWorker.execute{
            val bitmap=runCatching{vault.photos.bitmap(id,size*2)}.getOrNull()
            runOnUiThread{if(!isDestroyed && view.isAttachedToWindow && bitmap!=null)view.setImageBitmap(bitmap) else bitmap?.recycle()}
        }
        return view
    }
    private fun openAttachment(ref: AttachmentStore.Ref) {
        if (vault.attachments.read(ref.id) == null) return notice("Вложение пока не загружено. Синхронизируйте библиотеку.")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, packageName + ".camera", vault.attachments.file(ref.id))
        val extension = ref.name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Открыть вложение"))
    }
    private fun inlinePhoto(id: String, noteId: String): View = inlineImage(
        "Фотография. Нажмите для действий, удерживайте для перемещения", { vault.photos.bitmap(id, dp(900).coerceAtMost(1440)) },
        { showPhoto(id, noteId) }, { movePhoto(id, noteId) })

    private fun inlineAttachment(ref: AttachmentStore.Ref, noteId: String): View = inlineImage(
        "Открыть изображение " + ref.name, { vault.attachments.thumbnail(ref.id, dp(900).coerceAtMost(1440)) }, {
            AlertDialog.Builder(this).setTitle(ref.name).setItems(arrayOf("Открыть", "Переместить в тексте")) { _, choice -> safely {
                if (choice == 0) openAttachment(ref) else moveAttachment(ref, noteId)
            } }.setNegativeButton("Отмена", null).show()
        }, { moveAttachment(ref, noteId) })

    private fun inlineImage(description: String, load: () -> android.graphics.Bitmap?, open: () -> Unit, move: () -> Unit): View {
        val image = ImageView(this).apply {
            tag = "inlinePhoto"
            adjustViewBounds = true; maxHeight = dp(440); minimumHeight = dp(120)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = design.panel(design.tint, 12); clipToOutline = true
            contentDescription = description
            isClickable = true; isFocusable = true
            setOnClickListener { safely(open) }
            setOnLongClickListener { safely(move); true }
        }
        val placeholder = label("Загружаем изображение…", 13f).apply {
            setTextColor(design.muted)
            gravity = android.view.Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        var loading = false
        var loaded = false
        fun loadVisible() {
            if (isDestroyed || !image.isAttachedToWindow) return
            val visible = image.isShown && image.getGlobalVisibleRect(android.graphics.Rect())
            if (!visible) {
                if (loaded && image.drawable != null) {
                    image.minimumHeight = image.height.coerceAtLeast(dp(120))
                    image.setImageDrawable(null); placeholder.visibility = View.VISIBLE; loaded = false
                }
                return
            }
            if (loaded || loading) return
            loading = true
            photoWorker.execute {
                val bitmap = runCatching { load() }.getOrNull()
                runOnUiThread {
                    loading = false
                    if (!isDestroyed && image.isAttachedToWindow) {
                        loaded = true
                        if (bitmap != null) { image.setImageBitmap(bitmap); placeholder.visibility = View.GONE }
                        else placeholder.text = "Изображение недоступно · проверьте синхронизацию"
                    } else bitmap?.recycle()
                }
            }
        }
        image.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            private var observer: android.view.ViewTreeObserver? = null
            private val scroll = android.view.ViewTreeObserver.OnScrollChangedListener { loadVisible() }
            private val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener { loadVisible() }
            override fun onViewAttachedToWindow(v: View) {
                observer = v.viewTreeObserver
                observer?.addOnScrollChangedListener(scroll)
                observer?.addOnGlobalLayoutListener(layout)
                v.post { loadVisible() }
            }
            override fun onViewDetachedFromWindow(v: View) {
                observer?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scroll)
                observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
                observer = null
            }
        })
        return FrameLayout(this).apply {
            setPadding(dp(16), 0, dp(16), 0)
            addView(image, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, dp(120), android.view.Gravity.TOP).apply {
                marginStart = dp(16); marginEnd = dp(16)
            })
            addView(View(this@MainActivity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isClickable = false
                background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf((design.surface and 0x00FFFFFF) or 0x55000000, Color.TRANSPARENT))
            }, FrameLayout.LayoutParams(MATCH_PARENT, dp(24), android.view.Gravity.BOTTOM).apply {
                marginStart = dp(16); marginEnd = dp(16)
            })
            addView(ImageButton(this@MainActivity).apply {
                setImageResource(R.drawable.icon_more)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER
                background = design.panel(0x990F0A12.toInt(), 14)
                contentDescription = "Действия с изображением"
                setOnClickListener { safely(open) }
            }, FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.TOP or android.view.Gravity.END).apply {
                marginEnd = dp(22); topMargin = dp(6)
            })
        }
    }
    private fun moveAttachment(ref: AttachmentStore.Ref, noteId: String) {
        flush()
        val note = vault.read(noteId)
        if (ref !in AttachmentStore.refs(note.text)) return
        val source = PhotoStore.strip(note.text)
        val positions = InlineMedia.attachmentPositions(source, ref)
        AlertDialog.Builder(this).setTitle("Переместить изображение")
            .setItems(positions.map { it.label }.toTypedArray()) { _, index -> safely {
                flush()
                val fresh = vault.read(noteId)
                if (fresh.text != note.text) return@safely notice("Заметка изменилась. Выберите место ещё раз.")
                val moved = InlineMedia.moveAttachment(PhotoStore.strip(fresh.text), ref, positions[index].line)
                val updated = fresh.copy(text = PhotoStore.compose(moved, PhotoStore.refs(fresh.text)))
                vault.save(updated); edit(updated)
            } }.setNegativeButton("Отмена", null).show()
    }
    private fun movePhoto(id: String, noteId: String) {
        flush()
        val note = vault.read(noteId)
        if (id !in PhotoStore.refs(note.text)) return
        val source = PhotoStore.strip(note.text)
        val positions = InlineMedia.positions(source, id)
        AlertDialog.Builder(this).setTitle("Переместить фотографию")
            .setItems(positions.map { it.label }.toTypedArray()) { _, index -> safely {
                flush()
                val fresh = vault.read(noteId)
                if (fresh.text != note.text) return@safely notice("Заметка изменилась. Выберите место ещё раз.")
                val moved = InlineMedia.move(PhotoStore.strip(fresh.text), id, positions[index].line)
                val updated = fresh.copy(text = PhotoStore.compose(moved, PhotoStore.refs(fresh.text)))
                vault.save(updated); edit(updated)
            } }.setNegativeButton("Отмена", null).show()
    }
    private fun cameraFile():java.io.File = java.io.File(cacheDir,"camera/capture.jpg")
    private fun choosePhoto(target:String?) {
        flush()
        AlertDialog.Builder(this).setTitle(if(target==null)"Фотозаметка" else "Добавить изображение")
            .setItems(arrayOf("Сделать фото","Выбрать изображение")){_,choice->safely{
                photoTarget=target
                if(choice==0){
                    val file=cameraFile()
                    file.parentFile?.mkdirs();file.delete()
                    val uri=androidx.core.content.FileProvider.getUriForFile(this,packageName+".camera",file)
                    val intent=Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                        .putExtra(android.provider.MediaStore.EXTRA_OUTPUT,uri)
                        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    intent.clipData=android.content.ClipData.newRawUri("Photo",uri)
                    startActivityForResult(intent,9)
                }else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE),8)
            }}.setNegativeButton("Отмена",null).show()
    }
    private fun importPhoto(uri:android.net.Uri?,camera:Boolean) {
        val target=photoTarget
        storePhoto(uri, camera, target, "")
    }

    private fun storePhoto(uri: android.net.Uri?, camera: Boolean, target: String?, suffix: String) {
        photoTarget=null
        val draft=captureDraft
        flush()
        syncing=true
        val progress=AlertDialog.Builder(this).setMessage("Сохранение фотографии…").setCancelable(false).create()
        progress.show()
        worker.execute{
            val result=runCatching{
                val id=if(camera)cameraFile().inputStream().use{vault.photos.importBytes(PhotoStore.bounded(it,32*1024*1024))}
                    else vault.photos.importUri(requireNotNull(uri))
                if(target==null){
                    val body = InlineMedia.append(CaptureText.compose(draft, "Фотозаметка") + suffix, id)
                    vault.create(PhotoStore.append(body, id))
                }else{
                    val note=vault.read(target)
                    val body = InlineMedia.append(PhotoStore.strip(note.text), id)
                    vault.save(note.copy(text=PhotoStore.compose(body, PhotoStore.refs(note.text) + id)))
                }
            }
            if(camera&&result.isSuccess)cameraFile().delete()
            runOnUiThread{
                if(isDestroyed)return@runOnUiThread
                syncing=false;progress.dismiss()
                result.onSuccess{note->
                    if(target==null){
                        if(drafts.edit().remove("text").remove("id").commit())captureDraft=""
                        page="home"
                    }
                    safely{edit(note)}
                    if (target == null) captureLocation.request { location -> safely { attachCaptureLocation(note.id, location) } }
                    Toast.makeText(this,"Фотография сохранена",Toast.LENGTH_SHORT).show()
                }.onFailure{error->
                    if(camera&&cameraFile().exists()){
                        photoTarget=target
                        AlertDialog.Builder(this).setMessage((error.message?:"Не удалось сохранить фотографию")+". Исходный снимок сохранён для повторной попытки.")
                            .setNegativeButton("Закрыть",null).setPositiveButton("Повторить"){_,_->safely{importPhoto(null,true)}}.show()
                    }else notice(error.message?:"Не удалось сохранить фотографию")
                }
                val shared=pendingShare
                if(shared!=null){pendingShare=null;safely{flush();edit(vault.create(shared))}}
                releaseBackground()
            }
        }
    }
    private fun showPhoto(id:String,noteId:String) {
        flush()
        val bitmap=vault.photos.bitmap(id,1200)?:return notice("Изображение пока не загружено. Синхронизируйте библиотеку.")
        val image=ImageView(this).apply{setImageBitmap(bitmap);adjustViewBounds=true;scaleType=ImageView.ScaleType.FIT_CENTER}
        val content=column().apply{setPadding(dp(12),dp(8),dp(12),dp(8))}
        content.addView(image,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT))
        val dialog=AlertDialog.Builder(this).setTitle("Фотография")
            .setView(ScrollView(this).apply{addView(content)})
            .setNegativeButton("Закрыть",null).create()
        content.addView(button("Переместить в тексте"){dialog.dismiss();movePhoto(id,noteId)})
        content.addView(button("Распознать текст"){dialog.dismiss();recognizePhoto(id,noteId)})
        content.addView(button("Убрать из заметки"){
            dialog.dismiss()
            AlertDialog.Builder(this).setMessage("Убрать изображение из этой заметки? История останется.")
                .setNegativeButton("Отмена",null).setPositiveButton("Убрать"){_,_->safely{
                    flush();val n=vault.read(noteId)
                    val updated=n.copy(text=PhotoStore.compose(InlineMedia.withoutMarker(PhotoStore.strip(n.text), id),PhotoStore.refs(n.text).filter{it!=id}))
                    vault.save(updated);edit(updated)
                }}.show()
        })
        dialog.setOnDismissListener{image.setImageDrawable(null);bitmap.recycle()}
        dialog.show()
    }
    private fun reviewOcr(note:Note,id:String,reply:org.json.JSONObject,local:Boolean){
        knowledgeUnchanged(note)
        check(reply.getString("id")==id)
        val text=reply.getString("text")
        if(text.isBlank()){notice("Читаемый текст не обнаружен. Фотография сохранена.");return}
        val field=EditText(this).apply{setText(text);minLines=4;maxLines=10;gravity=android.view.Gravity.TOP}
        AlertDialog.Builder(this).setTitle(if(local)"OCR · локально, проверьте текст" else if(reply.optBoolean("possiblyTruncated"))"OCR · возможно неполный текст" else "OCR · сервер, проверьте текст")
            .setView(field).setNegativeButton("Отмена",null)
            .setPositiveButton("Добавить в заметку"){_,_->safely{
                knowledgeUnchanged(note)
                editor?.setText(editor?.text.toString()+"\n\n"+field.text.toString())
                flush()
            }}.show()
    }
    private fun recognizePhoto(id:String,noteId:String){
        val note=knowledgeSource()?:return
        require(note.id==noteId&&id in PhotoStore.refs(note.text))
        when(mode("ocr")){
            "local" -> installLocalOcr {
                knowledgeUnchanged(note)
                localWork("Распознавание текста",{
                    val bytes=requireNotNull(vault.photos.read(id)){"Фото не найдено"}
                    org.json.JSONObject().put("id",id).put("text",localOcr.recognize(bytes))
                }){reviewOcr(note,id,it,true)}
            }
            "server" -> AlertDialog.Builder(this).setTitle("Распознавание текста")
                .setMessage("Передать сохранённую фотографию вашему серверу и модели OpenRouter? Запрос может быть платным.")
                .setNegativeButton("Отмена",null).setPositiveButton("Распознать"){_,_->
                    knowledgeRequest("/api/ai/ocr",org.json.JSONObject().put("id",id).put("consent",true),
                        prepare={api->vault.photos.push(PhotoStore.append("",id),{path,data,method->api.request(path,data,method)})}){reviewOcr(note,id,it,false)}
                }.show()
        }
    }

    private fun processingSettings(){
        val content=column().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        content.addView(label("Настройки этого устройства. Серверный режим требует отдельного разрешения перед отправкой данных.",14f))
        val controls=linkedMapOf<String,Spinner>()
        for((op,name) in ProcessingPrefs.operations){
            content.addView(label(name,15f).apply{setPadding(0,dp(12),0,0)})
            val spinner=Spinner(this).apply{
                adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,ProcessingPrefs.labels)
                setSelection(ProcessingPrefs.modes.indexOf(processing.mode(op)))
                minimumHeight=dp(48)
                contentDescription=name
            }
            controls[op]=spinner;content.addView(spinner)
        }
        content.addView(label("Локально: правила классификации, извлечение фраз, поиск и связи по словам, OCR Tesseract (русский + английский). Не языковая модель.",13f).apply{setTextColor(muted)})
        val dialog=AlertDialog.Builder(this).setTitle("Обработка заметок").setView(ScrollView(this).apply{addView(content)})
            .setNegativeButton("Отмена",null)
            .setPositiveButton("Сохранить"){_,_->safely{
                processing.save(controls.mapValues{ProcessingPrefs.modes[it.value.selectedItemPosition]})
                notice("Настройки обработки сохранены.")
            }}
            .setNeutralButton("По умолчанию",null).create()
        content.addView(button("Настроить OpenRouter на сервере"){
            dialog.dismiss();showOpenRouterSettings()
        })
        content.addView(button("Языковые пакеты локального OCR"){
            dialog.dismiss();installLocalOcr()
        })
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener{controls.values.forEach{it.setSelection(0)}}
    }
    private fun showOpenRouterSettings(){
        knowledgeRequest("/api/ai/config"){config->
            val content=column().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
            content.addView(label(if(config.getBoolean("configured"))"Ключ настроен на сервере" else "OpenRouter не подключён",16f))
            content.addView(label("Ключ не сохраняется в приложении. Изменения действуют на всех устройствах этого сервера.",13f).apply{setTextColor(muted)})
            content.addView(button("Получить API-ключ"){
                startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://openrouter.ai/keys")))
            })
            val key=EditText(this).apply{
                hint="Новый API-ключ (пусто — сохранить прежний)"
                setSingleLine();inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled=false
                if(android.os.Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
            }
            content.addView(key)
            val models=linkedMapOf<String,EditText>()
            val names=linkedMapOf("model" to "Текст и классификация","embeddingModel" to "Эмбеддинги","visionModel" to "Фото и OCR")
            for((field,title) in names){
                content.addView(label(title,14f).apply{setPadding(0,dp(12),0,0)})
                val input=EditText(this).apply{setSingleLine();setText(config.getString(field));contentDescription=title;hint=config.getJSONObject("recommended").getString(field)}
                models[field]=input;content.addView(input)
            }
            content.addView(button("Рекомендуемые модели"){models.forEach{(name,field)->field.setText(config.getJSONObject("recommended").getString(name))}})
            content.addView(label("Пустое поле модели отключает соответствующие функции на сервере. Сохранение нового ключа проверяет его через OpenRouter. Тест ключа не отправляет заметки.",13f).apply{setTextColor(muted)})
            fun save(action:String){
                val request=org.json.JSONObject().put("revision",config.getString("revision")).put("keyAction",action)
                models.forEach{(name,field)->request.put(name,field.text.toString().trim())}
                if(action=="replace")request.put("apiKey",key.text.toString().trim())
                key.text.clear()
                knowledgeRequest("/api/ai/config",request,"PUT"){notice("Настройки OpenRouter сохранены на сервере. Перезапуск не нужен.")}
            }
            val dialog=AlertDialog.Builder(this).setTitle("OpenRouter · сервер").setView(ScrollView(this).apply{addView(content)})
                .setNegativeButton("Отмена",null).setPositiveButton("Сохранить"){_,_->safely{
                    save(if(key.text.toString().isBlank())"keep" else "replace")
                }}.create()
            content.addView(button("Проверить сохранённый ключ"){dialog.dismiss();knowledgeRequest("/api/ai/config/test",org.json.JSONObject()){notice("OpenRouter подтвердил ключ.")}})
            if(config.getBoolean("configured"))content.addView(button("Отключить ключ на сервере"){
                AlertDialog.Builder(this).setMessage("Отключить OpenRouter для всех устройств? Локальная обработка останется доступной.")
                    .setNegativeButton("Отмена",null).setPositiveButton("Отключить"){_,_->safely{dialog.dismiss();save("remove")}}.show()
            })
            dialog.setOnDismissListener{key.text.clear()}
            // Positive button captures the value before the dialog's dismiss callback.
            dialog.show()
        }
    }
    private fun localWork(message:String,operation:()->org.json.JSONObject,result:(org.json.JSONObject)->Unit){
        if(syncing)return
        val progress=AlertDialog.Builder(this).setTitle(message).setMessage("На этом устройстве…").setCancelable(false).create()
        progress.show();syncing=true
        worker.execute{
            val response=runCatching(operation)
            runOnUiThread{
                if(isDestroyed)return@runOnUiThread
                syncing=false;progress.dismiss()
                response.onSuccess{safely{result(it)}}.onFailure{notice(it.message?:"Не удалось выполнить локальную обработку")}
                val shared=pendingShare
                if(shared!=null){pendingShare=null;safely{flush();edit(vault.create(shared))}}
                releaseBackground()
            }
        }
    }
    private fun installLocalOcr(after:(()->Unit)?=null){
        if(localOcr.ready()){if(after!=null)after() else notice("Русский и английский пакеты OCR уже установлены.");return}
        AlertDialog.Builder(this).setTitle("Локальное распознавание")
            .setMessage("Загрузить языковые пакеты Tesseract (русский и английский, около 8 МБ) из официального репозитория? Фотографии не отправляются. После загрузки OCR работает без сети.")
            .setNegativeButton("Отмена",null).setPositiveButton("Загрузить"){_,_->
                localWork("Установка OCR",{localOcr.install();org.json.JSONObject()}){if(after!=null)after() else notice("Локальное OCR готово.")}
            }.show()
    }
    private fun mode(op:String):String?{
        val value=processing.mode(op)
        if(value=="off"){notice("Операция выключена. Измените режим в разделе «Обработка заметок».");return null}
        return value
    }
    private fun showSummary(){
        val note=knowledgeSource()?:return
        when(mode("summary")){
            "local" -> localWork("Краткое содержание",{org.json.JSONObject().put("summary",LocalProcessing.summary(note.text))}){reply->
                knowledgeUnchanged(note);notice("Извлечение ключевых фраз · локально\n\n"+reply.getString("summary"))
            }
            "server" -> AlertDialog.Builder(this).setMessage("Передать OpenRouter до 12 000 символов этой заметки? Возможна оплата.")
                .setNegativeButton("Отмена",null).setPositiveButton("Продолжить"){_,_->
                    knowledgeRequest("/api/summary",org.json.JSONObject().put("id",note.id).put("revision",KnowledgeApi.revision(note.text)).put("consent",true)){
                        knowledgeUnchanged(note);notice("Резюме OpenRouter\n\n"+it.getString("summary"))
                    }
                }.show()
        }
    }

    private fun knowledgeRequest(path: String, data: org.json.JSONObject? = null,
                                 method: String = if (data == null) "GET" else "POST",
                                 prepare: (KnowledgeApi)->Unit = {},
                                 result: (org.json.JSONObject) -> Unit) {
        if (syncing) return
        val connection = BackgroundSync.credentials(this) ?: return notice("Сначала подключите сервер.")
        val progress = AlertDialog.Builder(this).setTitle("Морошка · ИИ")
            .setMessage("Выполняется запрос…").setCancelable(false).create()
        progress.show()
        syncing = true
        worker.execute {
            val response = runCatching { val api=KnowledgeApi(connection.first,connection.second);prepare(api);api.request(path,data,method) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                syncing = false
                progress.dismiss()
                response.onSuccess { safely { result(it) } }
                    .onFailure { notice(it.message ?: "Не удалось выполнить запрос") }
                val shared = pendingShare
                if (shared != null) { pendingShare = null; safely { flush(); edit(vault.create(shared)) } }
                releaseBackground()
            }
        }
    }
    private fun knowledgeSource(): Note? {
        flush()
        val id = current ?: return null
        return vault.read(id)
    }
    private fun knowledgeUnchanged(note: Note) {
        flush()
        check(current == note.id && vault.read(note.id).text == note.text) { "Заметка изменилась. Повторите запрос." }
    }
    private fun reviewSuggestions(note:Note,reply:org.json.JSONObject,local:Boolean){
        knowledgeUnchanged(note)
        check(reply.getString("id")==note.id && reply.getString("revision")==KnowledgeApi.revision(note.text))
        val heading=reply.getString("title")
        val category=reply.getString("category")
        val array=reply.getJSONArray("tags")
        val tags=(0 until array.length()).map{array.getString(it)}
        KnowledgeApi.metadata(note.text,heading,tags,category)
        val choices=listOf("Заголовок: "+heading,"Тип: "+KnowledgeApi.labels.getValue(category))+tags.map{"#"+it}
        val selected=BooleanArray(choices.size)
        fun accept(all:Boolean){
            knowledgeUnchanged(note)
            val updated=KnowledgeApi.metadata(note.text,if(all||selected[0])heading else null,
                tags.filterIndexed{i,_->all||selected[i+2]},if(all||selected[1])category else null)
            editor?.setText(NoteInfo.strip(PhotoStore.strip(updated)));flush()
        }
        AlertDialog.Builder(this).setTitle(if(local)"Предложения · локальные правила" else if(reply.optBoolean("truncated"))"Предложения ИИ · первые 12 000 символов" else "Предложения ИИ · сервер")
            .setMultiChoiceItems(choices.toTypedArray(),selected){_,i,v->selected[i]=v}
            .setNegativeButton("Отклонить",null)
            .setNeutralButton("Принять все"){_,_->safely{accept(true)}}
            .setPositiveButton("Принять выбранное"){_,_->safely{accept(false)}}.show()
    }
    private fun showAiSuggestions(){
        val note=knowledgeSource()?:return
        when(mode("metadata")){
            "local" -> localWork("Предложения",{LocalProcessing.metadata(note)}){reviewSuggestions(note,it,true)}
            "server" -> AlertDialog.Builder(this).setTitle("Предложения ИИ")
                .setMessage("Передать OpenRouter до 12 000 символов этой заметки? Запрос может быть платным. Сначала синхронизируйте её.")
                .setNegativeButton("Отмена",null).setPositiveButton("Анализировать"){_,_->
                    knowledgeRequest("/api/ai/analyze",org.json.JSONObject().put("id",note.id).put("revision",KnowledgeApi.revision(note.text)).put("consent",true)){reviewSuggestions(note,it,false)}
                }.show()
        }
    }
    private fun showSemanticSearch() {
        val selectedMode=mode("search")?:return
        if(selectedMode=="local"){
            val input=EditText(this).apply{hint="Слова или фраза";setSingleLine()}
            AlertDialog.Builder(this).setTitle("Расширенный поиск · локально").setView(input)
                .setMessage("Ранжирование по совпадению слов, без отправки запроса на сервер.")
                .setNegativeButton("Отмена",null).setPositiveButton("Найти"){_,_->safely{
                    val query=input.text.toString().trim();require(query.isNotBlank()){"Введите запрос"}
                    localWork("Поиск",{LocalProcessing.rank(query,vault.all())}){showKnowledgeResults(it,null,true)}
                }}.show()
            return
        }
        knowledgeRequest("/api/ai/status") { status ->
            val enabled=status.optBoolean("enabled")
            val pending=status.getJSONArray("pending")
            val actions=mutableListOf("Удалить векторный индекс")
            if(enabled){
                actions.add(0,"Смысловой поиск")
                if(pending.length()>0)actions.add(0,"Индексировать следующие "+pending.length()+" заметок")
            }
            AlertDialog.Builder(this).setTitle(if(enabled) "Индекс: "+status.getInt("indexed")+" из "+status.getInt("total")
                else "Модель эмбеддингов не настроена")
                .setItems(actions.toTypedArray()){_,i->safely{
                    when {
                        actions[i].startsWith("Индексировать") -> AlertDialog.Builder(this)
                            .setMessage("Передать OpenRouter до 12 000 символов каждой выбранной заметки? Возможна оплата.")
                            .setNegativeButton("Отмена",null).setPositiveButton("Индексировать"){_,_->
                                knowledgeRequest("/api/ai/index",org.json.JSONObject().put("notes",pending).put("consent",true)){ showSemanticSearch() }
                            }.show()
                        actions[i]=="Удалить векторный индекс" -> AlertDialog.Builder(this).setMessage("Удалить индекс сервера? Сами заметки останутся.")
                            .setNegativeButton("Отмена",null).setPositiveButton("Удалить"){_,_->
                                knowledgeRequest("/api/ai/index",null,"DELETE"){ notice("Индекс удалён.") }
                            }.show()
                        else -> {
                            val input=EditText(this).apply{hint="Поиск по смыслу";setSingleLine();filters=arrayOf(android.text.InputFilter.LengthFilter(1000))}
                            AlertDialog.Builder(this).setTitle("Смысловой запрос").setView(input)
                                .setMessage("Запрос будет передан OpenRouter для расчёта эмбеддинга.")
                                .setNegativeButton("Отмена",null).setPositiveButton("Найти"){_,_->safely{
                                    val query=input.text.toString().trim()
                                    require(query.isNotEmpty()){"Введите запрос"}
                                    knowledgeRequest("/api/ai/search",org.json.JSONObject().put("query",query).put("consent",true)){ reply ->
                                        showKnowledgeResults(reply,null)
                                    }
                                }}.show()
                        }
                    }
                }}.setNegativeButton("Закрыть",null).show()
        }
    }
    private fun showSemanticLinks() {
        val note=knowledgeSource() ?: return
        when(mode("links")){
            "local" -> localWork("Предложения связей",{LocalProcessing.rank(PhotoStore.strip(note.text),vault.all(),note.id)}){showKnowledgeResults(it,note,true)}
            "server" -> knowledgeRequest("/api/ai/related",org.json.JSONObject().put("id",note.id)
                .put("revision",KnowledgeApi.revision(note.text))){ reply -> showKnowledgeResults(reply,note) }
        }
    }
    private fun showKnowledgeResults(reply: org.json.JSONObject,source:Note?,local:Boolean=false) {
        val array=reply.getJSONArray("notes")
        if(array.length()==0)return notice(if(local)"Совпадений по словам нет." else "Похожих индексированных заметок пока нет.")
        val results=(0 until array.length()).map{array.getJSONObject(it)}
        val titles=results.map{it.getString("title")}
        AlertDialog.Builder(this).setTitle(if(source==null)"Результаты поиска" else "Предложения смысловых связей")
            .setItems(titles.toTypedArray()){_,i->safely{
                val row=results[i]
                val target=vault.all().firstOrNull{it.id==row.getString("id")}
                check(target!=null && KnowledgeApi.revision(target.text)==row.getString("revision")){"Целевая заметка изменилась. Повторите поиск."}
                if(source==null)edit(target)
                else {
                    knowledgeUnchanged(source)
                    AlertDialog.Builder(this).setMessage("Добавить вики-ссылку на «"+target.title+"»? "+if(local)"Сходство слов." else "Сходство эмбеддингов.")
                        .setNegativeButton("Отмена",null).setPositiveButton("Связать"){_,_->safely{
                            knowledgeUnchanged(source)
                            val actual=vault.read(target.id)
                            check(actual.text==target.text){"Целевая заметка изменилась."}
                            editor?.setText(NoteInfo.strip(PhotoStore.strip(KnowledgeApi.link(source.text,actual.title,vault.all().map{it.title},source.links))))
                            flush()
                        }}.show()
                }
            }}.setNegativeButton("Закрыть",null).show()
    }

    private fun renameTitle() {
        val field = editor ?: return
        val input = EditText(this).apply {
            setSingleLine()
            setText(vault.read(requireNotNull(current)).title)
            selectAll()
        }
        AlertDialog.Builder(this).setTitle("Заголовок").setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить") { _, _ -> safely {
                field.setText(MarkdownMetadata.rename(field.text.toString(), input.text.toString()))
                flush()
            } }.show()
    }

    private fun manageTags() {
        val field = editor ?: return
        val tags = MarkdownMetadata.tags(field.text.toString())
        val options = listOf("Добавить тег") + tags.map { "Удалить #$it" }
        AlertDialog.Builder(this).setTitle("Теги").setItems(options.toTypedArray()) { _, index ->
            if (index == 0) {
                val input = EditText(this).apply { hint = "Название тега"; setSingleLine() }
                AlertDialog.Builder(this).setTitle("Новый тег").setView(input)
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Добавить") { _, _ -> safely {
                        field.setText(MarkdownMetadata.add(field.text.toString(), input.text.toString()))
                        flush()
                    } }.show()
            } else safely {
                field.setText(MarkdownMetadata.remove(field.text.toString(), tags[index - 1]))
                flush()
            }
        }.show()
    }

    private fun removeLink() {
        val field = editor ?: return
        val links = Note(requireNotNull(current), field.text.toString()).links.distinct()
        if (links.isEmpty()) return notice("В заметке пока нет исходящих связей.")
        AlertDialog.Builder(this).setTitle("Удалить связь").setItems(links.toTypedArray()) { _, index ->
            field.setText(MarkdownMetadata.removeLink(field.text.toString(), links[index]))
            safely { flush() }
        }.show()
    }

    private fun showLocalGraph(note: Note) {
        val all = vault.recent()
        val related = listOf(note) + all.filter { other ->
            other.id != note.id && (note.links.any { it.equals(other.title, true) } ||
                other.links.any { it.equals(note.title, true) })
        }
        val container = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        lateinit var dialog: AlertDialog
        val graph = KnowledgeGraph(this, related, { target -> dialog.dismiss(); edit(target) }, { from, to ->
            notice("«" + from.title + "» содержит ссылку на «" + to.title + "».")
        }, centerFirst = true)
        graph.background = design.graphPanel()
        graph.clipToOutline = true
        container.addView(graph, LinearLayout.LayoutParams(MATCH_PARENT, dp(240)))
        related.forEach { target -> container.addView(button(target.title) { dialog.dismiss(); edit(target) }) }
        dialog = AlertDialog.Builder(this).setTitle("Связи заметки").setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Закрыть", null).create()
        dialog.show()
    }

    private fun choosePlace() {
        val preferences = getSharedPreferences("places", MODE_PRIVATE)
        val suggestions = preferences.getString("recent", "").orEmpty().split("\n").filter { it.isNotBlank() }
        val field = AutoCompleteTextView(this).apply {
            hint = "Город или место"
            setSingleLine()
            threshold = 1
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, suggestions))
        }
        placeField = field
        val content = column()
        content.setPadding(dp(20), 0, dp(20), 0)
        content.addView(field)
        content.addView(button("Определить местоположение") {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION), 7)
            else locate()
        })
        AlertDialog.Builder(this).setTitle("Место").setView(content)
            .setNegativeButton("Отмена") { _, _ -> placeField = null }
            .setPositiveButton("Добавить") { _, _ ->
                val name = field.text.toString().trim().replace("\n", " ")
                placeField = null
                if (name.isNotEmpty()) {
                    preferences.edit().putString("recent", (listOf(name) + suggestions.filterNot { it.equals(name, true) }).take(10).joinToString("\n")).apply()
                    editor?.let { text ->
                        val end = text.text.indexOf('\n').let { if (it < 0) text.length() else it }
                        text.text.insert(end, " · " + name)
                    }
                }
            }.show()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CaptureLocation.REQUEST) captureLocation.permissionResult()
        if (requestCode == CalendarBridge.REQUEST) calendarBridge.permissionResult()
        if (requestCode == 7 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) locate()
    }
    private fun locate() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val location = manager.getProviders(true).mapNotNull { provider ->
            try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
        }.maxByOrNull { it.time }
        if (location == null) {
            notice("Местоположение пока недоступно. Введите место вручную.")
            return
        }
        worker.execute {
            val place = try {
                @Suppress("DEPRECATION")
                val address = Geocoder(this, Locale.getDefault()).getFromLocation(location.latitude, location.longitude, 1)?.firstOrNull()
                listOfNotNull(address?.locality, address?.subLocality).distinct().joinToString(", ")
            } catch (_: Exception) { "" }
            runOnUiThread {
                if (place.isEmpty()) notice("Место не найдено. Введите его вручную.")
                else placeField?.setText(place)
            }
        }
    }
    private fun insertLink() {
        flush()
        val available = vault.all().filter { it.id != current }
        if (available.isEmpty()) {
            notice("Сначала создайте ещё одну заметку.")
            return
        }
        AlertDialog.Builder(this).setTitle("Добавить связь")
            .setItems(available.map { it.title }.toTypedArray()) { _, index ->
                val field = editor ?: return@setItems
                val start = field.selectionStart.coerceAtLeast(0)
                val end = field.selectionEnd.coerceAtLeast(start)
                field.text.replace(start, end, "[[" + available[index].title + "]]")
            }.show()
    }
    private fun voiceInput(requestCode: Int = 3) {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Продиктуйте текст заметки")
            startActivityForResult(intent, requestCode)
        } catch (e: android.content.ActivityNotFoundException) {
            notice("На устройстве не найдено приложение для распознавания речи.")
        }
    }
    private fun connections(note: Note) {
        val all = vault.all()
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        for (name in note.links.distinct()) {
            val matches = all.filter { it.title.equals(name, true) }
            if (matches.isEmpty()) entries.add("Создать · $name" to {
                val created = vault.create("# $name\n\n")
                edit(created)
                captureLocation.request { suffix -> safely { attachCaptureLocation(created.id, suffix) } }
            })
            for (target in matches) entries.add("→ " + target.title to { edit(target) })
        }
        for (source in all.filter { it.id != note.id && it.links.any { s -> s.equals(note.title, true) } }) {
            entries.add("← " + source.title to { edit(source) })
        }
        if (entries.isEmpty()) return notice("Добавьте [[Название]] для связи с другой заметкой.")
        AlertDialog.Builder(this).setTitle("Связи").setItems(entries.map { it.first }.toTypedArray()) { _, i -> safely(entries[i].second) }.show()
    }
    private fun installServer() {
        val content = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val host = EditText(this).apply {
            hint = "IP-адрес или домен сервера"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val password = EditText(this).apply {
            hint = "Пароль root"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        content.addView(host)
        content.addView(password)
        content.addView(label("Сервер должен быть доступен по SSH, а порты 80 и 443 — из интернета.", 14f))
        val dialog = AlertDialog.Builder(this).setTitle("Свой сервер").setView(content)
            .setNegativeButton("Отмена", null).setPositiveButton("Развернуть", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val address = host.text.toString().trim()
                val secret = password.text.toString().toByteArray(Charsets.UTF_8)
                if (address.isBlank() || secret.isEmpty()) {
                    secret.fill(0)
                    notice("Введите адрес и пароль root.")
                    return@setOnClickListener
                }
                password.text.clear()
                dialog.dismiss()
                val status = label("Подключение…", 16f).apply { setPadding(dp(24), dp(16), dp(24), dp(16)) }
                val progressDialog = AlertDialog.Builder(this).setTitle("Развёртывание сервера")
                    .setView(status).setNegativeButton("В фоне", null).setCancelable(false).create()
                progressDialog.show()
                worker.execute {
                    val result = runCatching {
                        ServerInstaller(this) { fingerprint ->
                            val latch = java.util.concurrent.CountDownLatch(1)
                            var accepted = false
                            runOnUiThread {
                                if (isDestroyed) { latch.countDown(); return@runOnUiThread }
                                AlertDialog.Builder(this).setTitle("Проверьте SSH-ключ сервера")
                                    .setMessage(fingerprint + "\n\nСверьте отпечаток с данными вашего VPS-провайдера.")
                                    .setPositiveButton("Совпадает") { _, _ -> accepted = true; latch.countDown() }
                                    .setNegativeButton("Отмена") { _, _ -> latch.countDown() }
                                    .setOnCancelListener { latch.countDown() }.show()
                            }
                            latch.await(90, java.util.concurrent.TimeUnit.SECONDS) && accepted
                        }.install(address, secret) { message -> runOnUiThread { status.text = message } }.also { (url, key) ->
                            check(settings.edit().putString("url", url).putString("key", key).commit()) {
                                "Сервер готов, но настройки подключения не сохранились. Повторите подключение."
                            }
                        }
                    }
                    secret.fill(0)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        progressDialog.dismiss()
                        result.onSuccess { (url, key) ->
                            Toast.makeText(this, "Сервер готов. Синхронизируем заметки.", Toast.LENGTH_LONG).show()
                            safely { synchronize(url, key) }
                        }.onFailure { notice(it.message ?: "Не удалось развернуть сервер") }
                    }
                }
            }
        }
        dialog.show()
    }
    private fun pairDevice() {
        val address = settings.getString("url", "").orEmpty()
        val token = settings.getString("key", "").orEmpty()
        if (address.isBlank() || token.isBlank()) {
            notice("Сначала подключите этот телефон к своему серверу.")
            return
        }
        val content = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        content.addView(label("Откройте на компьютере адрес:", 16f))
        content.addView(label(address, 18f).apply { setTextIsSelectable(true); setPadding(0, dp(6), 0, dp(6)) })
        content.addView(button("Поделиться адресом") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, address), "Адрес Moroshka Notes"))
        })
        content.addView(label("На компьютере нажмите «Подключение» и введите показанный код:", 16f))
        val code = EditText(this).apply {
            hint = "8 цифр"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(8))
            contentDescription = "Код с компьютера"
        }
        content.addView(code)
        val dialog = AlertDialog.Builder(this).setTitle("Подключить компьютер").setView(content)
            .setNegativeButton("Отмена", null).setPositiveButton("Подтвердить", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = code.text.toString()
                if (!value.matches(Regex("[0-9]{8}"))) {
                    code.error = "Введите 8 цифр"
                    return@setOnClickListener
                }
                val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                confirm.isEnabled = false
                worker.execute {
                    val result = runCatching {
                        val conn = java.net.URL(address + "/pair/approve").openConnection() as javax.net.ssl.HttpsURLConnection
                        try {
                            conn.instanceFollowRedirects = false
                            conn.connectTimeout = 12000
                            conn.readTimeout = 15000
                            conn.requestMethod = "POST"
                            conn.doOutput = true
                            conn.setRequestProperty("Authorization", "Bearer $token")
                            conn.setRequestProperty("Content-Type", "application/json")
                            conn.outputStream.use { it.write(org.json.JSONObject().put("code", value).toString().toByteArray(Charsets.UTF_8)) }
                            when (conn.responseCode) {
                                in 200..299 -> Unit
                                401 -> error("Проверьте ключ сервера на этом телефоне.")
                                404 -> error("Код не найден или истёк. Получите новый код на компьютере.")
                                else -> error("Не удалось подключить устройство. Код ответа: ${conn.responseCode}")
                            }
                        } finally { conn.disconnect() }
                    }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        confirm.isEnabled = true
                        result.onSuccess {
                            dialog.dismiss()
                            Toast.makeText(this, "Компьютер подключён", Toast.LENGTH_LONG).show()
                        }.onFailure { code.error = it.message ?: "Сервер недоступен" }
                    }
                }
            }
        }
        dialog.show()
    }
    private fun connection() {
        val fields = column()
        val url = EditText(this).apply { hint = "https://notes.example.org"; setSingleLine(); setText(settings.getString("url","")) }
        val key = EditText(this).apply {
            hint = "Ключ синхронизации"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(settings.getString("key",""))
        }
        fields.addView(url); fields.addView(key)
        AlertDialog.Builder(this).setTitle("Свой сервер").setView(fields).setNegativeButton("Отмена",null)
            .setPositiveButton("Синхронизировать") { _, _ -> safely {
                val address = url.text.toString().trim().trimEnd('/')
                val uri = URI(address)
                require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.rawQuery == null &&
                    uri.rawFragment == null && uri.path.isNullOrEmpty()) { "Укажите HTTPS-адрес сервера без пути" }
                val token = key.text.toString().trim()
                require(token.isNotBlank()) { "Введите ключ сервера" }
                settings.edit().putString("url", address).putString("key",token).apply()
                synchronize(address, token)
            } }.show()
    }
    private fun synchronize(url: String, key: String) {
        flush(); syncing = true; root.removeAllViews(); root.addView(label("Синхронизация…",22f))
        val epoch = SyncAccess.epoch()
        worker.execute {
            val result = runCatching { vault.sync(url, key, { SyncAccess.sameEpoch(epoch) }) }
            if (SyncAccess.sameEpoch(epoch)) {
                result.onSuccess { BackgroundSync.record(applicationContext,
                    if (it == 0) "Синхронизировано" else "Сохранены конфликтные копии: $it", true) }
                    .onFailure { BackgroundSync.record(applicationContext, "Последний обмен не завершён") }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                syncing = false; library()
                val shared = pendingShare
                if (shared != null) { pendingShare = null; safely { edit(vault.create(shared)) } }
                result.onSuccess {
                    if (it > 0) notice("Обе версии сохранены. Конфликтных копий: $it. Проверьте их и повторите синхронизацию.")
                    else Toast.makeText(this,"Синхронизировано",Toast.LENGTH_SHORT).show()
                }.onFailure { notice(it.message ?: "Сервер недоступен") }
                releaseBackground()
            }
        }
    }
    @Deprecated("Platform document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (resultCode != RESULT_OK) {
            if(requestCode==9)cameraFile().delete()
            if(requestCode==8||requestCode==9)photoTarget=null
            return
        }
        SyncAccess.enter(syncOwner)
        if(requestCode==8||requestCode==9){safely{importPhoto(data?.data,requestCode==9)};return}
        if (requestCode == 11) { data?.data?.let { importMarkdownArchive(it) }; return }
        if (requestCode == 5) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            captureDraft = if (captureDraft.isBlank()) spoken else "$captureDraft $spoken"
            drafts.edit().putString("text", captureDraft).apply()
            page = "home"
            library()
            return
        }
        if (requestCode == 3) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            editor?.let { field ->
                val start = field.selectionStart.coerceAtLeast(0)
                val end = field.selectionEnd.coerceAtLeast(start)
                field.text.replace(start, end, spoken)
            }
            return
        }
        val uri = data?.data ?: return
        safely {
            if (requestCode == 4) {
                DocumentBackup(this).connect(uri, vault)
                library()
                notice("Папка подключена. Новые версии заметок будут сохраняться в ней. После переустановки выберите эту папку снова.")
            } else if (requestCode == 6) {
                archiveWork("Сохранение архива…") {
                    val notes = vault.all()
                    val bytes = BackupArchive.encode(notes,vault.photos::read,vault.attachments::read)
                    requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes); it.flush() }
                    "Архив сохранён. Заметок: " + notes.size
                }
            } else if (requestCode == 7) {
                archiveWork("Восстановление архива…") {
                    val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { BackupArchive.read(it) }
                    val result = vault.restoreArchive(bytes)
                    "Добавлено: " + result.added + ". Уже есть: " + result.skipped +
                        ". Конфликтных копий: " + result.conflicts + "."
                }
            } else if (requestCode == 1) {
                val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        require(out.size() + n <= 512 * 1024) { "Файл больше 512 КиБ" }; out.write(buffer,0,n)
                    }
                    out.toByteArray()
                }
                edit(vault.create(bytes.toString(Charsets.UTF_8)))
            } else if (requestCode == 10) {
                val id = requireNotNull(exportId)
                exportId = null
                archiveWork("Сохранение заметки с вложениями…") {
                    val bytes = BackupArchive.encode(listOf(vault.read(id)),vault.photos::read,vault.attachments::read)
                    requireNotNull(contentResolver.openOutputStream(uri,"wt")).use{it.write(bytes);it.flush()}
                    "Заметка и её вложения сохранены в переносимый архив."
                }
            } else if (requestCode == 2) {
                val note = vault.read(requireNotNull(exportId))
                requireNotNull(contentResolver.openOutputStream(uri,"wt")).use { it.write(note.text.toByteArray(Charsets.UTF_8)) }
                if(PhotoStore.refs(note.text).isNotEmpty())notice("Markdown содержит ссылки на фотографии. Для переноса файлов выберите «Экспорт заметки с вложениями» в меню редактора.")
                exportId = null
            }
        }
    }
}
