package com.example.wordtrack

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

const val ANKI_PERM = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
const val ANKI_BASE = "content://com.ichi2.anki.flashcards"
const val CHANNEL_ID = "lookup"
const val ACTION_LOOKUP = "com.example.wordtrack.LOOKUP"
const val ACTION_SPEAK = "com.example.wordtrack.SPEAK"
const val ACTION_SHOW = "com.example.wordtrack.SHOW"
const val EXTRA_WORD = "word"
const val EXTRA_BODY = "body"
const val NOTIF_ID = 1

fun toast(ctx: Context, msg: String) {
    Handler(Looper.getMainLooper()).post {
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }
}

// ==================== Mạng ====================

object Net {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // Trả về null nếu 404, ném lỗi nếu mã khác 200
    fun get(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code == 404) return null
            if (code != 200) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // Dịch máy. pair dạng "en|vi" hoặc "vi|en". Lỗi thì trả chuỗi rỗng.
    fun translate(text: String, pair: String): String {
        val raw: String?
        try {
            raw = get("https://api.mymemory.translated.net/get?q=" + enc(text.take(450)) + "&langpair=" + enc(pair))
        } catch (e: Exception) {
            return ""
        }
        if (raw == null) return ""
        val out = try {
            JSONObject(raw).optJSONObject("responseData")?.optString("translatedText", "")?.trim().orEmpty()
        } catch (e: Exception) {
            ""
        }
        return if (out.contains("MYMEMORY WARNING", ignoreCase = true)) "" else out
    }
}

// ==================== Từ điển tiếng Anh ====================

data class Sense(val pos: String, val en: String, var vi: String = "")

data class Entry(
    val query: String,
    val matched: String,
    val phonetic: String,
    val senses: List<Sense>,
    val note: String
) {
    fun fullText(): String {
        val sb = StringBuilder()
        if (matched != query) sb.append("Kết quả cho \"$matched\" (bạn nhập \"$query\")\n")
        if (phonetic.isNotEmpty()) sb.append("/$phonetic/\n")
        if (note.isNotEmpty()) sb.append(note).append("\n")
        senses.forEachIndexed { i, s ->
            val pos = if (s.pos.isNotEmpty()) "(${s.pos}) " else ""
            sb.append("\n${i + 1}. $pos${s.en}\n")
            if (s.vi.isNotEmpty()) sb.append("   VI: ${s.vi}\n")
        }
        return sb.toString().trim()
    }

    fun summary(): String {
        val sb = StringBuilder()
        if (phonetic.isNotEmpty()) sb.append("/$phonetic/\n")
        if (note.isNotEmpty()) sb.append(note.take(200)).append("\n")
        senses.take(2).forEachIndexed { i, s ->
            val pos = if (s.pos.isNotEmpty()) "(${s.pos}) " else ""
            sb.append("${i + 1}. $pos${s.en.take(100)}\n")
            if (s.vi.isNotEmpty()) sb.append("   VI: ${s.vi.take(80)}\n")
        }
        return sb.toString().trim()
    }
}

object Dict {
    private const val MAX_SENSES = 8

    fun lookup(word: String): Entry? {
        for (cand in candidates(word)) {
            val raw: String?
            try {
                raw = Net.get("https://api.dictionaryapi.dev/api/v2/entries/en/" + Net.enc(cand))
            } catch (e: Exception) {
                continue
            }
            if (raw == null) continue
            val e = parse(word, cand, raw)
            if (e != null) return e
        }
        return null
    }

