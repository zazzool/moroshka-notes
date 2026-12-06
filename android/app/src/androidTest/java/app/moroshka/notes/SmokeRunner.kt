package app.moroshka.notes

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Button
import android.content.res.Configuration
import android.graphics.Color
import android.speech.RecognizerIntent
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Run on a disposable debug installation. Optional HTTPS fixture is local to the emulator. */
class SmokeRunner : Instrumentation() {
    private lateinit var args: Bundle
    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }
    private fun findEditor(view: View): EditText? {
        if (view is EditText && view.contentDescription == "Текст Markdown") return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findEditor(view.getChildAt(i))?.let { return it }
        }
        return null
    }
    private fun find(view: View, predicate: (View) -> Boolean): View? {
        if (predicate(view)) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            find(view.getChildAt(index), predicate)?.let { return it }
        }
        return null
    }

    private fun designFixture(): String {
        val draftPreferences = targetContext.getSharedPreferences("capture_draft", 0)
        val originalDraft = draftPreferences.getString("text", null)
        val originalDraftID = draftPreferences.getString("id", null)
        val fixture = "Дизайн " + java.util.UUID.randomUUID()
        val target = Vault(targetContext).create("# Цель " + fixture + "\n")
        var created: Note? = null
        val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        try {
            for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                val config = Configuration(targetContext.resources.configuration)
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                val palette = Design(targetContext.createConfigurationContext(config))
                fun contrast(a: Int, b: Int): Double {
                    val x = Color.luminance(a).toDouble()
                    val y = Color.luminance(b).toDouble()
                    return (maxOf(x, y) + .05) / (minOf(x, y) + .05)
                }
                check(contrast(palette.text, palette.surface) >= 4.5)
                check(contrast(palette.muted, palette.background) >= 4.5)
                check(palette.gradient.all { contrast(Color.WHITE, it) >= 4.5 })
            }
            check(targetContext.resources.getFont(R.font.manrope) != null)
            check(targetContext.getDrawable(R.mipmap.moroshka_launcher) is android.graphics.drawable.AdaptiveIconDrawable)
            for (asset in listOf(R.drawable.cloudberry, R.drawable.landscape_cloudberry,
                R.drawable.landscape_dawn, R.drawable.landscape_sunset, R.drawable.landscape_night,
                R.drawable.illustration_ideas, R.drawable.illustration_knowledge,
                R.drawable.illustration_connections, R.drawable.illustration_balance, R.drawable.illustration_search)) {
                check(targetContext.getDrawable(asset) != null)
            }
            val source = "# Исходный\n\nТекст #тег\n\n\u0060\u0060\u0060\n#код\n\u0060\u0060\u0060"
            check(MarkdownMetadata.tags(source) == listOf("тег"))
            check("#код" in MarkdownMetadata.remove(source, "тег"))
            check("Текст #тег" in MarkdownMetadata.rename(source, "Новое"))
            val codeOnly = "\u0060\u0060\u0060\n# Код\n\u0060\u0060\u0060"
            check(MarkdownMetadata.rename(codeOnly, "Название") == "# Название\n\n" + codeOnly)
            check("новый" in MarkdownMetadata.tags(MarkdownMetadata.add(source, "новый")))
            val withWhitespace = source + "  \n"
            check(MarkdownMetadata.add(withWhitespace, "новый").startsWith(withWhitespace))

            runOnMainSync {
                val root = activity.window.decorView
                check(find(root) { it.tag == "homeHero" } == null)
                check(!DocumentBackup(targetContext).ready)
                check(find(root) { it.tag == "backupProtection" } != null)
                check(find(root) { it is Button && it.text.toString() == "Выбрать папку" } != null)
                for (description in listOf("Поиск", "Действия библиотеки")) {
                    val icon = requireNotNull(find(root) { it is android.widget.ImageButton && it.contentDescription == description })
                    check((icon as android.widget.ImageButton).scaleType == android.widget.ImageView.ScaleType.CENTER)
                }
                val fix = android.location.Location("gps").apply {
                    latitude = 69.123456
                    longitude = -30.654321
                    accuracy = 8f
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
                }
                check(CaptureLocation.usable(fix))
                val suffix = CaptureLocation.suffix(fix)
                check(suffix.trim() == "Место записи: 69.123456, -30.654321")
                check(PhotoStore.preview("# Север\n\nТундра" + suffix) == "Тундра")
                fix.accuracy = 300f
                check(!CaptureLocation.usable(fix))
                fix.accuracy = 8f
                fix.elapsedRealtimeNanos -= 40_000_000_000L
                check(!CaptureLocation.usable(fix))
                val capture=requireNotNull(find(root){it.tag=="bottomCapture"})
                val pos=IntArray(2);capture.getLocationOnScreen(pos)
                check(pos[1]>=root.height/2){"Capture must be in the lower half"}
                val field = find(root) { it is EditText && it.contentDescription == "Текст новой заметки" } as EditText
                field.setText(fixture)
                val resultMethod = activity.javaClass.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Intent::class.java)
                resultMethod.isAccessible = true
                resultMethod.invoke(activity, 5, Activity.RESULT_CANCELED, null)
                check(field.text.toString() == fixture)
                val speech = Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("голос"))
                resultMethod.invoke(activity, 5, Activity.RESULT_OK, speech)
                val updated = find(activity.window.decorView) { it is EditText && it.contentDescription == "Текст новой заметки" } as EditText
                check(updated.text.toString().contains("голос"))
                updated.setText(fixture + " [[" + target.title + "]] #тест")
                val save = find(activity.window.decorView) { it is Button && it.text.toString() == "Сохранить" } as Button
                check(save.performClick())
                check(find(activity.window.decorView){it.tag=="bottomCapture"}!=null)
                check(find(activity.window.decorView){it.contentDescription?.toString()?.contains(fixture)==true}!=null)
            }
            created = Vault(targetContext).all().single { it.title.startsWith(fixture) }
            runOnMainSync {
                val root = activity.window.decorView
                val search = find(root) { it is Button && it.text.toString() == "Поиск" } as Button
                check(search.performClick())
                val input = find(activity.window.decorView) { it is EditText && it.contentDescription == "Поиск по заметкам" } as EditText
                input.setText(fixture)
                check(find(activity.window.decorView) { it.contentDescription?.toString()?.contains(created!!.title) == true } != null)
                val links = find(activity.window.decorView) { it is Button && it.text.toString() == "Связи" } as Button
                check(links.performClick())
                check(find(activity.window.decorView) { it is KnowledgeGraph } != null)
            }
            return "Design-and-capture-ok"
        } finally {
            created?.let { Vault(targetContext).remove(listOf(it.id)) }
            Vault(targetContext).remove(listOf(target.id))
            val edit = draftPreferences.edit()
            if (originalDraft == null) edit.remove("text") else edit.putString("text", originalDraft)
            if (originalDraftID == null) edit.remove("id") else edit.putString("id", originalDraftID)
            edit.commit()
            runOnMainSync { activity.finish() }
        }
    }

    private fun installFixture(): String {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        val der = Base64.decode(args.getString("fixtureCa"), Base64.DEFAULT)
        store.setCertificateEntry("fixture", CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()))
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        val original = HttpsURLConnection.getDefaultSSLSocketFactory()
        val hosts = java.io.File(targetContext.filesDir, "ssh_known_hosts")
        hosts.delete()
        var prompts = 0
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            var rejectedHost = 0
            val rejected = ServerInstaller(targetContext) { rejectedHost++; false }
            check(runCatching { rejected.install("127.0.0.1", "fixture-password".toByteArray(), 22222, 18444) {} }.isFailure)
            check(rejectedHost == 1)
            val installer = ServerInstaller(targetContext) { prompts++; true }
            val started = java.util.concurrent.CountDownLatch(1)
            val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
            val thread = Thread {
                try {
                    installer.install("127.0.0.1", "fixture-password".toByteArray(), 22222, 18444) { message ->
                        if (message.startsWith("Установка")) started.countDown()
                    }
                } catch (_: Exception) {
                    interrupted.set(true)
                }
            }
            thread.start()
            check(started.await(60, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(3000)
            thread.interrupt()
            thread.join(20000)
            check(interrupted.get() && !thread.isAlive) { "Interrupted installation did not stop waiting" }
            Thread.sleep(9000)
            val first = installer.install("127.0.0.1", "fixture-password".toByteArray(), 22222, 18444) {}
            check(first.first == "https://127.0.0.1:18444" && first.second.length >= 24)
            val second = installer.install("127.0.0.1", "fixture-password".toByteArray(), 22222, 18444) {}
            check(first == second)
            check(prompts == 1) { "Host key should be approved once" }
            val wrongPassword = runCatching { installer.install("127.0.0.1", "incorrect".toByteArray(), 22222, 18444) {} }
            check(wrongPassword.isFailure)
            return "SSH-install-ok"
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original)
        }
    }
    private fun backupFixture(): String {
        val id = "11111111-1111-1111-1111-111111111111"
        val original = Note(id, "# Архив\n\n[[Лес]]\n- [ ] Задача")
        val archive = BackupArchive.encode(listOf(original))
        val verified = BackupArchive.decode(archive)
        check(verified.single().note == original)
        val current = Note(id, "# Новая правка")
        val plan = BackupArchive.plan(verified, listOf(current))
        check(plan.additions.size == 1 && plan.conflicts == 1)
        check(plan.additions.single().text == original.text && plan.additions.single().id != id)
        val repeated = BackupArchive.plan(verified, listOf(current) + plan.additions)
        check(repeated.additions.isEmpty() && repeated.skipped == 1)
        check(BackupArchive.plan(verified, emptyList(), setOf(id)).additions.single().id != id)
        val tampered = org.json.JSONObject(String(archive, Charsets.UTF_8))
        tampered.getJSONArray("notes").getJSONObject(0).put("text", "corrupted")
        check(runCatching { BackupArchive.decode(tampered.toString().toByteArray()) }.isFailure)
        check(runCatching { BackupArchive.encode(listOf(original, original)) }.isFailure)
        return "Portable-backup-ok"
    }

    private fun historyFixture(): String {
        val vault = Vault(targetContext)
        val first = vault.create("# История\n\nПервый текст", false)
        val info = NoteInfo.get(first.text)
        check(info.created > 0 && !info.pinned && !info.favorite)
        val flagged = NoteInfo.put(first.text, info.copy(pinned = true, favorite = true))
        check(NoteInfo.get(flagged) == info.copy(pinned = true, favorite = true))
        check(NoteInfo.strip(flagged) == "# История\n\nПервый текст")
        val orderA = vault.save(Note(java.util.UUID.randomUUID().toString(), NoteInfo.put("# A", NoteInfo.Data(created=1))), false)
        val orderB = vault.save(Note(java.util.UUID.randomUUID().toString(), NoteInfo.put("# B", NoteInfo.Data(created=2))), false)
        vault.save(orderA.copy(text=NoteInfo.put("# A\n\nПравка", NoteInfo.Data(created=1))), false)
        check(vault.recent().indexOfFirst { it.id == orderB.id } < vault.recent().indexOfFirst { it.id == orderA.id })
        vault.save(orderA.copy(text=NoteInfo.put("# A", NoteInfo.Data(created=1,pinned=true))), false)
        check(vault.recent().first().id == orderA.id)
        vault.remove(listOf(orderA.id,orderB.id))
        val next = first.copy(text = NoteInfo.put("# История\n\nВторой текст", NoteInfo.get(first.text)))
        vault.save(next, false)
        vault.save(next, false)
        val version = vault.versions(first.id).single()
        check(vault.versionText(first.id, version.revision) == first.text)
        check(vault.read(first.id).text == next.text)
        vault.save(first, false)
        vault.save(next, false)
        check(vault.versions(first.id).size == 2)
        val restored = vault.create(vault.versionText(first.id, version.revision), false)
        check(restored.id != first.id && restored.text == first.text)
        check(vault.read(first.id).text == next.text)
        vault.remove(listOf(first.id))
        val deleted = vault.trashEntries().single { it.name == first.id + ".md" }
        check(vault.trashText(deleted.name) == next.text)
        val fromTrash = vault.create(vault.trashText(deleted.name), false)
        check(fromTrash.id != first.id && fromTrash.text == next.text)
        check(vault.all().none { it.id == first.id })
        check(vault.trashEntries().any { it.name == deleted.name })
        check(vault.versions(first.id).size == 2)
        val historyTarget = vault.create("# Текущая", false)
        vault.importHistorical(historyTarget.id, "# Архивная")
        val imported = vault.versions(historyTarget.id).single()
        check(vault.versionText(historyTarget.id, imported.revision) == "# Архивная")
        check(vault.read(historyTarget.id).text == historyTarget.text)
        vault.remove(listOf(historyTarget.id))
        check(runCatching { vault.trashText("../connection") }.isFailure)
        check(runCatching { vault.versionText(first.id, "../bad") }.isFailure)
        return "History-and-trash-ok"
    }

    private fun syncGateFixture(): String {
        val owner = Any()
        val other = Any()
        val first = requireNotNull(SyncAccess.backgroundLease())
        check(SyncAccess.backgroundAllowed(first))
        SyncAccess.enter(owner)
        try {
            check(SyncAccess.backgroundLease() == null)
            check(!SyncAccess.backgroundAllowed(first))
            SyncAccess.enter(other)
            SyncAccess.leave(owner)
            check(SyncAccess.backgroundLease() == null)
        } finally {
            SyncAccess.leave(owner)
            SyncAccess.leave(other)
        }
        val next = requireNotNull(SyncAccess.backgroundLease())
        check(next != first && !SyncAccess.backgroundAllowed(first))
        check(SyncAccess.backgroundAllowed(next))
        val vault = Vault(targetContext)
        check(runCatching { vault.sync("https://localhost:1", "fixture", { false }) }
            .exceptionOrNull() is SyncDeferred)
        return "Automatic-sync-gate-ok"
    }

    private fun incrementalFixture(): String {
        val text = "# Передаваемая редакция"
        val revision = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val first = java.util.UUID.randomUUID().toString()
        val second = java.util.UUID.randomUUID().toString()
        fun item(id: String) = org.json.JSONObject().put("id",id).put("revision",revision)
        val manifest = org.json.JSONObject().put("version",1)
            .put("notes",org.json.JSONArray(listOf(item(first),item(second))))
            .put("deleted",org.json.JSONArray())
        val calls = mutableListOf<String>()
        val result = SyncPull.snapshot({ path, data, method ->
            calls.add(path)
            if (path == "/api/sync/manifest") manifest
            else {
                check(path == "/api/sync/read" && method == "POST")
                val batch = requireNotNull(data).getJSONArray("notes")
                check(batch.length() == 1 && batch.getJSONObject(0).getString("id") == second)
                org.json.JSONObject().put("notes",org.json.JSONArray(listOf(item(second).put("text",text))))
            }
        },mapOf(first to revision),{})
        check(calls == listOf("/api/sync/manifest","/api/sync/read"))
        val rows = result.getJSONArray("notes")
        check(!rows.getJSONObject(0).has("text") && rows.getJSONObject(1).getString("text") == text)
        val fallback = SyncPull.snapshot({ path, _, _ ->
            if (path == "/api/sync/manifest") throw SyncHttpError(404)
            check(path == "/api/notes")
            org.json.JSONObject().put("notes",org.json.JSONArray())
        },emptyMap(),{})
        check(fallback.getJSONArray("notes").length() == 0)
        return "Incremental-sync-ok"
    }

    private fun knowledgeFixture(): String {
        val text="# Original\n\nИсходник #manual"
        val changed=KnowledgeApi.metadata(text,"Новое",listOf("manual","tag"),"idea")
        check(changed.startsWith("# Новое\n\nИсходник #manual"))
        check("tag" in MarkdownMetadata.tags(changed) && "type-idea" in MarkdownMetadata.tags(changed))
        check(KnowledgeApi.metadata(text,null,emptyList(),null)==text)
        val code="~~~\n# original"
        check(KnowledgeApi.metadata(code,null,listOf("tag"),null)=="#tag\n\n"+code)
        check(runCatching{KnowledgeApi.metadata(text,"bad\nheading",emptyList(),null)}.isFailure)
        check(runCatching{KnowledgeApi.link(text,"Same",listOf("same","Same"),emptyList())}.isFailure)
        check(KnowledgeApi.link(text,"Target",listOf("Target"),emptyList())=="[[Target]]\n\n"+text)
        val ticks = "\u0060"
        val example = listOf(ticks.repeat(4)+"js","# Fake","#type-task [[Fake]]","- [ ] Fake",
            ticks.repeat(3),ticks.repeat(4)+"not closing","# Still fake",ticks.repeat(4),
            "# Real","Body "+ticks+"#fake [[Fake]]"+ticks+" #real [[Target]]",
            "    #fake [[Fake]]","- [ ] Real task","#type-task").joinToString("\n")
        check(MarkdownMetadata.title(example)=="Real")
        check(MarkdownMetadata.links(example)==listOf("Target"))
        check(MarkdownMetadata.tags(example)==listOf("real","type-task"))
        check(MarkdownMetadata.proseLines(example).filter{it.second.startsWith("- [ ]")}.size==1)
        val changedExample=KnowledgeApi.metadata(example,"New",listOf("REAL","new"),"idea")
        check(MarkdownMetadata.title(changedExample)=="New")
        check(changedExample.contains("#type-task [[Fake]]"))
        check(MarkdownMetadata.tags(changedExample)==listOf("real","new","type-idea"))
        check(MarkdownMetadata.removeLink(example,"Target").contains(ticks+"#fake [[Fake]]"+ticks))
        return "Knowledge-metadata-ok"
    }

    private fun recoveryFixture(): String {
        val vault = Vault(targetContext)
        val live = vault.create("# Live\n\nCurrent text", false)
        val old = live.copy(text = "# Old\n\nArchived text")
        val before = vault.all().size
        vault.restoreDeleted(old)
        vault.restoreDeleted(old)
        check(vault.read(live.id) == live)
        val archive = vault.trashEntries().single { it.name.startsWith(live.id + ".") }
        check(archive.name.endsWith(".archived") && vault.trashText(archive.name) == old.text)
        check(vault.restoreFolderNotes(listOf(old)).added == 1)
        check(vault.restoreFolderNotes(listOf(old)).added == 0)
        check(vault.all().size == before + 1 && vault.read(live.id) == live)
        val removed = vault.create("# Removed locally", false)
        vault.remove(listOf(removed.id))
        check(vault.restoreFolderNotes(listOf(removed)).added == 1)
        check(vault.restoreFolderNotes(listOf(removed)).added == 0)
        check(vault.all().none { it.id == removed.id })
        return "Recovery-ok"
    }

    private fun photoFixture():String {
        val vault=Vault(targetContext)
        val bitmap=android.graphics.Bitmap.createBitmap(120,80,android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        val output=java.io.ByteArrayOutputStream()
        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output))
        bitmap.recycle()
        val id=vault.photos.importBytes(output.toByteArray())
        val bytes=requireNotNull(vault.photos.read(id))
        PhotoStore.verify(id,bytes)
        val original="# Фото\n\nОписание"
        val text=PhotoStore.append(original,id)
        check(PhotoStore.refs(text)==listOf(id) && PhotoStore.strip(text)==original)
        val note=vault.create(text,false)
        val archive=BackupArchive.encode(listOf(note),vault.photos::read)
        val decoded=BackupArchive.decodeBundle(archive)
        check(decoded.notes.single().note==note&&decoded.images.getValue(id).contentEquals(bytes))
        check(vault.restoreArchive(archive).skipped==1)
        val activity=startActivitySync(Intent(targetContext,MainActivity::class.java)
            .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        runOnMainSync{
            val editor=requireNotNull(findEditor(activity.window.decorView))
            check(editor.text.toString()==original)
            check(find(activity.window.decorView){it.tag=="inlinePhoto"}!=null)
            editor.setText(original+"\n\nПравка")
            activity.onBackPressed()
            activity.finish()
        }
        check(vault.all().any{PhotoStore.strip(it.text).endsWith("Правка")&&id in PhotoStore.refs(it.text)})
        return "Photo-capture-storage-archive-ok"
    }

    private fun processingFixture():String {
        val prefs=ProcessingPrefs(targetContext)
        check(ProcessingPrefs.operations.keys.all{prefs.mode(it)=="local"})
        prefs.save(ProcessingPrefs.operations.keys.associateWith{if(it=="ocr")"server" else "off"})
        check(ProcessingPrefs(targetContext).mode("ocr")=="server"&&prefs.mode("metadata")=="off")
        val note=Note(java.util.UUID.randomUUID().toString(),"# Старое\n\nПроект сна. Сон и память.\n- [ ] Задача")
        val proposal=LocalProcessing.metadata(note)
        check(proposal.getString("category")=="task")
        check(LocalProcessing.summary(note.text).contains("Сон"))
        val imported = Note(java.util.UUID.randomUUID().toString(), "<!-- moroshka-keep-json-base64: c2VjcmV0 -->\n\n# Название\n\nТекст заметки")
        check(LocalProcessing.metadata(imported).getString("title") == "Текст заметки")
        check(LocalProcessing.summary(imported.text) == "Текст заметки")
        check(LocalProcessing.summary("<!-- moroshka-keep-json-base64: c2VjcmV0 -->") == "В заметке нет текста.")
        check(LocalProcessing.summary("```\nпример кода\n```").contains("пример кода"))
        val unrelated=Note(java.util.UUID.randomUUID().toString(),"# Лес\n\nДеревья")
        val ranked=LocalProcessing.rank("сон",listOf(unrelated,note)).getJSONArray("notes")
        check(ranked.length()==1&&ranked.getJSONObject(0).getString("id")==note.id)
        val engine=LocalOcr(targetContext)
        check(engine.ready())
        val bitmap=android.graphics.Bitmap.createBitmap(1200,300,android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        val canvas=android.graphics.Canvas(bitmap)
        val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{
            color=android.graphics.Color.BLACK;textSize=64f;typeface=android.graphics.Typeface.DEFAULT
        }
        canvas.drawText("HELLO WORLD",60f,110f,paint)
        canvas.drawText("ПРИВЕТ МИР",60f,220f,paint)
        val output=java.io.ByteArrayOutputStream()
        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,95,output));bitmap.recycle()
        val recognized=engine.recognize(output.toByteArray()).uppercase(java.util.Locale.ROOT)
        check("HELLO" in recognized&&"ПРИВЕТ" in recognized){"OCR не распознал тестовый текст: "+recognized}
        return "Local-processing-and-Cyrillic-OCR-ok"
    }

    private fun noteReadingFixture(): String {
        val inlineBitmap = android.graphics.Bitmap.createBitmap(160, 100, android.graphics.Bitmap.Config.ARGB_8888)
        inlineBitmap.eraseColor(Color.rgb(110, 75, 120))
        val bytes = java.io.ByteArrayOutputStream().also { inlineBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        inlineBitmap.recycle()
        val photoId = PhotoStore(targetContext).importBytes(bytes)
        val body = "# Просмотр " + java.util.UUID.randomUUID() + "\n\nТекст **жирный** [[Связь]] #тема\n\nМесто записи: 0.000000, 0.000000"
        val source = PhotoStore.append(InlineMedia.append(body, photoId), photoId)
        val between = "# Заголовок\n\nДо фото\n\n" + InlineMedia.marker(photoId) + "\n\nПосле фото"
        val betweenParts = InlineMedia.parts(between, listOf(photoId))
        check(betweenParts.size == 3 && (betweenParts[0] as InlineMedia.Part.Text).text.contains("До фото") &&
            betweenParts[1] is InlineMedia.Part.Photo && (betweenParts[2] as InlineMedia.Part.Text).text.contains("После фото"))
        val ref = AttachmentStore.Ref("b".repeat(64), "рисунок.png")
        val attachmentSource = "# Заметка\n\nДо\n\n" + AttachmentStore.declaration(ref.id, ref.name) + "\n\nПосле"
        check(InlineMedia.parts(attachmentSource, emptyList(), listOf(ref)).any { it is InlineMedia.Part.Attachment })
        val movedAttachment = InlineMedia.moveAttachment(attachmentSource, ref, InlineMedia.attachmentPositions(attachmentSource, ref).first().line)
        check(AttachmentStore.refs(movedAttachment) == listOf(ref))
        val pieces = InlineMedia.parts(PhotoStore.strip(source), listOf(photoId))
        check(pieces.count { it is InlineMedia.Part.Photo && it.id == photoId } == 1)
        val photoIndex = pieces.indexOfFirst { it is InlineMedia.Part.Photo }
        check(photoIndex > 0 && (pieces.first() as InlineMedia.Part.Text).text.contains("Текст"))
        val legacy = InlineMedia.parts("# Старое фото\n\nОписание", listOf(photoId))
        check(legacy.indexOfFirst { it is InlineMedia.Part.Photo } in 1 until legacy.lastIndex)
        val moved = InlineMedia.move(PhotoStore.strip(source), photoId, InlineMedia.positions(PhotoStore.strip(source), photoId).first().line)
        check(PhotoStore.refs(PhotoStore.compose(moved, listOf(photoId))) == listOf(photoId))
        check(InlineMedia.parts(moved, listOf(photoId)).count { it is InlineMedia.Part.Photo } == 1)
        val fenced = "# Код\n\n```\nпример"
        check(InlineMedia.parts(InlineMedia.append(fenced, photoId), listOf(photoId)).any { it is InlineMedia.Part.Photo })
        val marked = NoteState.setCompleted(source, true)
        check(CaptureText.compose("Что нужно для переезда?\nКоробки\nСумки") == "# Что нужно для переезда?\n\nКоробки\nСумки")
        check(CaptureText.compose("# Заголовок\nТекст") == "# Заголовок\n\nТекст")
        check("- [ ] Задача" in CaptureText.compose("- [ ] Задача"))
        check(CaptureText.display("# - [ ] Задача\n\n- [ ] Задача") == "# - [ ] Задача\n\n- [ ] Задача")
        check(MarkdownMetadata.tags(CaptureText.compose("Мысль #тема")) == listOf("тема"))
        check("#тема" in CaptureText.display("# Мысль #тема\n\nМысль #тема"))
        val longLine = "А".repeat(100)
        check(longLine in CaptureText.compose(longLine))
        val oldCapture = "# Заголовок\n\nЗаголовок\nТекст"
        check(CaptureText.display(oldCapture) == "# Заголовок\n\nТекст")
        val withPosition = "# Заголовок\n" + InlineMedia.marker(photoId) + "\n\nЗаголовок\nТекст"
        check(CaptureText.display(withPosition) == "# Заголовок\n" + InlineMedia.marker(photoId) + "\n\nТекст")
        check(CaptureText.display("# Заголовок\n\nДругая строка") == "# Заголовок\n\nДругая строка")
        check("Место записи" !in RichMarkdown.prepare(source, emptyMap(), hideLocations = true))
        check("Место записи: 0.000000, 0.000000" in RichMarkdown.prepare("```\nМесто записи: 0.000000, 0.000000\n```", emptyMap(), hideLocations = true))
        check(MarkdownMetadata.links("[[Цель|подпись]] [[Другая#Раздел|ещё]]") == listOf("Цель", "Другая"))
        check(MarkdownMetadata.removeLink("[[Цель|подпись]]", "Цель") == "подпись")
        check(CalendarBridge.explicitTimes("Встреча 2026-03-08 12:00").size == 1)
        check(CalendarBridge.explicitTimes("Встреча 2026-02-31 12:00").isEmpty())
        check(CalendarBridge.explicitTimes("Встреча 2026-03-08T12:00Z").single() == java.time.Instant.parse("2026-03-08T12:00:00Z").toEpochMilli())
        check(CalendarBridge.explicitTimes("2026-03-08 12:00 UTC").single() == java.time.Instant.parse("2026-03-08T12:00:00Z").toEpochMilli())
        check(CalendarBridge.explicitTimes("2026-03-08 12:00 UTC+03").isEmpty())
        check(CalendarBridge.explicitTimes("2026-03-08 12:00 MSK").isEmpty())
        check(CalendarBridge.explicitTimes("8 марта 2026 года, полдень UTC").isEmpty())
        check(CalendarBridge.explicitTimes("```\n2026-03-08 12:00\n```").isEmpty())
        check(CalendarBridge.explicitTimes("`2026-03-08 12:00`").isEmpty())
        val originalTimeZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
            check(CalendarBridge.localMillis(2026, 3, 8, 2, 30) == null)
            check(CalendarBridge.localMillis(2026, 11, 1, 1, 30) == null)
            check(CalendarBridge.explicitTimes("2026-11-01 01:30").isEmpty())
            check(CalendarBridge.explicitTimes("2026-11-01T01:30-04:00").single() == java.time.Instant.parse("2026-11-01T05:30:00Z").toEpochMilli())
        } finally { java.util.TimeZone.setDefault(originalTimeZone) }
        check(CalendarBridge.explicitTimes("Встреча 8 марта 2026 года, полдень").size == 1)
        check(CalendarBridge.explicitTimes("Встреча 8 марта в 12:00").isEmpty())
        check(CalendarBridge.explicitTimes("2026-03-08 12:00 и 2026-03-09 15:30").size == 2)
        val interval = CalendarBridge.explicitIntervals("Встреча 2026-03-08 12:00–13:30").single()
        check(interval.end - interval.start == 5400000L)
        check(CalendarBridge.explicitIntervals("8 марта 2026 года, 12:00 до 13:30").single() == interval)
        check(CalendarBridge.explicitIntervals("2026-03-08 23:00–01:00").isEmpty())
        check(CalendarBridge.timeRangeCount("2026-03-08T12:00-03:00") == 0)
        check(CalendarBridge.timeRangeCount("2026-03-08T12:00Z–2026-03-08T13:30Z") == 1)
        check(CalendarBridge.timeRangeCount("`12:00–13:30`") == 0)
        check(CalendarBridge.timeRangeCount("12:00 to 13:30") == 1)
        check(CalendarBridge.timeRangeCount("8 марта 2026 года, полдень до 14:00") == 1)
        check(CalendarBridge.timeRangeCount("2026-03-08 12:00 до 14") == 1)
        check(CalendarBridge.hasDurationHint("Встреча на 2 часа"))
        check(CalendarBridge.hasDurationHint("Встреча длится 2 часа"))
        check(CalendarBridge.hasDurationHint("Встреча на полчаса"))
        check(CalendarBridge.hasDurationHint("Встреча длится 2 ч."))
        check(CalendarBridge.hasDurationHint("event lasts 2 days"))
        check(CalendarBridge.hasDurationHint("meeting for half an hour"))
        check(!CalendarBridge.hasDurationHint("`на 2 часа`"))
        check(CalendarBridge.needsEndReview("2026-03-08 12:00 на 2 часа", "2026-03-08 12:00"))
        check(CalendarBridge.needsEndReview("2026-03-08 12:00–13:30", "2026-03-08 12:00"))
        check(!CalendarBridge.needsEndReview("2026-03-08 12:00–13:30", "2026-03-08 12:00–13:30"))
        check(CalendarBridge.explicitIntervals("2026-03-08 12:00 to 13:30").single() == interval)
        val planNote = Note(java.util.UUID.randomUUID().toString(), "# План\n\nПозвонить врачу")
        fun planReply(quote: String, revision: String = KnowledgeApi.revision(planNote.text)) = org.json.JSONObject()
            .put("id", planNote.id).put("revision", revision)
            .put("items", org.json.JSONArray().put(org.json.JSONObject().put("kind", "task").put("title", "Позвонить").put("quote", quote)))
        val suggestion = PlanSuggestions.parse(planNote, planReply("Позвонить врачу")).single()
        val share = PlanSuggestions.share(suggestion)
        check(share.action == Intent.ACTION_SEND && share.getStringExtra(Intent.EXTRA_TEXT) == "Позвонить\n\nПозвонить врачу")
        check(runCatching { PlanSuggestions.parse(planNote, planReply("Выдуманный текст")) }.isFailure)
        check(runCatching { PlanSuggestions.parse(planNote, planReply("Позвонить врачу", "0".repeat(64))) }.isFailure)
        val location = "0.000000,0.000000"
        val rendered = NotePresentation.render(source, Color.MAGENTA, mapOf(location to "Примерный адрес")) { _, _ -> }
        check("📍 Примерный адрес" in rendered && location !in rendered)
        val fallback = NotePresentation.render(source, Color.MAGENTA) { _, _ -> }
        check("Открыть место на карте" in fallback)
        val prepared = RichMarkdown.prepare("# Заголовок\n\n[[Цель|подпись]] #метка\n\n```\n[[не ссылка]] #код\n```", emptyMap())
        check("moroshka://note?value=" in prepared && "moroshka://tag?value=" in prepared)
        check("```\n[[не ссылка]] #код\n```" in prepared)
        check(NoteState.completed(marked) && NoteState.display(marked) == source)
        check(NoteState.completed(MarkdownMetadata.add(marked, "другое")))
        check(NoteState.setCompleted(marked, false) == source)
        val withPhoto = PhotoStore.compose(source, listOf("a".repeat(64)))
        check(NoteState.display(NoteState.setCompleted(withPhoto, true)) == withPhoto)
        fun zip(entries: Map<String, ByteArray>): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(out).use { archive -> entries.forEach { (name, value) ->
                archive.putNextEntry(java.util.zip.ZipEntry(name)); archive.write(value); archive.closeEntry()
            } }
            return out.toByteArray()
        }
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val imageBytes = java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bitmap.recycle()
        val pngBitmap = android.graphics.Bitmap.createBitmap(64, 32, android.graphics.Bitmap.Config.ARGB_8888)
        val pngBytes = java.io.ByteArrayOutputStream().also { pngBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        pngBitmap.recycle()
        val attachmentStore = AttachmentStore(targetContext)
        val pngId = attachmentStore.save(pngBytes)
        val preview = requireNotNull(attachmentStore.thumbnail(pngId, 16))
        check(preview.width <= 32 && preview.height <= 32)
        preview.recycle()
        check(attachmentStore.read(pngId)!!.contentEquals(pngBytes))
        val keep = """{"title":"Keep","textContent":"Текст Keep","listContent":[{"text":"Проверить","isChecked":true}],"labels":[{"name":"важное"}],"attachments":[{"filePath":"photo.jpg"}]}"""
        val archive = zip(mapOf("folder/one.md" to "# Один\n\n[Два](two.md) [Подпись](two.md) [[two|Псевдоним]]\n\n![Тест](photo.jpg)\n\n[Документ](file.pdf)\n\n```\n[Два](two.md)\n```".toByteArray(), "folder/two.md" to "# Два\n\nТекст".toByteArray(), "folder/keep.json" to keep.toByteArray(), "folder/photo.jpg" to imageBytes, "folder/image.png" to "image".toByteArray(), "folder/file.pdf" to "synthetic pdf".toByteArray()))
        val imported = MarkdownImport.parse(archive.inputStream())
        check(imported.notes.size == 4 && imported.unsupported == 0 && imported.unresolved == 0)
        check(imported.notes.single { it.title == "Один" }.links == listOf("Два", "Два", "Два"))
        check("[[Два|Подпись]]" in imported.notes.single { it.title == "Один" }.text)
        check("[[Два|Псевдоним]]" in imported.notes.single { it.title == "Один" }.text)
        check(imported.images.size == 1 && PhotoStore.refs(imported.notes.single { it.title == "Один" }.text).single() in imported.images)
        val attachmentRef = AttachmentStore.refs(imported.notes.single { it.title == "Один" }.text).single()
        val attachmentPreview = PhotoStore.preview(AttachmentStore.declaration(attachmentRef.id, attachmentRef.name))
        check(attachmentPreview == "📎 file.pdf" && attachmentRef.id !in attachmentPreview)
        check(attachmentRef.name == "file.pdf" && imported.attachments[attachmentRef.id]!!.contentEquals("synthetic pdf".toByteArray()))
        val attachmentArchive = BackupArchive.encode(imported.notes, { imported.images[it] }, { imported.attachments[it] })
        check(BackupArchive.decodeBundle(attachmentArchive).attachments[attachmentRef.id]!!.contentEquals("synthetic pdf".toByteArray()))
        check(AttachmentStore.refs(imported.notes.single { it.title == "Файлы из архива" }.text).size == 1)
        val keepNote = imported.notes.single { it.title == "Keep" }
        check("- [x] Проверить" in keepNote.text && "#важное" in keepNote.text && PhotoStore.refs(keepNote.text).single() in imported.images)
        check("moroshka-keep-json-base64" !in NotePresentation.render(keepNote.text, Color.MAGENTA) { _, _ -> }.toString())
        check("```\n[Два](two.md)\n```" in imported.notes.single { it.title == "Один" }.text)
        check(MarkdownImport.parse(archive.inputStream()).notes == imported.notes)
        check(BackupArchive.decode(BackupArchive.encode(imported.notes, { imported.images[it] }, { imported.attachments[it] })).map { it.note } == imported.notes)
        val roamSource = """[{"title":"Roam","children":[{"string":"Root [[Цель]]","children":[{"string":"Child"}]}]}]"""
        val roam = MarkdownImport.parse(zip(mapOf("roam.json" to roamSource.toByteArray())).inputStream())
        check(roam.notes.single().title == "Roam" && "  - Child" in roam.notes.single().text && "Цель" in roam.notes.single().links)
        check(roam.attachments[AttachmentStore.refs(roam.notes.single().text).single().id]!!.contentEquals(roamSource.toByteArray()))
        val csvSource = "Name,Details\r\nAlpha,\"first, second\"\r\nBeta,\"line one\nline two\""
        val csv = MarkdownImport.parse(zip(mapOf("folder/Table.csv" to csvSource.toByteArray())).inputStream())
        check(csv.notes.single().title == "Table" && "first, second" in csv.notes.single().text && "line one line two" in csv.notes.single().text)
        check(csv.attachments[AttachmentStore.refs(csv.notes.single().text).single().id]!!.contentEquals(csvSource.toByteArray()))
        check(runCatching { CsvImport.markdown("name\n\"unclosed", "bad.csv") }.isFailure)
        val htmlSource = "<html><body><h1>Страница</h1><p>Текст <b>важный</b></p></body></html>"
        val html = MarkdownImport.parse(zip(mapOf("folder/page.html" to htmlSource.toByteArray())).inputStream())
        val htmlNote = html.notes.single()
        check(htmlNote.title == "Страница" && "Текст" in htmlNote.text)
        val htmlRef = AttachmentStore.refs(htmlNote.text).single()
        check(html.attachments[htmlRef.id]!!.contentEquals(htmlSource.toByteArray()))
        check(runCatching { MarkdownImport.parse(zip(mapOf("../bad.md" to "bad".toByteArray())).inputStream()) }.isFailure)
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(imageBytes).joinToString("") { "%02x".format(it) }
        val enml = """<?xml version="1.0"?><!DOCTYPE en-note SYSTEM "http://xml.evernote.com/pub/enml2.dtd"><en-note><div><b>Пример</b></div><div><en-todo checked="true"/>Задача</div><en-media type="image/jpeg" hash="$md5"/></en-note>"""
        val enex = """<?xml version="1.0" encoding="UTF-8"?><!DOCTYPE en-export SYSTEM "http://xml.evernote.com/pub/evernote-export4.dtd"><en-export><note><title>Evernote</title><created>20260308T120000Z</created><content><![CDATA[$enml]]></content><tag>важное</tag><resource><data encoding="base64">${Base64.encodeToString(imageBytes, Base64.NO_WRAP)}</data><mime>image/jpeg</mime></resource></note></en-export>"""
        val ever = EvernoteImport.parse(enex.byteInputStream(), "Evernote.enex")
        check(ever.notes.single().title == "Evernote" && ever.images.size == 1 && ever.unsupported == 0)
        check("Задача" in ever.notes.single().text && "#важное" in ever.notes.single().text)
        val fileBytes = "synthetic evernote file".toByteArray()
        val fileMd5 = java.security.MessageDigest.getInstance("MD5").digest(fileBytes).joinToString("") { "%02x".format(it) }
        val fileEnml = "<en-note><en-media type=\"application/pdf\" hash=\"$fileMd5\"/></en-note>"
        val fileEnex = """<en-export><note><title>File</title><content><![CDATA[$fileEnml]]></content><resource><data encoding="base64">${Base64.encodeToString(fileBytes, Base64.NO_WRAP)}</data><mime>application/pdf</mime><resource-attributes><file-name>file.pdf</file-name></resource-attributes></resource></note></en-export>"""
        val everFile = EvernoteImport.parse(fileEnex.byteInputStream(), "file.enex")
        val fileRef = AttachmentStore.refs(everFile.notes.single().text).single()
        check(fileRef.name == "file.pdf" && everFile.attachments[fileRef.id]!!.contentEquals(fileBytes))

        check(PhotoStore.refs(ever.notes.single().text).single() in ever.images)
        check("moroshka-evernote-json-base64" !in NotePresentation.render(ever.notes.single().text, Color.MAGENTA) { _, _ -> }.toString())
        check(MarkdownImport.parse(zip(mapOf("Evernote.enex" to enex.toByteArray())).inputStream()).notes == ever.notes)
        check(runCatching { EvernoteImport.parse("<!DOCTYPE en-export [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><en-export><note><title>&x;</title></note></en-export>".byteInputStream(), "bad.enex") }.isFailure)
        val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
            .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, source)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        val locationVault = Vault(targetContext)
        val late = locationVault.create("# Фоновая геопозиция\n\nРедакция пользователя")
        val appendLocation = activity.javaClass.getDeclaredMethod("attachCaptureLocation", String::class.java, String::class.java)
        appendLocation.isAccessible = true
        runOnMainSync { appendLocation.invoke(activity, late.id, "\n\nМесто записи: 1.000000, 2.000000") }
        check(locationVault.read(late.id).text == late.text + "\n\nМесто записи: 1.000000, 2.000000")
        runOnMainSync { appendLocation.invoke(activity, late.id, "\n\nМесто записи: 3.000000, 4.000000") }
        check(NotePresentation.locations(locationVault.read(late.id).text).size == 1)
        locationVault.remove(listOf(late.id))
        runOnMainSync { appendLocation.invoke(activity, late.id, "\n\nМесто записи: 1.000000, 2.000000") }
        check(locationVault.all().none { it.id == late.id })
        runCatching {
            Thread.sleep(400)
            val screenshot = uiAutomation.takeScreenshot()
            targetContext.openFileOutput("note-reading-screenshot.png", 0).use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            screenshot.recycle()
        }
        runOnMainSync {
            val root = activity.window.decorView
            val reader = requireNotNull(find(root) { it.tag == "noteReader" }) as android.widget.TextView
            check(reader.isShown && !requireNotNull(findEditor(root)).isShown)
            check(!reader.text.toString().startsWith("# ") && "жирный" in reader.text)
            check("Открыть место на карте" !in reader.text.toString())
            val inline = requireNotNull(find(root) { it.tag == "inlinePhoto" })
            check(inline.isClickable && inline.isFocusable)
            val locationRow = requireNotNull(find(root) { it.tag == "noteLocation" })
            check(locationRow.isClickable && locationRow.isFocusable && locationRow.minimumHeight >= (48 * targetContext.resources.displayMetrics.density).toInt())
            check(locationRow.contentDescription.toString().contains("Открыть на карте"))
            val rich = RichMarkdown(activity, Design(activity)) { _, _ -> }
            val preview = android.widget.TextView(activity)
            rich.setText(preview, keepNote.text, emptyMap())
            check("moroshka-keep-json-base64" !in preview.text.toString())
            rich.setText(preview, "# Заголовок\n\n*курсив* и **жирный**\n\n| A | B |\n|---|---|\n| 1 | 2 |", emptyMap())
            check(!preview.text.toString().contains("**жирный**") && !preview.text.toString().startsWith("# "))
            val text = reader.text as android.text.Spanned
            check(text.getSpans(0, text.length, android.text.style.ClickableSpan::class.java).size >= 2)
            check((find(root) { it is Button && it.text.toString() == "Готово" } as Button).performClick())
            check(find(activity.window.decorView) { it is Button && it.text.toString() == "Вернуть в работу" } != null)
            check(requireNotNull(find(activity.window.decorView) { it.contentDescription == "Редактировать Markdown" }).performClick())
            check(requireNotNull(findEditor(activity.window.decorView)).isShown)
            activity.onBackPressed()
            check(requireNotNull(find(activity.window.decorView) { it.tag == "noteReader" }).isShown)
            activity.finish()
        }
        val vault = Vault(targetContext)
        val note = vault.all().single { it.title == MarkdownMetadata.title(source) }
        check(NoteState.completed(note.text) && NoteInfo.strip(NoteState.display(note.text)) == source)
        vault.remove(listOf(note.id))
        return "Note-reading-and-completion-ok"
    }

    private fun calendarFixture(): String {
        val resolver = targetContext.contentResolver
        val account = "moroshka-ci-" + java.util.UUID.randomUUID() + "@example.invalid"
        val uri = android.provider.CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(android.provider.CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_NAME, account)
            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_TYPE, "LOCAL").build()
        val values = android.content.ContentValues().apply {
            put(android.provider.CalendarContract.Calendars.ACCOUNT_NAME, account)
            put(android.provider.CalendarContract.Calendars.ACCOUNT_TYPE, "LOCAL")
            put(android.provider.CalendarContract.Calendars.NAME, "Moroshka CI")
            put(android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Moroshka CI")
            put(android.provider.CalendarContract.Calendars.CALENDAR_COLOR, Color.MAGENTA)
            put(android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, android.provider.CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(android.provider.CalendarContract.Calendars.OWNER_ACCOUNT, account)
            put(android.provider.CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(android.provider.CalendarContract.Calendars.VISIBLE, 1)
            put(android.provider.CalendarContract.Calendars.CALENDAR_TIME_ZONE, java.util.TimeZone.getDefault().id)
        }
        val calendar = requireNotNull(resolver.insert(uri, values))
        val calendarId = android.content.ContentUris.parseId(calendar)
        val preferences = targetContext.getSharedPreferences("calendar_selection", 0)
        preferences.edit().putLong("calendar", calendarId).commit()
        val title = "Calendar fixture " + java.util.UUID.randomUUID()
        val note = Note(java.util.UUID.randomUUID().toString(), "# $title\n\n2026-03-08 12:00–13:30")
        val metadata = "<!-- moroshka-keep-json-base64: c2VjcmV0 -->"
        val cleanNote = Note(note.id, metadata + "\n\n" + note.text + "\n\n```\n" + metadata + "\n```")
        val fallback = CalendarBridge.handoffIntent(cleanNote, title, note.text, "Тестовое место")
        val expected = CalendarBridge.explicitTimes(note.text).single()
        check(fallback.getLongExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1) == expected)
        check(fallback.getLongExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, -1) == expected + 5400000L)
        check(fallback.getStringExtra(android.provider.CalendarContract.Events.EVENT_LOCATION) == "Тестовое место")
        check(fallback.getStringExtra(android.provider.CalendarContract.Events.DESCRIPTION)!!.count { it == '<' } == 1)
        val ambiguous = CalendarBridge.handoffIntent(note, title, "2026-03-08 12:00 и 2026-03-09 15:30", null)
        check(!ambiguous.hasExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME))
        val ambiguousRange = CalendarBridge.handoffIntent(note, title, "2026-03-08 23:00–01:00", null)
        check(!ambiguousRange.hasExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME))
        val contradictory = CalendarBridge.handoffIntent(note, title, "2026-03-08 12:00–13:30 на 2 часа", null)
        check(!contradictory.hasExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME))
        val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        try {
            val bridge = CalendarBridge(activity)
            runOnMainSync { bridge.add(note) }
            val deadline = android.os.SystemClock.elapsedRealtime() + 15000
            var found = false
            while (android.os.SystemClock.elapsedRealtime() < deadline && !found) {
                resolver.query(android.provider.CalendarContract.Events.CONTENT_URI,
                    arrayOf(android.provider.CalendarContract.Events.DTSTART, android.provider.CalendarContract.Events.DTEND),
                    "${android.provider.CalendarContract.Events.CALENDAR_ID}=? AND ${android.provider.CalendarContract.Events.TITLE}=?",
                    arrayOf(calendarId.toString(), title), null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        check(cursor.getLong(0) == CalendarBridge.explicitTimes(note.text).single())
                        check(cursor.getLong(1) - cursor.getLong(0) == 5400000L)
                        check(!cursor.moveToNext()); found = true
                    }
                }
                if (!found) Thread.sleep(100)
            }
            check(found) { "Событие не появилось в календаре" }
            // Editing an existing event in its calendar must not make a retry duplicate it.
            val eventId = requireNotNull(resolver.query(android.provider.CalendarContract.Events.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Events._ID),
                "${android.provider.CalendarContract.Events.CALENDAR_ID}=? AND ${android.provider.CalendarContract.Events.TITLE}=?",
                arrayOf(calendarId.toString(), title), null)).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }
            val eventUri = android.content.ContentUris.withAppendedId(android.provider.CalendarContract.Events.CONTENT_URI, eventId)
            check(resolver.update(eventUri, android.content.ContentValues().apply { put(android.provider.CalendarContract.Events.TITLE, title + " · изменено") }, null, null) == 1)
            // Wait for the first insert callback, then repeat the exact request.
            waitForIdleSync()
            val duplicateDeadline = android.os.SystemClock.elapsedRealtime() + 15000
            var dialogSeen = false
            while (android.os.SystemClock.elapsedRealtime() < duplicateDeadline && !dialogSeen) {
                runOnMainSync { bridge.add(note) }
                Thread.sleep(250)
                val root = uiAutomation.rootInActiveWindow
                dialogSeen = root?.findAccessibilityNodeInfosByText("Событие уже создано")?.isNotEmpty() == true
                root?.recycle()
                if (!dialogSeen) Thread.sleep(100)
            }
            check(dialogSeen) { "Повторное добавление не показало существующее событие" }
            resolver.query(android.provider.CalendarContract.Events.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Events._ID),
                "${android.provider.CalendarContract.Events.CALENDAR_ID}=?",
                arrayOf(calendarId.toString()), null)?.use { check(it.count == 1) }
        } finally {
            runOnMainSync { activity.finish() }
            resolver.delete(uri, "${android.provider.CalendarContract.Calendars._ID}=?", arrayOf(calendarId.toString()))
            preferences.edit().remove("calendar").commit()
        }
        return "Calendar-provider-insertion-ok"
    }

    override fun onStart() {
        val result = runCatching {
            if (args.containsKey("installFixture")) return@runCatching installFixture()
            if (args.containsKey("designFixture")) return@runCatching designFixture()
            if (args.containsKey("noteReadingFixture")) return@runCatching noteReadingFixture()
            if (args.containsKey("calendarFixture")) return@runCatching calendarFixture()
            if (args.containsKey("backupFixture")) return@runCatching backupFixture()
            if (args.containsKey("historyFixture")) return@runCatching historyFixture()
            if (args.containsKey("syncGateFixture")) return@runCatching syncGateFixture()
            if (args.containsKey("incrementalFixture")) return@runCatching incrementalFixture()
            if (args.containsKey("knowledgeFixture")) return@runCatching knowledgeFixture()
            if (args.containsKey("photoFixture")) return@runCatching photoFixture()
            if (args.containsKey("processingFixture")) return@runCatching processingFixture()
            if (args.containsKey("recoveryFixture")) return@runCatching recoveryFixture()
            val title = "Native " + java.util.UUID.randomUUID()
            val text = "# $title\n\n[[Лес]]\n- [ ] Исследовать"
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitForIdleSync()
            val edited = "$text\n\nNative edit"
            runOnMainSync {
                val editor = requireNotNull(findEditor(activity.window.decorView))
                check(editor.text.toString() == text)
                editor.setText(edited)
                activity.onBackPressed()
            }
            val vault = Vault(targetContext)
            val note = vault.all().single { it.title == title }
            check(NoteInfo.strip(note.text) == edited && note.links == listOf("Лес"))
            var removed = false
            if (args.containsKey("fixtureCa")) {
                val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
                val der = Base64.decode(args.getString("fixtureCa"), Base64.DEFAULT)
                store.setCertificateEntry("local-fixture", CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()))
                val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
                val ssl = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
                val original = HttpsURLConnection.getDefaultSSLSocketFactory()
                try {
                    HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
                    check(vault.sync("https://localhost:18443", requireNotNull(args.getString("fixtureKey"))) == 0)
                    vault.remove(listOf(note.id))
                    removed = true
                    check(vault.sync("https://localhost:18443", requireNotNull(args.getString("fixtureKey"))) == 0)
                } finally {
                    HttpsURLConnection.setDefaultSSLSocketFactory(original)
                }
            }
            if (!removed) vault.remove(listOf(note.id))
            check(vault.all().none { it.id == note.id })
            check(NoteInfo.strip(java.io.File(targetContext.filesDir, "trash/${note.id}.md").readText()) == edited)
            runOnMainSync { activity.finish() }
            note.id
        }
        val output = Bundle()
        result.onSuccess { output.putString("noteId", it) }
            .onFailure { output.putString("error", it.stackTraceToString()) }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, output)
    }
}
