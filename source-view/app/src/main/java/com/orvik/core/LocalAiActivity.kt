package com.orvik.core

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

class LocalAiActivity : Activity() {
    private lateinit var downloads: DownloadManager
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var actions: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val verifier = Executors.newSingleThreadExecutor()
    private val model = LocalModelCatalog.models.first()
    private var downloadStatus = -1
    private var verifying = false

    private val poll = object : Runnable {
        override fun run() {
            updateUi()
            if (isDownloadActive()) handler.postDelayed(this, 900L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF090D19.toInt()
        window.navigationBarColor = 0xFF090D19.toInt()
        downloads = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        prefs = getSharedPreferences("local_models", MODE_PRIVATE)
        buildUi()
        updateUi()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        verifier.shutdownNow()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF090D19.toInt())
        }
        val header = TextView(this).apply {
            text = "ЛОКАЛЬНАЯ МОДЕЛЬ"
            setTextColor(0xFFF4F0FA.toInt())
            textSize = 21f
            setPadding(dp(20), dp(24), dp(16), dp(20))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(0xFF151C2B.toInt()); cornerRadius = dp(22).toFloat() }
        }
        root.addView(header)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        addText(body, "Каталог моделей", 0xFF79D8F5.toInt(), 17f)
        addText(body, model.name, 0xFFF4F0FA.toInt(), 19f)
        addText(body, model.description, 0xFF9AA5B5.toInt(), 14f)
        addText(body, "Формат: GGUF · Размер: 2,52 ГиБ · Лицензия: ${model.license}", 0xFF9AA5B5.toInt(), 12f)
        addText(body, "Источник: Hugging Face · SHA-256 проверяется после загрузки.", 0xFF9AA5B5.toInt(), 12f)