    private fun parse(query: String, matched: String, raw: String): Entry? {
        val arr = JSONArray(raw)
        if (arr.length() == 0) return null
        val first = arr.getJSONObject(0)

        var phonetic = first.optString("phonetic", "").replace("/", "").trim()
        val phs = first.optJSONArray("phonetics")
        if (phonetic.isEmpty() && phs != null) {
            for (i in 0 until phs.length()) {
                val t = phs.getJSONObject(i).optString("text", "").replace("/", "").trim()
                if (t.isNotEmpty()) {
                    phonetic = t
                    break
                }
            }
        }

        val senses = mutableListOf<Sense>()
        val meanings = first.optJSONArray("meanings") ?: JSONArray()
        for (i in 0 until meanings.length()) {
            val m = meanings.getJSONObject(i)
            val pos = m.optString("partOfSpeech", "")
            val defs = m.optJSONArray("definitions") ?: JSONArray()
            for (j in 0 until minOf(2, defs.length())) {
                if (senses.size >= MAX_SENSES) break
                val d = defs.getJSONObject(j).optString("definition", "").trim()
                if (d.isNotEmpty()) senses.add(Sense(pos, d))
            }
        }
        if (senses.isEmpty()) return null

        val threads = senses.map { s ->
            Thread { s.vi = Net.translate(s.en, "en|vi") }.also { it.start() }
        }
        threads.forEach { it.join(12000) }

        return Entry(query, matched, phonetic, senses, "")
    }

    // Thử lần lượt: nguyên bản, bỏ từng từ, bỏ đuôi -s/-es/-ed/-ing
    private fun candidates(s: String): List<String> {
        val out = LinkedHashSet<String>()
        out.add(s)
        val words = s.split(" ")
        if (words.size > 1) {
            for (i in words.indices) {
                out.add(words.filterIndexed { j, _ -> j != i }.joinToString(" "))
            }
        }
        for (stem in stems(words.last())) {
            out.add((words.dropLast(1) + stem).joinToString(" "))
        }
        out.remove("")
        return out.toList()
    }

    private fun stems(w: String): List<String> {
        val r = mutableListOf<String>()
        if (w.endsWith("ies") && w.length > 4) r.add(w.dropLast(3) + "y")
        if (w.endsWith("es") && w.length > 3) r.add(w.dropLast(2))
        if (w.endsWith("s") && w.length > 3) r.add(w.dropLast(1))
        if (w.endsWith("ed") && w.length > 4) {
            r.add(w.dropLast(2))
            r.add(w.dropLast(1))
        }
        if (w.endsWith("ing") && w.length > 5) {
            r.add(w.dropLast(3))
            r.add(w.dropLast(3) + "e")
        }
        return r
    }
}

// ==================== Tra thông minh ====================

class LookupResult(val entry: Entry?, val error: String)

object Lookup {
    private val VI_CHARS = Regex(
        "[àáạảãâầấậẩẫăằắặẳẵèéẹẻẽêềếệểễìíịỉĩòóọỏõôồốộổỗơờớợởỡùúụủũưừứựửữỳýỵỷỹđ]",
        RegexOption.IGNORE_CASE
    )

    fun norm(s: String): String = s.replace(Regex("\\s+"), " ").trim().lowercase()

    fun run(ctx: Context, input: String): LookupResult {
        val q = norm(input)
        if (q.isEmpty()) return LookupResult(null, "Từ trống.")
        return if (VI_CHARS.containsMatchIn(q)) viToEn(ctx, q) else enLookup(q)
    }

    private fun enLookup(q: String): LookupResult {
        if (q.split(" ").size <= 4) {
            val e = Dict.lookup(q)
            if (e != null) return LookupResult(e, "")
        }
        val vi = Net.translate(q, "en|vi")
        if (vi.isEmpty()) return LookupResult(null, "Không tra được \"$q\".")
        val note = "Dịch máy: $vi\n" +
            "(Cụm từ, câu hoặc thành ngữ dịch theo máy, có thể không đúng nghĩa thành ngữ)"
        return LookupResult(Entry(q, q, "", emptyList(), note), "")
    }

    private fun viToEn(ctx: Context, q: String): LookupResult {
        val fromDeck = Anki.findEnglishByMeaning(ctx, q)
        if (fromDeck != null) {
            val e = Dict.lookup(fromDeck)
            if (e != null) return LookupResult(e.copy(query = q), "")
            return LookupResult(Entry(q, fromDeck, "", emptyList(), "Từ đã có trong deck Anh."), "")
        }
        val en = Net.translate(q, "vi|en").lowercase().trim().trimEnd('.', '!', '?')
        if (en.isEmpty()) return LookupResult(null, "Không dịch được \"$q\".")
        val e = Dict.lookup(en)
        if (e != null) return LookupResult(e.copy(query = q), "")
        val note = "Dịch máy sang tiếng Anh: $en\n(Có thể không đúng ngữ cảnh)"
        return LookupResult(Entry(q, en, "", emptyList(), note), "")
    }
}

