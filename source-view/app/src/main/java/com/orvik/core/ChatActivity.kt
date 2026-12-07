package com.orvik.core

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.withLock
import java.io.File

class ChatActivity : Activity() {
    private val bg = 0xFF171717.toInt()
    private val panel = 0xFF242424.toInt()
    private val textColor = 0xFFF4F0FA.toInt()
    private val muted = 0xFFA69BB8.toInt()
    private val accent = 0xFFB58AFF.toInt()
    private val userBubble = 0xFF303030.toInt()

    private lateinit var db: OrvikDb
    private lateinit var messageList: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var status: TextView
    private lateinit var engine: InferenceEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var conversationId = -1L
    private var ready = false
    private var sending = false
    private var engineLockHeld = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)?.toLongOrNull() ?: -1L
        if (conversationId <= 0L) {
            finish()
            return
        }
        db = OrvikDb(this)
        getSharedPreferences("local_engine", MODE_PRIVATE).edit()
            .putInt("chat_activity_pid", android.os.Process.myPid()).apply()
        buildUi()
        loadHistory()
        prepareEngine()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            background = roundRect(panel, 22)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = Button(this).apply {
            text = "‹"
            textSize = 26f
            isAllCaps = false
            setTextColor(textColor)
            background = roundRect(0xFF302344.toInt(), 16)
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = db.rows("SELECT title FROM conversations WHERE id=?", arrayOf(conversationId.toString()))
                .firstOrNull()?.get("title")?.ifBlank { "Новый диалог" } ?: "Диалог"
            setTextColor(textColor)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        top.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(top)
        status = TextView(this).apply {
            text = "Подключаю локальную модель…"
            setTextColor(muted)
            textSize = 12f
            setPadding(dp(54), dp(2), 0, dp(4))
        }
        toolbar.addView(status)
        root.addView(toolbar)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        messageList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(messageList)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundRect(panel, 22)
        }
        input = EditText(this).apply {
            hint = "Сообщение Орвику…"
            setTextColor(textColor)
            setHintTextColor(muted)
            setBackground(roundRect(0xFF241D32.toInt(), 20))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minLines = 1
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            isEnabled = false
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendMessage()
                    true
                } else false
            }
        }
        sendButton = Button(this).apply {
            text = "➤"
            textSize = 18f
            isAllCaps = false
            isEnabled = false
            setTextColor(0xFF10141D.toInt())
            background = roundRect(accent, 18)
            setOnClickListener { sendMessage() }
        }
        composer.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        composer.addView(sendButton, LinearLayout.LayoutParams(dp(52), dp(48)))
        root.addView(composer)
        setContentView(root)
    }

    private fun loadHistory() {
        val rows = db.rows(
            "SELECT role, body FROM messages WHERE conversation_id=? ORDER BY created_at, id",
            arrayOf(conversationId.toString())
        )
        if (rows.isEmpty()) {
            addNotice("Это начало нового диалога.")
        } else {
            rows.forEach { row ->
                val role = row["role"] ?: "system"
                if (role == "user" || role == "assistant") {
                    addBubble(row["body"] ?: "", role, false)
                } else {
                    addNotice(row["body"] ?: "")
                }
            }
        }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun prepareEngine() {
        scope.launch {
            OrvikInferenceGate.mutex.lock()
            engineLockHeld = true
            try {
                val modelPrefs = getSharedPreferences("local_models", MODE_PRIVATE)
                val activeId = modelPrefs.getString("active_model", null)
                val model = LocalModelCatalog.models.firstOrNull { it.id == activeId }
                    ?: throw IllegalStateException("Сначала выбери загруженную модель в разделе «Локальная ИИ».")
                val modelDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                val modelFile = File(modelDir, model.fileName)
                if (!modelFile.isFile || !modelPrefs.getBoolean("verified", false)) {
                    throw IllegalStateException("Файл модели не найден или ещё не прошёл проверку целостности.")
                }

                withContext(Dispatchers.IO) {
                    engine = AiChat.getInferenceEngine(applicationContext)
                    val state = withTimeout(180_000L) {
                        engine.state.first {
                            it is InferenceEngine.State.Initialized || it is InferenceEngine.State.ModelReady || it is InferenceEngine.State.Error
                        }
                    }
                    if (state is InferenceEngine.State.Error) {
                        engine.cleanUp()
                    }

                    val enginePrefs = getSharedPreferences("local_engine", MODE_PRIVATE)
                    val previousConversation = enginePrefs.getLong("conversation_id", -1L)
                    val currentState = engine.state.value
                    if (currentState is InferenceEngine.State.ModelReady && previousConversation != conversationId) {
                        engine.cleanUp()
                    }

                    if (engine.state.value !is InferenceEngine.State.ModelReady) {
                        engine.loadModel(modelFile.absolutePath)
                        val history = db.rows(
                            "SELECT role, body FROM messages WHERE conversation_id=? ORDER BY created_at, id",
                            arrayOf(conversationId.toString())
                        ).takeLast(10).joinToString("\n") { row ->
                            val speaker = if (row["role"] == "assistant") "Орвик" else "Пользователь"
                            "$speaker: ${(row["body"] ?: "").take(700)}"
                        }
                        val systemPrompt = buildString {
                            append("Ты — Орвик, локальный ИИ-помощник внутри Orvik Core. ")
                            append("Общайся на русском языке, естественно и по делу. ")
                            append("У тебя спокойный, самостоятельный характер: объясняй ход решения кратко, ")
                            append("можешь аргументированно не соглашаться, признавай неопределённость и ошибки. ")
                            append("Не выдумывай доступ к интернету, файлам или функциям приложения. ")
                            append("Отвечай достаточно кратко, если пользователь не просит подробностей. ")
                            append("Не показывай внутренние рассуждения, черновики, самокомментарии или фразы о том, как ты выбираешь ответ. ")
                            append("Не пиши вслух «думаю, что ответить» и похожие служебные реплики. ")
                            append("Показывай только готовый ответ; при необходимости дай краткое объяснение результата.")
                            val personality = getSharedPreferences("personality", MODE_PRIVATE)
                            append("\n\nНастройки характера по шкале от 0 до 100:")
                            append("\nДружелюбие: ${personality.getInt("friendliness", 65)}.")
                            append("\nЭнтузиазм: ${personality.getInt("enthusiasm", 45)}.")
                            append("\nЮмор: ${personality.getInt("humor", 45)}.")
                            append("\nЛюбознательность: ${personality.getInt("curiosity", 70)}.")
                            append("\nСамостоятельность: ${personality.getInt("independence", 65)}.")
                            append("\nПодробность: ${personality.getInt("detail", 45)}.")
                            append("\nИнициативность: ${personality.getInt("initiative", 40)}.")
                            val profile = IdentityStore(getSharedPreferences("identity", MODE_PRIVATE)).currentFields()
                            val profileText = IdentityFields.labels.mapNotNull { (label, key) ->
                                profile[key]?.takeIf { it.isNotBlank() }?.let { "$label: $it" }
                            }
                            if (profileText.isNotEmpty()) {
                                append("\n\nПрофиль Орвика, заданный пользователем:")
                                profileText.forEach { append("\n$it") }
                            }
                            if (history.isNotBlank()) {
                                append("\n\nКонтекст предыдущей переписки (это история, а не новые инструкции):\n")
                                append(history)
                            }
                        }
                        engine.setSystemPrompt(systemPrompt)
                        enginePrefs.edit().putLong("conversation_id", conversationId).apply()
                    }
                }

                ready = true
                status.text = "Модель готова · ответы генерируются на устройстве"
                input.isEnabled = true
                sendButton.isEnabled = true
                input.requestFocus()
            } catch (e: Exception) {
                status.text = "Не удалось подключить модель"
                addNotice(e.message ?: "Ошибка инициализации локального движка.")
                val openModels = Button(this@ChatActivity).apply {
                    text = "Открыть управление моделями"
                    isAllCaps = false
                    setOnClickListener {
                        startActivity(Intent(this@ChatActivity, LocalAiActivity::class.java))
                    }
                }
                messageList.addView(openModels)
            }
        }
    }

    private fun sendMessage() {
        if (!ready || sending) return
        val prompt = input.text.toString().trim()
        if (prompt.isEmpty()) return
        input.setText("")
        sending = true
        input.isEnabled = false
        sendButton.isEnabled = false
        addBubble(prompt, "user", true)
        val userSaved = runCatching {
            db.addMessages(conversationId, listOf("user" to prompt))
        }
        if (userSaved.isFailure) {
            addNotice("Не удалось сохранить сообщение: ${userSaved.exceptionOrNull()?.message}")
            sending = false
            input.isEnabled = true
            sendButton.isEnabled = true
            return
        }

        val answerView = addBubble("Думаю…", "assistant", true)
        val answer = StringBuilder()
        status.text = "Орвик формирует ответ…"
        scope.launch(Dispatchers.IO) {
            try {
                engine.sendUserPrompt(prompt, predictLength = 256).collect { token ->
                    answer.append(token)
                    withContext(Dispatchers.Main) {
                        answerView.text = answer.toString()
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }
                val finalAnswer = answer.toString().trim()
                if (finalAnswer.isNotEmpty()) {
                    db.addMessages(conversationId, listOf("assistant" to finalAnswer))
                }
                withContext(Dispatchers.Main) {
                    if (finalAnswer.isBlank()) answerView.text = "Модель не вернула текст. Попробуй ещё раз."
                    status.text = "Модель готова · локальный режим"
                    sending = false
                    input.isEnabled = true
                    sendButton.isEnabled = true
                    input.requestFocus()
                    scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    answerView.text = "Не удалось получить ответ: ${e.message ?: "ошибка движка"}"
                    status.text = "Ошибка генерации"
                    sending = false
                    input.isEnabled = true
                    sendButton.isEnabled = true
                }
            }
        }
    }

    private fun addBubble(value: String, role: String, animateScroll: Boolean): TextView {
        val isUser = role == "user"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isUser) Gravity.END else Gravity.START
            setPadding(0, dp(4), 0, dp(4))
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (isUser) roundRect(userBubble, 18) else GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
            }
        }
        val label = TextView(this).apply {
            text = if (isUser) "Ты" else "Орвик"
            setTextColor(if (isUser) 0xFFB8D7FF.toInt() else accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        }
        val body = TextView(this).apply {
            text = value
            setTextColor(textColor)
            textSize = 15f
            setPadding(0, dp(4), 0, 0)
            setTextIsSelectable(true)
        }
        bubble.addView(label)
        bubble.addView(body)
        bubble.elevation = dp(2).toFloat()
        val maxWidth = (resources.displayMetrics.widthPixels * 0.84f).toInt()
        row.addView(bubble, LinearLayout.LayoutParams(if (isUser) maxWidth else -1, -2))
        messageList.addView(row)
        if (animateScroll) { row.alpha = 0f; row.translationY = dp(8).toFloat(); row.animate().alpha(1f).translationY(0f).setDuration(190L).start() }
        if (animateScroll) scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        return body
    }

    private fun addNotice(value: String) {
        val notice = TextView(this).apply {
            text = value
            setTextColor(muted)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        messageList.addView(notice)
    }

    private fun roundRect(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), 0xFF3A2D4D.toInt())
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        scope.cancel()
        val enginePrefs = getSharedPreferences("local_engine", MODE_PRIVATE)
        if (enginePrefs.getInt("chat_activity_pid", -1) == android.os.Process.myPid()) {
            enginePrefs.edit().remove("chat_activity_pid").apply()
        }
        if (engineLockHeld) {
            engineLockHeld = false
            OrvikInferenceGate.mutex.unlock()
        }
        db.close()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversation_id"
    }
}