        statusText = addText(body, "Проверка состояния…", 0xFFF4F0FA.toInt(), 14f)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
        }
        body.addView(progressBar, LinearLayout.LayoutParams(-1, dp(12)))
        progressText = addText(body, "", 0xFF9AA5B5.toInt(), 12f)
        actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        body.addView(actions)

        addText(body, "Модель загружается отдельно от APK и остаётся в хранилище приложения. Для загрузки можно использовать Wi-Fi или мобильную сеть; файл занимает около 2,7 ГБ. VPN можно оставить включённым. Убедись, что на устройстве достаточно свободного места.", 0xFF9AA5B5.toInt(), 12f)

        val back = Button(this).apply {
            text = "Назад"
            isAllCaps = false
            setOnClickListener { finish() }
        }
        root.addView(back, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    private fun addText(parent: LinearLayout, value: String, color: Int, size: Float): TextView {
        val view = TextView(this).apply {
            text = value
            setTextColor(color)
            textSize = size
            setPadding(dp(8), dp(9), dp(8), dp(9))
        }
        parent.addView(view)
        return view
    }

    private fun addAction(label: String, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(0xFFF4F0FA.toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(0xFF24364A.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0xFF29364A.toInt()) }
            setOnClickListener { action() }
        }
        actions.addView(button, LinearLayout.LayoutParams(-1, -2))
    }

    private fun updateUi() {
        val file = modelFile()
        val id = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        var downloaded = 0L
        var total = model.sizeBytes
        downloadStatus = -1

        if (id > 0L) {
            val cursor = downloads.query(DownloadManager.Query().setFilterById(id))
            cursor?.use {
                if (it.moveToFirst()) {
                    downloadStatus = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val reported = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    if (reported > 0L) total = reported
                }
            }
        }

        val verified = file.exists() && prefs.getBoolean(KEY_VERIFIED, false)
        val activeId = prefs.getString(KEY_ACTIVE_MODEL, null)
        val isSelected = verified && activeId == model.id

        when {
            verifying -> statusText.text = "Проверка целостности файла…"
            verified -> statusText.text = if (isSelected) "Модель загружена, проверена и выбрана." else "Модель загружена и проверена."
            downloadStatus == DownloadManager.STATUS_RUNNING ||
                downloadStatus == DownloadManager.STATUS_PENDING ||
                downloadStatus == DownloadManager.STATUS_PAUSED -> {
                statusText.text = when (downloadStatus) {
                    DownloadManager.STATUS_PAUSED -> "Загрузка приостановлена. Проверь интернет и свободное место."
                    DownloadManager.STATUS_PENDING -> "Загрузка ожидает запуска…"
                    else -> "Загрузка модели…"
                }
            }
            downloadStatus == DownloadManager.STATUS_FAILED -> {
                val reason = queryFailureReason(id)
                statusText.text = "Загрузка оборвалась (код $reason). Можно запустить повторно. Проверь интернет, VPN и свободное место."
            }
            file.exists() && !verified -> {
                statusText.text = "Файл найден, но ещё не подтверждён. Запускаю проверку…"
                verifyModel()
            }
            else -> statusText.text = "Модель ещё не загружена."
        }

        if (downloadStatus == DownloadManager.STATUS_RUNNING ||
            downloadStatus == DownloadManager.STATUS_PENDING ||
            downloadStatus == DownloadManager.STATUS_PAUSED) {
            val percent = if (total > 0L) ((downloaded * 1000L) / total).toInt().coerceIn(0, 1000) else 0
            progressBar.progress = percent
            progressText.text = "${formatBytes(downloaded)} из ${formatBytes(total)} · ${percent / 10.0}%"
        } else {
            progressBar.progress = if (verified) 1000 else 0
            progressText.text = if (verified) "Занято: ${formatBytes(file.length())}" else ""
        }

        actions.removeAllViews()
        when {
            verified -> {
                if (!isSelected) addAction("Выбрать эту модель") {
                    prefs.edit().putString(KEY_ACTIVE_MODEL, model.id).apply()
                    updateUi()
                }
                addAction("Удалить модель") { confirmDelete() }
            }
            downloadStatus == DownloadManager.STATUS_RUNNING ||
                downloadStatus == DownloadManager.STATUS_PENDING ||
                downloadStatus == DownloadManager.STATUS_PAUSED -> addAction("Отменить загрузку") { cancelDownload() }
            downloadStatus == DownloadManager.STATUS_FAILED -> addAction("Повторить загрузку") {
                modelFile().delete()
                prefs.edit().remove(KEY_DOWNLOAD_ID).putBoolean(KEY_VERIFIED, false).apply()
                startDownload()
            }
            else -> addAction("Скачать модель (Wi-Fi или мобильная сеть)") { startDownload() }
        }

        if (file.exists() && !verified && !verifying && !isDownloadActive() &&
            downloadStatus != DownloadManager.STATUS_FAILED) {
            verifyModel()
        }
    }

    private fun startDownload() {
        val directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        if (!directory.exists() && !directory.mkdirs()) {
            toast("Не удалось подготовить папку для модели.")
            return
        }
        val available = StatFs(directory.absolutePath).availableBytes
        if (available < model.sizeBytes + 200L * 1024L * 1024L) {
            AlertDialog.Builder(this)
                .setTitle("Недостаточно места")
                .setMessage("Для файла и временного запаса нужно примерно ${formatBytes(model.sizeBytes + 200L * 1024L * 1024L)}. Сейчас свободно ${formatBytes(available)}.")
                .setPositiveButton("Понятно", null)
                .show()
            return
        }

        val request = DownloadManager.Request(Uri.parse(model.downloadUrl))
            .setTitle("Orvik Core · ${model.name}")
            .setDescription("Загрузка GGUF-модели")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, model.fileName)

        try {
            val id = downloads.enqueue(request)
            prefs.edit()
                .putLong(KEY_DOWNLOAD_ID, id)
                .putBoolean(KEY_VERIFIED, false)
                .apply()
            updateUi()
            handler.removeCallbacks(poll)
            handler.post(poll)
        } catch (e: Exception) {
            toast("Не удалось начать загрузку: ${e.message ?: "ошибка"}")
        }
    }

    private fun cancelDownload() {
        val id = prefs.getLong(KEY_DOWNLOAD_ID, -1L)
        if (id > 0L) downloads.remove(id)
        modelFile().delete()
        prefs.edit().remove(KEY_DOWNLOAD_ID).putBoolean(KEY_VERIFIED, false).apply()
        updateUi()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Удалить модель?")
            .setMessage("Файл модели будет удалён с устройства. Переписки и память Orvik Core не затрагиваются.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                modelFile().delete()
                prefs.edit()
                    .remove(KEY_DOWNLOAD_ID)
                    .remove(KEY_ACTIVE_MODEL)
                    .putBoolean(KEY_VERIFIED, false)
                    .apply()
                updateUi()
            }
            .show()
    }

    private fun verifyModel() {
        if (verifying) return
        val file = modelFile()
        if (!file.exists()) return
        verifying = true
        statusText.text = "Проверка SHA-256. Это может занять некоторое время…"
        verifier.execute {
            val valid = try {
                file.length() == model.sizeBytes && sha256(file).equals(model.sha256, ignoreCase = true)
            } catch (_: Exception) {
                false
            }
            handler.post {
                verifying = false
                if (valid) {
                    prefs.edit().putBoolean(KEY_VERIFIED, true).remove(KEY_DOWNLOAD_ID).apply()
                    toast("Модель загружена и проверена.")
                } else {
                    file.delete()
                    prefs.edit().putBoolean(KEY_VERIFIED, false).remove(KEY_DOWNLOAD_ID).apply()
                    toast("Проверка не пройдена. Файл удалён; его можно скачать повторно.")
                }
                updateUi()
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun queryFailureReason(id: Long): Int {
        val cursor = downloads.query(DownloadManager.Query().setFilterById(id)) ?: return -1
        cursor.use {
            return if (it.moveToFirst()) it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)) else -1
        }
    }

    private fun isDownloadActive(): Boolean =
        downloadStatus == DownloadManager.STATUS_RUNNING ||
            downloadStatus == DownloadManager.STATUS_PENDING ||
            downloadStatus == DownloadManager.STATUS_PAUSED

    private fun modelFile(): File {
        val directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        return File(directory, model.fileName)
    }

    private fun formatBytes(bytes: Long): String =
        String.format(Locale.US, "%.2f ГБ", bytes / (1024.0 * 1024.0 * 1024.0))

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val KEY_DOWNLOAD_ID = "download_id"
        private const val KEY_VERIFIED = "verified"
        private const val KEY_ACTIVE_MODEL = "active_model"
    }
}