// ==================== AnkiDroid ====================

object Anki {
    class Deck(val id: Long, val name: String)

    private fun clean(s: String): String =
        s.replace(Regex("<[^>]*>"), "").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()

    fun decks(ctx: Context): List<Deck> =
        rows(ctx, "$ANKI_BASE/decks/").map { Deck(it.first, it.second) }.sortedBy { it.name }

    fun rows(ctx: Context, url: String): List<Pair<Long, String>> {
        val c = ctx.contentResolver.query(Uri.parse(url), null, null, null, null)
            ?: throw IllegalStateException("AnkiDroid không trả dữ liệu")
        val out = c.use { parse(it) }
        return out
    }

    private fun parse(c: Cursor): List<Pair<Long, String>> {
        val cols = c.columnNames.map { it.lowercase() }
        val idIdx = listOf("deck_id", "model_id", "_id", "id").map { cols.indexOf(it) }
            .firstOrNull { it >= 0 } ?: -1
        val nameIdx = listOf("deck_name", "model_name", "name").map { cols.indexOf(it) }
            .firstOrNull { it >= 0 } ?: -1

        val out = mutableListOf<Pair<Long, String>>()
        if (idIdx >= 0 && nameIdx >= 0) {
            while (c.moveToNext()) {
                out.add(Pair(c.getLong(idIdx), c.getString(nameIdx) ?: ""))
            }
            return out
        }
        if (c.moveToFirst()) {
            val t = (c.getString(0) ?: "").trim()
            if (t.startsWith("{")) {
                val obj = JSONObject(t)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    val v = obj.opt(k)
                    val name = if (v is JSONObject) v.optString("name", k) else (v?.toString() ?: k)
                    out.add(Pair(id, name))
                }
                return out
            }
        }
        throw IllegalStateException(
            "cột: " + c.columnNames.joinToString() + " | dữ liệu đầu: " +
                (if (c.count > 0) "có" else "rỗng")
        )
    }

    // Tìm từ tiếng Anh trong deck "Anh" có một cụm nghĩa tiếng Việt khớp hoàn toàn
    fun findEnglishByMeaning(ctx: Context, viQuery: String): String? {
        val target = Lookup.norm(viQuery).trimEnd('.')
        val anhId = try {
            decks(ctx).firstOrNull { it.name == "Anh" }?.id
        } catch (e: Exception) {
            null
        }
        if (anhId == null) return null

        val candidates = mutableListOf<Pair<Long, String>>()
        try {
            ctx.contentResolver.query(Uri.parse("$ANKI_BASE/notes"), null, null, null, null)?.use { c ->
                val idI = c.getColumnIndex("_id")
                val fI = c.getColumnIndex("flds")
                if (idI >= 0 && fI >= 0) {
                    while (c.moveToNext()) {
                        val parts = (c.getString(fI) ?: "").split("\u001f")
                        val front = clean(parts.getOrElse(0) { "" })
                        val back = parts.getOrElse(1) { "" }
                        if (front.isNotEmpty() && meaningMatches(back, target)) {
                            candidates.add(Pair(c.getLong(idI), front))
                        }
                    }
                }
                Unit
            }
        } catch (e: Exception) {
            return null
        }

        for ((id, front) in candidates) {
            if (inDeck(ctx, id, anhId)) return front
        }
        return null
    }

    private fun meaningMatches(back: String, target: String): Boolean {
        val text = back.replace(Regex("<[^>]*>"), "\n")
        for (line in text.lines()) {
            val l = line.trim().replace(Regex("^(?i)vi:\\s*"), "")
            for (seg in l.split(Regex("[,;/]"))) {
                if (Lookup.norm(seg).trimEnd('.') == target) return true
            }
        }
        return false
    }

    private fun inDeck(ctx: Context, noteId: Long, deckId: Long): Boolean {
        ctx.contentResolver.query(
            Uri.parse("$ANKI_BASE/notes/$noteId/cards"), null, null, null, null
        )?.use { c ->
            val i = c.getColumnIndex("deck_id")
            if (i >= 0) {
                while (c.moveToNext()) {
                    if (c.getLong(i) == deckId) return true
                }
            }
        }
        return false
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("added", Context.MODE_PRIVATE)

    fun isDuplicate(ctx: Context, word: String): Boolean {
        val target = Lookup.norm(word)
        val viaAnki: Boolean? = try {
            var found = false
            ctx.contentResolver.query(Uri.parse("$ANKI_BASE/notes"), null, null, null, null)?.use { c ->
                val fI = c.getColumnIndex("flds")
                if (fI >= 0) {
                    while (c.moveToNext()) {
                        val front = clean((c.getString(fI) ?: "").split("\u001f")[0])
                        if (Lookup.norm(front) == target) found = true
                    }
                }
                Unit
            }
            found
        } catch (e: Exception) {
            null
        }
        if (viaAnki != null) return viaAnki
        val saved = prefs(ctx).getStringSet("words", emptySet()) ?: emptySet()
        return saved.contains(target)
    }

    fun remember(ctx: Context, word: String) {
        val p = prefs(ctx)
        val set = HashSet<String>(p.getStringSet("words", emptySet()) ?: emptySet())
        set.add(Lookup.norm(word))
        p.edit().putStringSet("words", set).apply()
    }

    // Trả về null nếu thành công, hoặc chuỗi lỗi
    fun add(ctx: Context, deckId: Long, front: String, back: String): String? {
        val models = rows(ctx, "$ANKI_BASE/models/")
        val model = models.firstOrNull { it.second.equals("anh", ignoreCase = true) }
            ?: models.firstOrNull { it.second == "Basic" }
            ?: return "Không thấy loại thẻ anh hoặc Basic. Có: " + models.joinToString { it.second }

        val values = ContentValues()
        values.put("mid", model.first)
        values.put("flds", front + "\u001f" + back.replace("\n", "<br>"))
        values.put("tags", "wordtrack")
        val noteUri = ctx.contentResolver.insert(Uri.parse("$ANKI_BASE/notes"), values)
            ?: return "AnkiDroid từ chối tạo thẻ (loại ${model.second}, mid=${model.first})"

        val cv = ContentValues()
        cv.put("deck_id", deckId)
        ctx.contentResolver.update(Uri.withAppendedPath(noteUri, "cards"), cv, null, null)
        return null
    }
}

