package com.orvik.core

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val APP_VERSION = "0.7.0"

private const val BG = 0xFF090D19.toInt()
private const val PANEL = 0xFF151C2B.toInt()
private const val TEXT = 0xFFF4F0FA.toInt()
private const val MUTED = 0xFF9AA5B5.toInt()
private const val ACCENT = 0xFF79D8F5.toInt()
private const val MAX_IMPORT_BYTES = 30 * 1024 * 1024
private const val MESSAGES_INDEX_SQL =
    "CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, created_at, id)"

private val MEMORY_CATEGORIES = listOf("Заметка", "Семантическая", "Событие", "Исследование", "Рабочая")
private val GOAL_PRIORITIES = listOf("Высокий", "Средний", "Низкий")

class ImportResult(val added: Int, val skipped: Int)

class OrvikDb(context: Context) : SQLiteOpenHelper(context, "orvik.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE memories(id INTEGER PRIMARY KEY AUTOINCREMENT, category TEXT NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE conversations(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, conversation_id INTEGER NOT NULL, role TEXT NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE message_feedback(message_id INTEGER PRIMARY KEY, rating INTEGER NOT NULL CHECK(rating IN (-1, 1)), updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE goals(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, details TEXT NOT NULL, priority TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE activity_log(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, details TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE lab_entries(id INTEGER PRIMARY KEY AUTOINCREMENT, question TEXT NOT NULL, hypothesis TEXT NOT NULL, experiment TEXT NOT NULL, result TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE skills(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, notes TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL(MESSAGES_INDEX_SQL)
        db.execSQL("INSERT INTO conversations(title,created_at) VALUES('Первый диалог',${System.currentTimeMillis()})")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // 0.3.0 позволяла переименовать диалог в пустое название
            db.execSQL("UPDATE conversations SET title='$DEFAULT_CONVERSATION_TITLE' WHERE TRIM(title, ' ' || char(9) || char(10) || char(13)) = ''")
            db.execSQL(MESSAGES_INDEX_SQL)
        }
        if (oldVersion < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS message_feedback(message_id INTEGER PRIMARY KEY, rating INTEGER NOT NULL CHECK(rating IN (-1, 1)), updated_at INTEGER NOT NULL)")
        }
    }

    fun add(table: String, values: ContentValues): Long = writableDatabase.insertOrThrow(table, null, values)

    fun rows(sql: String, args: Array<String> = emptyArray()): List<Map<String, String>> {
        val out = mutableListOf<Map<String, String>>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val m = mutableMapOf<String, String>()
                for (i in 0 until c.columnCount) m[c.getColumnName(i)] = c.getString(i) ?: ""
                out.add(m)
            }
        }
        return out
    }

    fun count(sql: String, args: Array<String> = emptyArray()): Int =
        DatabaseUtils.longForQuery(readableDatabase, sql, args).toInt()

    fun delete(table: String, id: String) { writableDatabase.delete(table, "id=?", arrayOf(id)) }

    fun update(table: String, id: String, values: ContentValues) { writableDatabase.update(table, values, "id=?", arrayOf(id)) }

    /** Сохраняет ответ и возвращает его стабильный id для действий и оценок. */
    fun addAssistantMessage(conversationId: Long, body: String): Long {
        val values = ContentValues().apply {
            put("conversation_id", conversationId)
            put("role", "assistant")
            put("body", body)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insertOrThrow("messages", null, values)
    }

    /** Оценка ответа: 1 — полезный, -1 — неверный или бесполезный. */
    fun setMessageFeedback(messageId: Long, rating: Int) {
        require(rating == 1 || rating == -1)
        val values = ContentValues().apply {
            put("message_id", messageId)
            put("rating", rating)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            "message_feedback", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun messageFeedback(messageId: Long): Int? =
        readableDatabase.rawQuery(
            "SELECT rating FROM message_feedback WHERE message_id=?",
            arrayOf(messageId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }

    fun recentFeedback(limit: Int = 8): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        readableDatabase.rawQuery(
            "SELECT f.rating, m.body FROM message_feedback f JOIN messages m ON m.id=f.message_id ORDER BY f.updated_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 20).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) out += cursor.getInt(0) to (cursor.getString(1) ?: "")
        }
        return out
    }

    /** Диалог и его сообщения удаляются одной транзакцией. */
    fun deleteConversation(id: String) {
        val d = writableDatabase
        d.beginTransaction()
        try {
            d.delete("messages", "conversation_id=?", arrayOf(id))
            d.delete("conversations", "id=?", arrayOf(id))
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    /** Пара «сообщение пользователя + ответ системы» пишется атомарно, у каждого сообщения своё время. */
    fun addMessages(conversationId: Long, items: List<Pair<String, String>>) {
        val d = writableDatabase
        d.beginTransaction()
        try {
            var t = System.currentTimeMillis()
            for (item in items) {
                val cv = ContentValues()
                cv.put("conversation_id", conversationId)
                cv.put("role", item.first)
                cv.put("body", item.second)
                cv.put("created_at", t)
                d.insertOrThrow("messages", null, cv)
                t += 1
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    fun exportRoot(): JSONObject {
        val root = JSONObject()
        val counts = JSONObject()
        for (table in BackupSchema.names) {
            val arr = JSONArray()
            readableDatabase.rawQuery("SELECT * FROM $table ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val obj = JSONObject()
                    for (i in 0 until c.columnCount) {
                        val name = c.getColumnName(i)
                        when (c.getType(i)) {
                            Cursor.FIELD_TYPE_INTEGER -> obj.put(name, c.getLong(i))
                            Cursor.FIELD_TYPE_FLOAT -> obj.put(name, c.getDouble(i))
                            Cursor.FIELD_TYPE_NULL -> {}
                            else -> obj.put(name, c.getString(i))
                        }
                    }
                    arr.put(obj)
                }
            }
            root.put(table, arr)
            counts.put(table, arr.length())
        }
        root.put("format", BackupParser.FORMAT)
        root.put("app_version", APP_VERSION)
        root.put("exported_at", System.currentTimeMillis())
        root.put("counts", counts)
        return root
    }

    /**
     * Импорт уже проверенной копии одной транзакцией: либо всё, либо ничего.
     * Дубликат — строка, у которой совпали все колонки кроме id (для сообщений — после переноса на новый id диалога).
     * beforeCommit вызывается внутри транзакции (туда вынесена запись SharedPreferences); если он бросит исключение,
     * вся транзакция откатывается.
     */
    fun importParsed(data: ParsedBackup, beforeCommit: () -> Unit): ImportResult {
        val d = writableDatabase
        var added = 0
        var skipped = 0
        d.beginTransaction()
        try {
            val convMap = HashMap<Long, Long>()
            for (spec in BackupSchema.tables) {
                val rows = data.tables[spec.name] ?: continue
                for (row in rows) {
                    val values = LinkedHashMap<String, Any>(row.values)
                    if (spec.name == "messages") {
                        val oldConv = values["conversation_id"] as Long
                        val newConv = convMap[oldConv]
                            ?: throw BackupException("Сообщение ссылается на неизвестный диалог $oldConv.")
                        values["conversation_id"] = newConv
                    }
                    val existing = findExisting(d, spec.name, values)
                    if (existing != null) {
                        if (spec.name == "conversations") convMap[row.sourceId!!] = existing
                        skipped++
                    } else {
                        val cv = ContentValues()
                        for ((k, v) in values) {
                            when (v) {
                                is Long -> cv.put(k, v)
                                is String -> cv.put(k, v)
                                else -> throw BackupException("Неподдерживаемое значение в поле «$k».")
                            }
                        }
                        val newId = d.insert(spec.name, null, cv)
                        if (newId == -1L) throw BackupException("Не удалось записать строку в «${spec.name}».")
                        if (spec.name == "conversations") convMap[row.sourceId!!] = newId
                        added++
                    }
                }
            }
            beforeCommit()
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        return ImportResult(added, skipped)
    }

    private fun findExisting(d: SQLiteDatabase, table: String, values: Map<String, Any>): Long? {
        // имена колонок берутся только из белого списка BackupSchema, значения передаются параметрами
        val where = values.keys.joinToString(" AND ") { "$it=?" }
        val args = ArrayList<String>()
        for (v in values.values) args.add(v.toString())
        val found: Long? = d.rawQuery("SELECT id FROM $table WHERE $where LIMIT 1", args.toTypedArray()).use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }
        return found
    }
}

class MainActivity : Activity() {
    private lateinit var db: OrvikDb
    private lateinit var content: LinearLayout
    private lateinit var header: TextView
    private var screen = "Главная"
    private val dateFmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale("ru"))
    private val createBackup = 501
    private val openBackup = 502
    private val requestNotifications = 701

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = OrvikDb(this)
        val requestedSection = intent.getStringExtra("open_section")
        if (requestedSection == null) {
            openDefaultChat()
            finish()
            return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        header = TextView(this).apply {
            text = "ORVIK  •  $APP_VERSION\nТвой локальный помощник"
            setTextColor(TEXT); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(24), dp(16), dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFF151F30.toInt(), BG)).apply { cornerRadius = dp(26).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) }
        }
        val headerLp = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(12), dp(12), dp(8)) }
        root.addView(header, headerLp)
        val scroll = ScrollView(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(24)) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(7), dp(6), dp(7), dp(6)); background = GradientDrawable().apply { setColor(0xFF101725.toInt()); cornerRadius = dp(22).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) } }
        listOf("Настройки", "Помощник", "Канал").forEach { label ->
            val active = label == when (screen) { "Помощник" -> "Помощник"; "Канал" -> "Канал"; else -> "Настройки" }
            val b = Button(this).apply {
                text = when(label) { "Настройки" -> "◉\\nНастройки"; "Помощник" -> "☻\\nПомощник"; else -> "➤\\nКанал" }
                textSize = 12f; isAllCaps = false; minWidth = 0; minHeight = dp(66); setPadding(dp(2), dp(5), dp(2), dp(5))
                setTextColor(if (active) ACCENT else MUTED)
                background = GradientDrawable().apply { setColor(if (active) 0xFF24364A.toInt() else 0x00101725); cornerRadius = dp(18).toFloat() }
                setOnClickListener {
                    when(label) {
                        "Настройки" -> show("Главная")
                        "Помощник" -> openDefaultChat()
                        "Канал" -> show("Ещё")
                    }
                }
            }
            nav.addView(b, LinearLayout.LayoutParams(0, dp(70), 1f))
        }
        root.addView(nav)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(root)
        show(requestedSection)
    }

    // ---------- общие помощники ----------

    private fun base(title: String, subtitle: String? = null) {
        screen = title
        content.removeAllViews()
        header.text = "ORVIK CORE  •  $APP_VERSION\n$title"
        if (subtitle != null) text(subtitle, MUTED, 13f)
    }

    private fun text(value: String, color: Int = TEXT, size: Float = 15f) {
        content.addView(TextView(this).apply { text = value; setTextColor(color); textSize = size; setPadding(dp(8), dp(8), dp(8), dp(8)) })
    }

    /** Карточка. Если action не задан (null), карточка просто показывает информацию и не реагирует на нажатие. */
    private fun tileView(title: String, detail: String, action: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(142)
            setPadding(dp(16), dp(15), dp(16), dp(15))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF182333.toInt(), 0xFF151C2B.toInt())).apply {
                cornerRadius = dp(24).toFloat(); setStroke(dp(1), 0xFF29364A.toInt())
            }
            isClickable = true; isFocusable = true
            setOnClickListener { action() }
            addView(TextView(this@MainActivity).apply { text = "✦"; textSize = 23f; setTextColor(ACCENT); setPadding(0, 0, 0, dp(9)) })
            addView(TextView(this@MainActivity).apply { text = title; setTextColor(TEXT); textSize = 17f; typeface = Typeface.DEFAULT_BOLD })
            addView(TextView(this@MainActivity).apply { text = detail; setTextColor(MUTED); textSize = 12f; setPadding(0, dp(6), 0, 0) })
        }
    }

    private fun tileRow(left: View, right: View) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        row.addView(right, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(7)) })
    }
    private fun card(title: String, detail: String, action: (() -> Unit)? = null) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) }
            val t = TextView(this@MainActivity).apply { text = title; setTextColor(TEXT); textSize = 17f; typeface = Typeface.DEFAULT_BOLD }
            val d = TextView(this@MainActivity).apply { text = detail; setTextColor(MUTED); textSize = 13f; setPadding(dp(0), dp(5), dp(0), dp(0)) }
            addView(t); addView(d)
            if (action != null) {
                isClickable = true
                setOnClickListener { action.invoke() }
            }
        }
        box.elevation = dp(2).toFloat()
        val lp = LinearLayout.LayoutParams(-1, -2); lp.setMargins(0, dp(6), 0, dp(8)); content.addView(box, lp)
        box.alpha = 0f; box.translationY = dp(8).toFloat(); box.animate().alpha(1f).translationY(0f).setDuration(180L).start()
    }

    private fun button(label: String, action: () -> Unit) {
        val b = Button(this).apply {
            text = label; isAllCaps = false; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT); setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply { setColor(0xFF24364A.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) }
            setOnClickListener { animate().scaleX(0.98f).scaleY(0.98f).setDuration(70).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(90).start(); action() }.start() }
        }
        val lp = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(6)) }
        content.addView(b, lp)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun fmt(ms: String?): String {
        val v = ms?.toLongOrNull() ?: return ""
        return dateFmt.format(Date(v))
    }

    private fun convTitle(row: Map<String, String>): String {
        val t = row["title"] ?: ""
        return if (t.isBlank()) DEFAULT_CONVERSATION_TITLE else t
    }

    private fun spinner(options: List<String>, current: String?): Spinner {
        val list = options.toMutableList()
        // значение, которого нет в списке (например, из импорта), не должно тихо заменяться при редактировании
        if (current != null && current.isNotBlank() && !list.contains(current)) list.add(current)
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list)
        sp.setSelection(if (current == null) 0 else list.indexOf(current).coerceAtLeast(0))
        return sp
    }

    /** Диалог формы: при ошибке проверки (onSave вернул false) остаётся открытым, введённый текст не пропадает. */
    private fun formDialog(title: String, view: View, positive: String = "Сохранить", onSave: () -> Boolean) {
        val sv = ScrollView(this)
        sv.addView(view)
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(sv)
            .setNegativeButton("Отмена", null).setPositiveButton(positive, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (onSave()) dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** Выполняет запись в БД; при ошибке показывает сообщение и возвращает false. */
    private fun guard(what: String, block: () -> Unit): Boolean {
        return try {
            block()
            true
        } catch (e: Exception) {
            toast("$what: ${e.message ?: "неизвестная ошибка"}")
            false
        }
    }

    private fun show(which: String) {
        when (which) {
            "Главная" -> home()
            "Личность" -> identity()
            "Память" -> memories()
            "Чаты" -> chats()
            "Цели" -> goals()
            "Ещё" -> more()
            "Плагины" -> plugins()
        }
    }

    // ---------- главная ----------

    private fun home() {
        base("Настройки", "Внешний вид и функции Орвика")
        val memCount = db.count("SELECT COUNT(*) FROM memories")
        val activeGoals = db.count("SELECT COUNT(*) FROM goals WHERE status!=?", arrayOf("Завершена"))
        val chatCount = db.count("SELECT COUNT(*) FROM conversations")
        text("Быстрый доступ", ACCENT, 16f)
        tileRow(tileView("Личность", "Характер и профиль") { identity() }, tileView("Память", "$memCount воспоминаний") { memories() })
        tileRow(tileView("Диалоги", "$chatCount сохранённых") { chats() }, tileView("Цели", "$activeGoals активных") { goals() })
        tileRow(tileView("Комната", "Пространство Орвика") { startActivity(Intent(this, RoomActivity::class.java)) }, tileView("Модель", "Загрузка и управление") { startActivity(Intent(this, LocalAiActivity::class.java)) })
        tileRow(tileView("Лаборатория", "Эксперименты и идеи") { lab() }, tileView("Резервная копия", "Импорт и экспорт данных") { backup() })
        text("Дополнительно", ACCENT, 16f)
        card("Инициативность Орвика", "Настройка самостоятельных сообщений и уведомлений") { initiative() }
    }
    // ---------- личность ----------

    private fun identityStore(): IdentityStore = IdentityStore(getSharedPreferences("identity", MODE_PRIVATE))
    private fun identity() {
        base("Личность", "Профиль хранится локально и переживает обновления приложения.")
        val store = identityStore()
        val current = store.currentFields()
        val edits = LinkedHashMap<String, EditText>()
        IdentityFields.labels.forEach { pair ->
            val label = pair.first
            val key = pair.second
            text(label, ACCENT, 13f)
            val e = EditText(this).apply {
                setText(current[key] ?: "")
                setTextColor(TEXT); setHintTextColor(MUTED); hint = "Заполнить…"
                background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) }; setPadding(dp(12), dp(8), dp(12), dp(8)); minLines = if (key == "name") 1 else 2
            }
            content.addView(e); edits[key] = e
        }
        text("Настройки характера Орвика", ACCENT, 16f)
        text("Ползунки влияют на стиль ответов локальной модели.", MUTED, 12f)
        val personalityPrefs = getSharedPreferences("personality", MODE_PRIVATE)
        val sliderSpecs = listOf(
            Triple("Дружелюбие", "friendliness", 65),
            Triple("Энтузиазм", "enthusiasm", 45),
            Triple("Юмор", "humor", 45),
            Triple("Любознательность", "curiosity", 70),
            Triple("Самостоятельность", "independence", 65),
            Triple("Подробность", "detail", 45),
            Triple("Инициативность", "initiative", 40)
        )
        for ((label, key, defaultValue) in sliderSpecs) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(PANEL); cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFF29364A.toInt())
                }
            }
            val valueLabel = TextView(this).apply {
                setTextColor(TEXT); textSize = 14f
                text = "$label · ${personalityPrefs.getInt(key, defaultValue)}%"
            }
            val seek = SeekBar(this).apply {
                max = 100
                progress = personalityPrefs.getInt(key, defaultValue).coerceIn(0, 100)
                progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                thumbTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        valueLabel.text = "$label · $value%"
                        if (fromUser) personalityPrefs.edit().putInt(key, value).apply()
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }
            row.addView(valueLabel)
            row.addView(seek)
            content.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, dp(3), 0, dp(5))
            })
        }
        button("Сохранить новую версию личности") {
            val raw = LinkedHashMap<String, String>()
            for (entry in edits.entries) raw[entry.key] = entry.value.text.toString()
            val fields = IdentityFields.normalize(raw)
            var newVersion = 0
            val ok = guard("Не удалось сохранить версию") { newVersion = store.saveVersion(fields) }
            if (ok) {
                if (newVersion == 0) {
                    toast("Изменений нет — новая версия не создана")
                } else {
                    log("Обновлена личность", "Сохранена версия профиля $newVersion")
                    toast("Сохранена версия $newVersion")
                    identity()
                }
            }
        }
        text("Версия профиля: ${store.version()}", MUTED, 12f)
        button("Показать историю версий") { showIdentityHistory(store) }
    }

    private fun versionTitle(o: JSONObject): String {
        val sb = StringBuilder()
        sb.append("Версия ").append(o.optInt("version")).append(" · ").append(dateFmt.format(Date(o.optLong("saved_at"))))
        if (o.optBoolean("auto_saved", false)) sb.append(" · автосохранение перед заменой")
        val from = o.optLong("restored_from_saved_at", 0L)
        if (from > 0L) sb.append(" · восстановлена из версии от ").append(dateFmt.format(Date(from)))
        return sb.toString()
    }

    private fun showIdentityHistory(store: IdentityStore) {
        val list = store.history().sortedByDescending { it.optInt("version") }
        if (list.isEmpty()) {
            toast("История пока пуста — сохрани первую версию")
            return
        }
        val lines = list.map { versionTitle(it) }.toTypedArray()
        AlertDialog.Builder(this).setTitle("История личности")
            .setItems(lines) { _, which -> showIdentityVersion(store, list[which]) }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun showIdentityVersion(store: IdentityStore, o: JSONObject) {
        val version = o.optInt("version")
        val fields = IdentityFields.fieldsOf(o)
        val sb = StringBuilder()
        IdentityFields.labels.forEach { pair ->
            val v = fields[pair.second] ?: ""
            sb.append(pair.first).append(":\n").append(if (v.isBlank()) "—" else v).append("\n\n")
        }
        val tv = TextView(this).apply { text = sb.toString().trim(); setTextColor(TEXT); textSize = 15f; setPadding(dp(40), dp(20), dp(40), dp(10)) }
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this).setTitle(versionTitle(o)).setView(sv)
            .setPositiveButton("Восстановить") { _, _ -> confirmRestoreVersion(store, version) }
            .setNeutralButton("К списку") { _, _ -> showIdentityHistory(store) }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun confirmRestoreVersion(store: IdentityStore, version: Int) {
        AlertDialog.Builder(this)
            .setMessage("Восстановить версию $version? Она станет новой версией профиля, а текущий профиль останется в истории. Несохранённые правки в полях на экране «Личность» будут заменены.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Восстановить") { _, _ ->
                var result = -1
                val ok = guard("Не удалось восстановить версию") { result = store.restore(version) }
                if (ok) {
                    if (result == 0) {
                        toast("Профиль уже совпадает с версией $version")
                    } else if (result < 0) {
                        toast("Версия $version не найдена")
                    } else {
                        log("Восстановлена личность", "Версия $version восстановлена как версия $result")
                        toast("Версия $version восстановлена как версия $result")
                        identity()
                    }
                }
            }.show()
    }

    // ---------- память ----------

    private fun memories() {
        base("Память", "Категории отделяют заметки, знания, события и текущий рабочий контекст.")
        button("＋ Добавить запись") { editMemory(null) }
        val rows = db.rows("SELECT * FROM memories ORDER BY created_at DESC, id DESC")
        if (rows.isEmpty()) text("Пока нет записей. Добавь первую заметку.")
        rows.forEach { r ->
            card("${r["category"]}: ${r["title"]}", "${r["body"]}\n${fmt(r["created_at"])}") {
                AlertDialog.Builder(this).setTitle(r["title"]).setItems(arrayOf("Изменить", "Удалить")) { _, which ->
                    if (which == 0) {
                        editMemory(r)
                    } else {
                        confirmDelete("Удалить запись?") {
                            if (guard("Не удалось удалить запись") { db.delete("memories", r["id"]!!); log("Удалена память", r["title"] ?: "") }) memories()
                        }
                    }
                }.show()
            }
        }
    }

    private fun editMemory(row: Map<String, String>?) {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(4), dp(18), dp(4)) }
        val category = spinner(MEMORY_CATEGORIES, row?.get("category"))
        val title = EditText(this).apply { hint = "Заголовок"; setText(row?.get("title") ?: "") }
        val body = EditText(this).apply { hint = "Содержание"; minLines = 4; setText(row?.get("body") ?: "") }
        layout.addView(category); layout.addView(title); layout.addView(body)
        formDialog(if (row == null) "Новая запись" else "Изменить запись", layout) {
            val t = title.text.toString().trim()
            val b = body.text.toString().trim()
            if (t.isEmpty() || b.isEmpty()) {
                toast("Заполни заголовок и содержание")
                false
            } else {
                val ok = guard("Не удалось сохранить запись") {
                    val cv = ContentValues()
                    cv.put("category", category.selectedItem.toString()); cv.put("title", t); cv.put("body", b)
                    if (row == null) {
                        cv.put("created_at", System.currentTimeMillis())
                        db.add("memories", cv)
                    } else {
                        db.update("memories", row["id"]!!, cv)
                    }
                    log("Изменена память", t)
                }
                if (ok) memories()
                ok
            }
        }
    }

    // ---------- диалоги ----------

    private fun titleField(initial: String): EditText {
        return EditText(this).apply {
            hint = "Название диалога"
            setText(initial)
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(120))
        }
    }

    private fun chats() {
        base("Диалоги", "Локальные переписки и ответы модели Orvik.")
        button("＋ Новый диалог") {
            val e = titleField("")
            formDialog("Новый диалог", e, "Создать") {
                // пустое название заменяется на «Новый диалог»; дальше везде используется название из БД
                val title = e.text.toString().trim().ifBlank { DEFAULT_CONVERSATION_TITLE }
                var newId = -1L
                val ok = guard("Не удалось создать диалог") {
                    val cv = ContentValues()
                    cv.put("title", title); cv.put("created_at", System.currentTimeMillis())
                    newId = db.add("conversations", cv)
                    log("Создан диалог", title)
                }
                if (ok) openChat(newId.toString())
                ok
            }
        }
        val sql = "SELECT c.*, (SELECT COUNT(*) FROM messages m WHERE m.conversation_id=c.id) AS n FROM conversations c ORDER BY c.created_at DESC, c.id DESC"
        db.rows(sql).forEach { r ->
            card(convTitle(r), "${r["n"]} сообщений · ${fmt(r["created_at"])}") { openChat(r["id"]!!) }
        }
    }
    private fun openChat(id: String) {
        startActivity(Intent(this, ChatActivity::class.java).putExtra(ChatActivity.EXTRA_CONVERSATION_ID, id))
    }
    private fun openDefaultChat() {
        val latest = db.rows("SELECT id FROM conversations ORDER BY created_at DESC, id DESC LIMIT 1").firstOrNull()?.get("id")
        if (latest != null) { openChat(latest); return }
        val values = ContentValues().apply { put("title", DEFAULT_CONVERSATION_TITLE); put("created_at", System.currentTimeMillis()) }
        openChat(db.add("conversations", values).toString())
    }

    // ---------- цели ----------

    private fun goals() {
        base("Цели", "Цели пользователя и будущие предложения Орвика. Автономное создание целей пока не включено.")
        button("＋ Добавить цель") { editGoal(null) }
        val sql = "SELECT * FROM goals ORDER BY CASE priority WHEN 'Высокий' THEN 0 WHEN 'Средний' THEN 1 ELSE 2 END, created_at DESC, id DESC"
        db.rows(sql).forEach { r ->
            card("${r["title"]} · ${r["priority"]}", "${r["status"]}\n${r["details"]}") {
                AlertDialog.Builder(this).setTitle(r["title"]).setItems(arrayOf("Изменить", "Отметить завершённой", "Удалить")) { _, w ->
                    when (w) {
                        0 -> editGoal(r)
                        1 -> {
                            val cv = ContentValues()
                            cv.put("status", "Завершена")
                            if (guard("Не удалось обновить цель") { db.update("goals", r["id"]!!, cv); log("Цель завершена", r["title"] ?: "") }) goals()
                        }
                        2 -> confirmDelete("Удалить цель?") {
                            if (guard("Не удалось удалить цель") { db.delete("goals", r["id"]!!); log("Удалена цель", r["title"] ?: "") }) goals()
                        }
                    }
                }.show()
            }
        }
    }

    private fun editGoal(row: Map<String, String>?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(0), dp(16), dp(0)) }
        val title = EditText(this).apply { hint = "Название"; setText(row?.get("title") ?: "") }
        val details = EditText(this).apply { hint = "Описание и план"; minLines = 3; setText(row?.get("details") ?: "") }
        val priority = spinner(GOAL_PRIORITIES, row?.get("priority"))
        box.addView(title); box.addView(details); box.addView(priority)
        formDialog("Цель", box) {
            val t = title.text.toString().trim()
            if (t.isEmpty()) {
                toast("Заполни название цели")
                false
            } else {
                val ok = guard("Не удалось сохранить цель") {
                    val cv = ContentValues()
                    cv.put("title", t); cv.put("details", details.text.toString().trim()); cv.put("priority", priority.selectedItem.toString())
                    cv.put("status", row?.get("status") ?: "Активна")
                    if (row == null) {
                        cv.put("created_at", System.currentTimeMillis())
                        db.add("goals", cv)
                    } else {
                        db.update("goals", row["id"]!!, cv)
                    }
                    log("Изменена цель", t)
                }
                if (ok) goals()
                ok
            }
        }
    }

    // ---------- плагины ----------

    private fun plugins() {
        base("Плагины", "Подключай инструменты, которыми Орвик сможет пользоваться прямо из чата.")
        val prefs = getSharedPreferences("plugins", MODE_PRIVATE)

        fun plugin(title: String, description: String, key: String, defaultEnabled: Boolean = false) {
            val enabled = prefs.getBoolean(key, defaultEnabled)
            card(title, description + if (enabled) "\n\nСостояние: подключён" else "\n\nСостояние: выключен")
            button(if (enabled) "Отключить" else "Подключить") {
                prefs.edit().putBoolean(key, !enabled).apply()
                plugins()
            }
        }

        plugin(
            "Поиск в интернете",
            "Поиск свежей информации через веб-поиск. Орвик сможет получать заголовки, краткие описания и ссылки на источники.",
            "web_search_enabled",
            true
        )
        plugin(
            "YouTube",
            "Поиск публичных видео и каналов по запросу. Пока без доступа к личному аккаунту, подпискам и истории просмотров.",
            "youtube_search_enabled"
        )
        plugin(
            "GitHub",
            "Поиск публичных репозиториев, описаний и ссылок. Для приватных репозиториев и изменений в твоём аккаунте позже понадобится отдельное безопасное подключение.",
            "github_search_enabled"
        )
        card("Локальная модель", "Управление загруженной моделью и её резервной копией") {
            startActivity(Intent(this, LocalAiActivity::class.java))
        }
        text("Плагины здесь подключаются как встроенные модули. Установка стороннего исполняемого кода пока не поддерживается: новые расширения будем добавлять через проверенный каталог и отдельные разрешения.", MUTED, 12f)
    }

    // ---------- дополнительно ----------

    private fun more() {
        base("Дополнительно", "Журнал, лаборатория, навыки, внутреннее состояние и резервные копии.")
        card("Локальная ИИ", "Загрузка и управление локальными моделями") { startActivity(Intent(this, LocalAiActivity::class.java)) }
        card("Инициативность Орвика", "Настройка самостоятельных сообщений и уведомлений") { initiative() }
        card("Журнал активности", "Хронология действий и изменений") { activityLog() }
        card("Orvik Laboratory", "Гипотезы и эксперименты") { lab() }
        card("Навыки", "Каталог навыков и подтверждённого опыта") { skills() }
        card("Внутреннее состояние", "Экспериментальные вычислительные параметры") { state() }
        card("Резервная копия", "Экспорт или импорт JSON") { backup() }
    }

    private fun initiative() {
        base("Инициативность", "Орвик может сам сформировать сообщение локальной моделью и прислать уведомление. Функция работает на устройстве.")
        val prefs = getSharedPreferences("initiative", MODE_PRIVATE)
        val enabled = prefs.getBoolean("enabled", false)
        val interval = prefs.getInt("interval_hours", 12).coerceIn(6, 24)
        card("Состояние", if (enabled) "Включено · примерно раз в $interval ч" else "Выключено")
        card("Ограничения", "Тихие часы: 23:00–08:00. Проверка откладывается при низком заряде и пока открыт чат Орвика. Нужна загруженная и выбранная локальная модель.")
        button(if (enabled) "Выключить инициативность" else "Разрешить Орвику писать первым") {
            if (enabled) {
                InitiativeScheduler.disable(this)
                log("Инициативность отключена", "Самостоятельные сообщения выключены")
                initiative()
            } else if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), requestNotifications)
            } else {
                enableInitiative()
            }
        }
        if (enabled) {
            button("Попросить Орвика написать сейчас") {
                InitiativeScheduler.runNow(this)
                toast("Запрос поставлен в очередь. Модели может понадобиться несколько минут.")
            }
        }
        button("Изменить интервал · $interval ч") {
            val choices = arrayOf("Раз в 6 часов", "Раз в 12 часов", "Раз в 24 часа")
            val values = intArrayOf(6, 12, 24)
            val selected = values.indexOf(interval).coerceAtLeast(0)
            AlertDialog.Builder(this).setTitle("Частота сообщений")
                .setSingleChoiceItems(choices, selected) { dialog, which ->
                    val chosen = values[which]
                    prefs.edit().putInt("interval_hours", chosen).apply()
                    if (enabled) InitiativeScheduler.enable(this, chosen)
                    dialog.dismiss()
                    initiative()
                }.setNegativeButton("Отмена", null).show()
        }
        text("Сообщения создаются локальной моделью. Если модель не выбрана или уведомления запрещены, Орвик не будет отправлять сообщения.", MUTED, 12f)
    }

    private fun enableInitiative() {
        val interval = getSharedPreferences("initiative", MODE_PRIVATE).getInt("interval_hours", 12)
        InitiativeScheduler.enable(this, interval)
        log("Инициативность включена", "Орвик сможет писать первым примерно раз в $interval ч")
        toast("Инициативность включена")
        initiative()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestNotifications) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                enableInitiative()
            } else {
                toast("Без разрешения на уведомления Орвик не сможет сообщить о новом сообщении")
            }
        }
    }

    private fun log(title: String, details: String) {
        val cv = ContentValues()
        cv.put("title", title); cv.put("details", details); cv.put("created_at", System.currentTimeMillis())
        db.add("activity_log", cv)
    }

    private fun activityLog() {
        base("Журнал активности", "Записи об изменениях, сохранениях и событиях.")
        val total = db.count("SELECT COUNT(*) FROM activity_log")
        if (total == 0) {
            text("Журнал пока пуст.")
        } else {
            if (total > 200) text("Показаны последние 200 из $total записей.", MUTED, 12f)
            db.rows("SELECT * FROM activity_log ORDER BY created_at DESC, id DESC LIMIT 200").forEach { r ->
                card(r["title"] ?: "", "${r["details"]}\n${fmt(r["created_at"])}")
            }
        }
    }

    private fun lab() {
        base("Orvik Laboratory", "Исследовательский журнал. Записи пока создаются вручную.")
        button("＋ Новая запись лаборатории") {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(0), dp(16), dp(0)) }
            val q = EditText(this).apply { hint = "Исследовательский вопрос" }
            val h = EditText(this).apply { hint = "Гипотеза" }
            val e = EditText(this).apply { hint = "Эксперимент"; minLines = 2 }
            val r = EditText(this).apply { hint = "Результат и вывод"; minLines = 2 }
            listOf(q, h, e, r).forEach { box.addView(it) }
            formDialog("Эксперимент", box) {
                val question = q.text.toString().trim()
                if (question.isEmpty()) {
                    toast("Заполни исследовательский вопрос")
                    false
                } else {
                    val ok = guard("Не удалось сохранить запись") {
                        val cv = ContentValues()
                        cv.put("question", question); cv.put("hypothesis", h.text.toString().trim())
                        cv.put("experiment", e.text.toString().trim()); cv.put("result", r.text.toString().trim())
                        cv.put("created_at", System.currentTimeMillis())
                        db.add("lab_entries", cv)
                        log("Добавлен эксперимент", question)
                    }
                    if (ok) lab()
                    ok
                }
            }
        }
        db.rows("SELECT * FROM lab_entries ORDER BY created_at DESC, id DESC").forEach { r ->
            card(r["question"] ?: "", "Гипотеза: ${r["hypothesis"]}\nЭксперимент: ${r["experiment"]}\nРезультат: ${r["result"]}")
        }
    }

    private fun skills() {
        base("Навыки", "Не присваиваем выдуманные уровни. Здесь фиксируется опыт и подтверждённые результаты.")
        button("＋ Добавить навык или опыт") {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(0), dp(16), dp(0)) }
            val name = EditText(this).apply { hint = "Навык" }
            val notes = EditText(this).apply { hint = "Подтверждённый опыт или примеры"; minLines = 3 }
            box.addView(name); box.addView(notes)
            formDialog("Новый навык", box) {
                val n = name.text.toString().trim()
                if (n.isEmpty()) {
                    toast("Заполни название навыка")
                    false
                } else {
                    val ok = guard("Не удалось сохранить навык") {
                        val cv = ContentValues()
                        cv.put("name", n); cv.put("notes", notes.text.toString().trim()); cv.put("created_at", System.currentTimeMillis())
                        db.add("skills", cv)
                    }
                    if (ok) skills()
                    ok
                }
            }
        }
        db.rows("SELECT * FROM skills ORDER BY name, id").forEach { r -> card(r["name"] ?: "", r["notes"] ?: "") }
    }

    private fun state() {
        base("Внутреннее состояние", "Это вычислительные параметры для будущей модели поведения, а не доказательство субъективных переживаний.")
        val prefs = getSharedPreferences("state", MODE_PRIVATE)
        StateParams.keys.forEach { label ->
            val current = prefs.getInt(label, 50)
            val caption = TextView(this).apply { text = "$label: $current"; setTextColor(ACCENT); textSize = 14f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
            content.addView(caption)
            val seek = SeekBar(this).apply { max = 100; progress = current }
            content.addView(seek)
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                    caption.text = "$label: $p"
                    if (u) prefs.edit().putInt(label, p).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { log("Изменено состояние", "$label: ${s?.progress}") }
            })
        }
        text("Параметры задаются вручную. Позднее их сможет обновлять логика модели по наблюдаемым событиям.", MUTED, 12f)
    }

    // ---------- резервные копии ----------

    private fun backup() {
        base("Резервная копия", "Экспорт сохраняет все данные приложения, профиль личности с историей версий и внутреннее состояние. Импорт ничего не удаляет: дубликаты пропускаются, а файл сначала полностью проверяется.")
        button("Экспортировать резервную копию") {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "OrvikCore-backup-$stamp.json")
            }
            launchPicker(intent, createBackup)
        }
        button("Импортировать резервную копию") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
            }
            launchPicker(intent, openBackup)
        }
        text("Совет: сохраняй резервную копию после важных изменений и перед обновлением.", MUTED, 12f)
    }

    private fun launchPicker(intent: Intent, code: Int) {
        try {
            startActivityForResult(intent, code)
        } catch (e: Exception) {
            toast("Не удалось открыть выбор файла: ${e.message ?: "нет подходящего приложения"}")
        }
    }

    @Deprecated("Legacy activity result API used for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == createBackup) {
            try {
                writeBackup(uri)
            } catch (e: Exception) {
                toast("Экспорт не удался: ${e.message ?: "неизвестная ошибка"}")
            }
        } else if (requestCode == openBackup) {
            try {
                prepareImport(uri)
            } catch (e: Exception) {
                toast("Импорт отменён, данные не изменены.\n${e.message ?: "неизвестная ошибка"}")
            }
        }
    }

    private fun writeBackup(uri: Uri) {
        val root = db.exportRoot()
        root.put("identity", identityStore().export())
        val sp = getSharedPreferences("state", MODE_PRIVATE)
        val st = JSONObject()
        for (k in StateParams.keys) st.put(k, sp.getInt(k, 50))
        root.put("internal_state", st)
        val bytes = root.toString(2).toByteArray(Charsets.UTF_8)
        // "wt" — с обрезкой файла, иначе при перезаписи старого файла в конце останется мусор и JSON сломается
        val out = contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("Не удалось открыть файл для записи")
        out.use { stream ->
            stream.write(bytes)
            stream.flush()
        }
        log("Экспорт резервной копии", "Записей в файле: ${BackupSchema.names.sumOf { name -> root.optJSONArray(name)?.length() ?: 0 }}")
        toast("Резервная копия сохранена")
    }

    private fun readLimited(uri: Uri): String {
        val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Не удалось открыть файл")
        val bytes = input.use { s ->
            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = s.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_IMPORT_BYTES) throw BackupException("Файл слишком большой (больше 30 МБ).")
                buf.write(chunk, 0, n)
            }
            buf.toByteArray()
        }
        return String(bytes, Charsets.UTF_8)
    }

    /** Шаг 1: прочитать и полностью проверить файл, показать итог. Базу и профиль здесь не трогаем. */
    private fun prepareImport(uri: Uri) {
        val parsed = BackupParser.parse(readLimited(uri))
        val sb = StringBuilder("Файл проверен, ошибок нет. В копии:\n")
        sb.append("• записей памяти: ").append(parsed.count("memories")).append('\n')
        sb.append("• диалогов: ").append(parsed.count("conversations")).append('\n')
        sb.append("• сообщений: ").append(parsed.count("messages")).append('\n')
        sb.append("• целей: ").append(parsed.count("goals")).append('\n')
        sb.append("• записей журнала: ").append(parsed.count("activity_log")).append('\n')
        sb.append("• экспериментов: ").append(parsed.count("lab_entries")).append('\n')
        sb.append("• навыков: ").append(parsed.count("skills")).append('\n')
        if (parsed.identity != null) sb.append("• профиль личности и ").append(parsed.identity.history.size).append(" версий в истории\n")
        if (parsed.state != null) sb.append("• внутреннее состояние\n")
        sb.append("\nУже существующие записи будут пропущены, ничего не удаляется. Текущий профиль будет заменён профилем из копии, но сохранится в истории версий. Если что-то пойдёт не так, изменения откатятся полностью.")
        AlertDialog.Builder(this).setTitle("Импорт резервной копии").setMessage(sb.toString())
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Импортировать") { _, _ -> runImport(parsed) }.show()
    }

    private fun snapshotPrefs(p: SharedPreferences): Map<String, Any?> = HashMap<String, Any?>(p.all)

    private fun restorePrefs(p: SharedPreferences, snap: Map<String, Any?>) {
        val ed = p.edit().clear()
        for (entry in snap.entries) {
            val v = entry.value
            when (v) {
                is String -> ed.putString(entry.key, v)
                is Int -> ed.putInt(entry.key, v)
                is Long -> ed.putLong(entry.key, v)
                is Boolean -> ed.putBoolean(entry.key, v)
                is Float -> ed.putFloat(entry.key, v)
                else -> {}
            }
        }
        ed.commit()
    }

    /** Шаг 2: одна транзакция БД + запись профиля внутри неё. При любой ошибке откатываются и БД, и SharedPreferences. */
    private fun runImport(parsed: ParsedBackup) {
        val idPrefs = getSharedPreferences("identity", MODE_PRIVATE)
        val stPrefs = getSharedPreferences("state", MODE_PRIVATE)
        val idBefore = snapshotPrefs(idPrefs)
        val stBefore = snapshotPrefs(stPrefs)
        val result = try {
            db.importParsed(parsed) {
                val identityData = parsed.identity
                if (identityData != null) IdentityStore(idPrefs).applyBackup(identityData)
                val stateData = parsed.state
                if (stateData != null) {
                    val ed = stPrefs.edit()
                    for (entry in stateData.entries) ed.putInt(entry.key, entry.value)
                    if (!ed.commit()) throw BackupException("Не удалось записать внутреннее состояние.")
                }
            }
        } catch (e: Exception) {
            restorePrefs(idPrefs, idBefore)
            restorePrefs(stPrefs, stBefore)
            toast("Импорт отменён, данные не изменены.\n${e.message ?: "неизвестная ошибка"}")
            return
        }
        guard("Импорт выполнен, но запись в журнал не удалась") {
            log("Импорт резервной копии", "Добавлено: ${result.added}, пропущено дубликатов: ${result.skipped}")
        }
        toast("Импорт завершён: добавлено ${result.added}, пропущено дубликатов ${result.skipped}")
        show("Главная")
    }

    private fun confirmDelete(message: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(message).setNegativeButton("Отмена", null).setPositiveButton("Удалить") { _, _ -> action() }.show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}