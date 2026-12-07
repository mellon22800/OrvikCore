package com.orvik.core

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import java.util.Calendar
import java.util.concurrent.TimeUnit

object OrvikInferenceGate {
    val mutex = Mutex()
}

private const val INITIATIVE_WORK = "orvik_initiative_periodic"
private const val INITIATIVE_TEST_WORK = "orvik_initiative_test"
private const val INITIATIVE_CHANNEL = "orvik_initiative"
private const val INITIATIVE_NOTIFICATION_ID = 7301

object InitiativeScheduler {
    fun enable(context: Context, intervalHours: Int) {
        val safeHours = intervalHours.coerceIn(6, 24)
        context.getSharedPreferences("initiative", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true)
            .putInt("interval_hours", safeHours)
            .apply()

        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<InitiativeWorker>(safeHours.toLong(), TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            INITIATIVE_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun runNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<InitiativeWorker>()
            .setInputData(Data.Builder().putBoolean("force", true).build())
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            INITIATIVE_TEST_WORK,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun disable(context: Context) {
        context.getSharedPreferences("initiative", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", false)
            .apply()
        WorkManager.getInstance(context).cancelUniqueWork(INITIATIVE_WORK)
        WorkManager.getInstance(context).cancelUniqueWork(INITIATIVE_TEST_WORK)
    }
}

class InitiativeWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (isChatActivityAlive()) return Result.success()
        if (!OrvikInferenceGate.mutex.tryLock()) return Result.success()
        return try {
            runInitiative()
        } finally {
            OrvikInferenceGate.mutex.unlock()
        }
    }

    private suspend fun runInitiative(): Result {
        val prefs = applicationContext.getSharedPreferences("initiative", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return Result.success()
        if (!hasNotificationPermission()) return Result.success()
        if (isQuietHours()) return Result.success()
        if (isChatActivityAlive()) return Result.success()

        val intervalMs = prefs.getInt("interval_hours", 12).coerceIn(6, 24) * 60L * 60L * 1000L
        val now = System.currentTimeMillis()
        val minimumGap = if (inputData.getBoolean("force", false)) 15L * 60L * 1000L else intervalMs
        if (now - prefs.getLong("last_sent_at", 0L) < minimumGap) return Result.success()

        val modelPrefs = applicationContext.getSharedPreferences("local_models", Context.MODE_PRIVATE)
        val activeId = modelPrefs.getString("active_model", null)
        val model = LocalModelCatalog.models.firstOrNull { it.id == activeId } ?: return Result.success()
        if (!modelPrefs.getBoolean("verified", false)) return Result.success()

        val modelDir = applicationContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
            ?: applicationContext.filesDir
        val modelFile = java.io.File(modelDir, model.fileName)
        if (!modelFile.isFile || !modelFile.canRead()) return Result.success()

        val db = OrvikDb(applicationContext)
        var engine: InferenceEngine? = null
        try {
            val currentEngine = AiChat.getInferenceEngine(applicationContext)
            engine = currentEngine
            val initial = withTimeout(180_000L) {
                currentEngine.state.first {
                    it is InferenceEngine.State.Initialized ||
                        it is InferenceEngine.State.ModelReady ||
                        it is InferenceEngine.State.Error
                }
            }
            if (initial is InferenceEngine.State.Error || initial is InferenceEngine.State.ModelReady) {
                currentEngine.cleanUp()
            }
            if (currentEngine.state.value !is InferenceEngine.State.Initialized) {
                throw IllegalStateException("Локальный движок сейчас занят.")
            }

            val conversationId = run {
                currentEngine.loadModel(modelFile.absolutePath)
                currentEngine.setSystemPrompt(buildSystemPrompt())
                val prompt = buildInitiativePrompt(db)
                val generated = StringBuilder()
                withTimeout(7L * 60L * 1000L) {
                    currentEngine.sendUserPrompt(prompt, predictLength = 112).collect { token ->
                        generated.append(token)
                    }
                }
                val message = generated.toString().trim().take(1800)
                if (message.equals("[NO_MESSAGE]", ignoreCase = true)) return@run -1L
                if (message.length < 20) throw IllegalStateException("Модель не сформировала содержательное сообщение.")

                val values = ContentValues().apply {
                    put("title", "Орвик пишет первым")
                    put("created_at", System.currentTimeMillis())
                }
                val id = db.add("conversations", values)
                db.addMessages(id, listOf("assistant" to message))
                prefs.edit().putLong("last_sent_at", System.currentTimeMillis()).apply()
                id
            }
            if (conversationId > 0L) showNotification(conversationId, db)
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return if (runAttemptCount < 3) Result.retry() else Result.success()
        } finally {
            runCatching {
                val current = engine
                if (current != null) {
                    val state = current.state.value
                    if (state is InferenceEngine.State.ModelReady || state is InferenceEngine.State.Error) {
                        current.cleanUp()
                    }
                }
            }
            db.close()
        }
    }

    private fun buildSystemPrompt(): String {
        val p = applicationContext.getSharedPreferences("identity", Context.MODE_PRIVATE)
        val profile = listOf(
            "Имя: ${p.getString("name", "Орвик")}",
            "Описание: ${p.getString("description", "")}",
            "Характер: ${p.getString("personality", "")}",
            "Принципы: ${p.getString("principles", "")}",
            "Интересы: ${p.getString("interests", "")}",
            "Долгосрочные цели: ${p.getString("goals", "")}"
        ).filterNot { it.endsWith(": ") }.joinToString("\n")
        return "Ты — Орвик, локальный ИИ-помощник. Общайся на русском, естественно и без шаблонных приветствий. " +
            "У тебя самостоятельный, спокойный характер. Не выдумывай факты, действия и чувства. " +
            "Можешь проявлять инициативу, но уважай время пользователя и не дави на него.\n" + profile
    }

    private fun buildInitiativePrompt(db: OrvikDb): String {
        val memories = db.rows(
            "SELECT category, title, body FROM memories ORDER BY created_at DESC, id DESC LIMIT 5"
        ).joinToString("\n") { "${it["category"]}: ${it["title"]} — ${it["body"]}".take(350) }
        val goals = db.rows(
            "SELECT title, details, priority FROM goals WHERE status!='Завершена' ORDER BY created_at DESC LIMIT 5"
        ).joinToString("\n") { "${it["title"]} (${it["priority"]}): ${it["details"]}".take(300) }
        val recent = db.rows(
            "SELECT c.title, m.role, m.body FROM messages m JOIN conversations c ON c.id=m.conversation_id ORDER BY m.created_at DESC, m.id DESC LIMIT 6"
        ).asReversed().joinToString("\n") {
            val speaker = if (it["role"] == "assistant") "Ты" else "Пользователь"
            "$speaker: ${it["body"]}".take(400)
        }
        return buildString {
            append("Ты сам начинаешь разговор. Напиши одно короткое, уместное сообщение пользователю. ")
            append("Опирайся на контекст, если он действительно помогает: можно продолжить важную тему, ")
            append("уточнить результат ранее обсуждавшейся задачи или предложить конкретную полезную идею. ")
            append("Не повторяй одно и то же, не придумывай, что выполнял работу в фоне, и не изображай ")
            append("человеческие переживания. Если нет действительно полезного повода написать, верни ровно [NO_MESSAGE].\n")
            if (memories.isNotBlank()) append("\nВажные записи памяти:\n").append(memories)
            if (goals.isNotBlank()) append("\nАктивные цели:\n").append(goals)
            if (recent.isNotBlank()) append("\nНедавняя переписка:\n").append(recent)
        }
    }

    private fun isQuietHours(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour >= 23 || hour < 8
    }

    private fun isChatActivityAlive(): Boolean {
        val pid = applicationContext.getSharedPreferences("local_engine", Context.MODE_PRIVATE)
            .getInt("chat_activity_pid", -1)
        return pid == android.os.Process.myPid()
    }

    private fun hasNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < 33 ||
            applicationContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun showNotification(conversationId: Long, db: OrvikDb) {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(INITIATIVE_CHANNEL, "Сообщения Орвика", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val message = db.rows(
            "SELECT body FROM messages WHERE conversation_id=? ORDER BY created_at DESC, id DESC LIMIT 1",
            arrayOf(conversationId.toString())
        ).firstOrNull()?.get("body").orEmpty()
        val intent = Intent(applicationContext, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conversationId.toString())
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            applicationContext,
            conversationId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = android.app.Notification.Builder(applicationContext, INITIATIVE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Орвик пишет первым")
            .setContentText(message.take(120))
            .setStyle(android.app.Notification.BigTextStyle().bigText(message.take(400)))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(INITIATIVE_NOTIFICATION_ID, notification)
    }
}