// ==================== Đọc to ====================

object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun say(ctx: Context, text: String) {
        if (text.isEmpty()) return
        if (tts == null) {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    tts?.language = Locale.US
                    val p = pending
                    pending = null
                    if (p != null) tts?.speak(p, TextToSpeech.QUEUE_FLUSH, null, "w")
                } else {
                    toast(ctx, "Máy chưa có bộ đọc tiếng Anh")
                }
            }
        }
        if (ready) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "w")
        } else {
            pending = text
        }
    }
}

// ==================== Thông báo ====================

object Notif {
    fun showPrompt(ctx: Context) {
        show(ctx, "Tra từ", "Bấm 'Tra từ khác' rồi gõ từ, cụm từ hoặc câu", null, null, null)
    }

    fun show(
        ctx: Context,
        title: String,
        summary: String,
        tap: Intent?,
        speak: String?,
        add: Intent?
    ) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Tra từ", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.notify(NOTIF_ID, build(ctx, title, summary, tap, speak, add))
    }

    // Tối đa 3 nút: Tra từ khác, Nghe, Thêm vào Anki
    private fun build(
        ctx: Context,
        title: String,
        summary: String,
        tap: Intent?,
        speak: String?,
        add: Intent?
    ): Notification {
        val reply = RemoteInput.Builder(EXTRA_WORD).setLabel("Nhập từ...").build()
        val replyIntent = Intent(ctx, WordReceiver::class.java).setAction(ACTION_LOOKUP)
        val replyPi = PendingIntent.getBroadcast(
            ctx, 1, replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val replyAction = Notification.Action.Builder(
            Icon.createWithResource(ctx, android.R.drawable.ic_menu_search), "Tra từ khác", replyPi
        ).addRemoteInput(reply).build()

        val b = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(title)
            .setContentText(summary.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(summary))
            .setOnlyAlertOnce(true)
            .addAction(replyAction)

        if (speak != null) {
            val spi = PendingIntent.getBroadcast(
                ctx, 2,
                Intent(ctx, WordReceiver::class.java).setAction(ACTION_SPEAK).putExtra(EXTRA_WORD, speak),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_media_play), "Nghe", spi
                ).build()
            )
        }

        if (add != null) {
            val api = PendingIntent.getActivity(
                ctx, 3, add,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_input_add), "Thêm vào Anki", api
                ).build()
            )
        }

        if (tap != null) {
            val tpi = PendingIntent.getActivity(
                ctx, 4, tap,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.setContentIntent(tpi)
        }
        return b.build()
    }
}

// ==================== Nhận lệnh từ thông báo và widget ====================

class WordReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            ACTION_LOOKUP -> {
                val word = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(EXTRA_WORD)?.toString()?.trim().orEmpty()
                if (word.isEmpty()) {
                    Notif.showPrompt(ctx)
                    return
                }
                val pending = goAsync()
                Thread {
                    try {
                        lookupAndNotify(ctx, word)
                    } catch (e: Exception) {
                        Notif.show(ctx, word, "Lỗi: $e", null, null, null)
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
            ACTION_SPEAK -> Speaker.say(ctx, intent.getStringExtra(EXTRA_WORD).orEmpty())
            ACTION_SHOW -> Notif.showPrompt(ctx)
        }
    }

    private fun lookupAndNotify(ctx: Context, word: String) {
        val res = Lookup.run(ctx, word)
        val e = res.entry
        if (e == null) {
            Notif.show(ctx, word, "Không tra được. ${res.error}", null, null, null)
            return
        }
        val full = e.fullText()
        val tap = Intent(ctx, ResultActivity::class.java)
            .putExtra(EXTRA_WORD, e.matched)
            .putExtra(EXTRA_BODY, full)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val add = Intent(ctx, AddActivity::class.java)
            .putExtra(EXTRA_WORD, e.matched)
            .putExtra(EXTRA_BODY, full)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        Notif.show(ctx, e.matched, e.summary(), tap, e.matched, add)
    }
}

class LookupWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_layout)
            val pi = PendingIntent.getBroadcast(
                context, 7,
                Intent(context, WordReceiver::class.java).setAction(ACTION_SHOW),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            appWidgetManager.updateAppWidget(id, views)
        }
    }
}

// ==================== Các màn hình ====================

fun openLookupDialog(act: Activity) {
    val input = EditText(act)
    input.hint = "Nhập từ, cụm từ hoặc câu (Anh hoặc Việt)"
    AlertDialog.Builder(act)
        .setTitle("Tra từ khác")
        .setView(input)
        .setPositiveButton("Tra") { _, _ ->
            val q = input.text.toString().trim()
            if (q.isNotEmpty()) runLookupAndOpen(act, q)
        }
        .setNegativeButton("Hủy", null)
        .show()
}

fun runLookupAndOpen(act: Activity, q: String) {
    Thread {
        val res = Lookup.run(act.applicationContext, q)
        val e = res.entry
        act.runOnUiThread {
            if (e == null) {
                Toast.makeText(act, "Không tra được. ${res.error}", Toast.LENGTH_LONG).show()
            } else {
                val i = Intent(act, ResultActivity::class.java)
                    .putExtra(EXTRA_WORD, e.matched)
                    .putExtra(EXTRA_BODY, e.fullText())
                act.startActivity(i)
            }
        }
    }.start()
}

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS", ANKI_PERM), 1)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 48, 48, 48)

        val info = TextView(this)
        info.text = "WordTrack: tra từ, cụm từ hoặc câu (Anh hoặc Việt). " +
            "Có thể thêm widget 'Tra từ' vào màn hình chính."
        info.textSize = 17f
        root.addView(info)

        root.addView(button("Hiện ô tra từ") { Notif.showPrompt(this) })
        root.addView(button("Tra từ khác") { openLookupDialog(this) })
        root.addView(button("Kiểm tra AnkiDroid") { checkAnki() })

        setContentView(root)
    }

    private fun button(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.setOnClickListener { onClick() }
        return b
    }

    private fun checkAnki() {
        if (checkSelfPermission(ANKI_PERM) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(ANKI_PERM), 2)
            return
        }
        Thread {
            val msg = try {
                val list = Anki.decks(this)
                "Thấy ${list.size} bộ thẻ: " + list.joinToString { it.name }
            } catch (e: Exception) {
                "Lỗi: ${e.javaClass.simpleName}: ${e.message}"
            }
            toast(this, msg)
        }.start()
    }
}

class ResultActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val word = intent.getStringExtra(EXTRA_WORD).orEmpty()
        val body = intent.getStringExtra(EXTRA_BODY).orEmpty()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(40, 40, 40, 40)

        val title = TextView(this)
        title.text = word
        title.textSize = 22f
        title.setTypeface(null, Typeface.BOLD)
        root.addView(title)

        val content = TextView(this)
        content.text = body
        content.textSize = 17f
        content.setTextIsSelectable(true)
        val scroll = ScrollView(this)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("Nghe") { Speaker.say(this, word) }, weight())
        row.addView(button("Thêm vào Anki") {
            startActivity(
                Intent(this, AddActivity::class.java)
                    .putExtra(EXTRA_WORD, word)
                    .putExtra(EXTRA_BODY, body)
            )
        }, weight())
        row.addView(button("Tra từ khác") { openLookupDialog(this) }, weight())
        row.addView(button("Đóng") { finish() }, weight())
        root.addView(row)

        setContentView(root)
    }

    private fun button(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.setOnClickListener { onClick() }
        return b
    }

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
}

// Màn hình trong suốt: hiện danh sách bộ thẻ, thêm thẻ rồi tự đóng
class AddActivity : Activity() {
    private var word = ""
    private var body = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        word = intent.getStringExtra(EXTRA_WORD).orEmpty()
        body = intent.getStringExtra(EXTRA_BODY).orEmpty()
        if (checkSelfPermission(ANKI_PERM) == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            requestPermissions(arrayOf(ANKI_PERM), 2)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            fail("Chưa cấp quyền AnkiDroid nên không thêm được thẻ.")
        }
    }

    private fun start() {
        Thread {
            val dup = Anki.isDuplicate(this, word)
            val decks = try {
                Anki.decks(this)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                when {
                    dup -> fail("\"$word\" đã có trong Anki, không thêm lại.")
                    decks == null -> fail("Không đọc được bộ thẻ. Kiểm tra AnkiDroid đã mở chưa.")
                    decks.isEmpty() -> fail("AnkiDroid chưa có bộ thẻ nào.")
                    else -> showPicker(decks)
                }
            }
        }.start()
    }

    private fun showPicker(decks: List<Anki.Deck>) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val lastId = prefs.getLong("last_deck", -1L)
        val sorted = decks.sortedByDescending { it.id == lastId }
        AlertDialog.Builder(this)
            .setTitle("Thêm \"$word\" vào bộ thẻ")
            .setItems(sorted.map { it.name }.toTypedArray()) { _, which ->
                val deck = sorted[which]
                prefs.edit().putLong("last_deck", deck.id).apply()
                addTo(deck)
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun addTo(deck: Anki.Deck) {
        Thread {
            val err = try {
                Anki.add(this, deck.id, word, body)
            } catch (e: Exception) {
                "${e.javaClass.simpleName}: ${e.message}"
            }
            if (err == null) Anki.remember(this, word)
            runOnUiThread {
                val msg = if (err == null) {
                    "Đã thêm \"$word\" vào ${deck.name}"
                } else {
                    "Lỗi thêm thẻ: $err"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                finish()
            }
        }.start()
    }

    private fun fail(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}
