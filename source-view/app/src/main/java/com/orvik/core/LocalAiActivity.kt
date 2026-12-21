package com.orvik.core

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.provider.DocumentsContract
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
    private var copying = false
    private val requestExportFolder = 811
    private val requestRestoreModel = 812

    private val poll = object : Runnable {
        override fun run() {
            updateUi()
            if (isDownloadActive()) handler.postDelayed(this, 900L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = OrvikTheme.BG
        window.navigationBarColor = OrvikTheme.BG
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
            background = OrvikTheme.page(this@LocalAiActivity)
        }
        val header = TextView(this).apply {
            text = "ЛОКАЛЬНАЯ МОДЕЛЬ"
            setTextColor(OrvikTheme.TEXT)
            textSize = 21f
            setPadding(dp(20), dp(24), dp(16), dp(20))
            background = OrvikTheme.glass(this@LocalAiActivity, 22, true)
        }
        root.addView(header)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        addText(body, "Каталог моделей", OrvikTheme.ACCENT, 17f)
        addText(body, model.name, OrvikTheme.TEXT, 19f)
        addText(body, model.description, OrvikTheme.MUTED, 14f)
        addText(body, "Формат: GGUF · Размер: 2,52 ГиБ · Лицензия: ${model.license}", OrvikTheme.MUTED, 12f)
        addText(body, "Источник: Hugging Face · SHA-256 проверяется после загрузки.", OrvikTheme.MUTED, 12f)

        statusText = addText(body, "Проверка состояния…", OrvikTheme.TEXT, 14f).apply {
            background = OrvikTheme.glass(this@LocalAiActivity, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(OrvikTheme.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF30243D.toInt())
        }
        body.addView(progressBar, LinearLayout.LayoutParams(-1, dp(12)))
        progressText = addText(body, "", 0xFF9AA5B5.toInt(), 12f)
        actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        body.addView(actions)

        addText(body, "Чтобы модель пережила удаление Orvik, сохрани её копию в общую папку Download. После переустановки выбери «Восстановить из Download» — повторно скачивать 2,7 ГБ не придётся. Копия занимает дополнительное место.", 0xFF9AA5B5.toInt(), 12f)

        val back = Button(this).apply {
            text = "Назад"
            isAllCaps = false
            setTextColor(OrvikTheme.TEXT)
            background = OrvikTheme.glass(this@LocalAiActivity, 18, true)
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
            setTextColor(0xFF1A1324.toInt())
            background = OrvikTheme.accent(this@LocalAiActivity, 18)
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
        // There is currently one built-in model. A verified model should become active
        // automatically, otherwise ChatActivity refuses to connect until a second manual tap.
        if (verified && activeId != model.id) {
            prefs.edit().putString(KEY_ACTIVE_MODEL, model.id).apply()
        }
        val isSelected = verified && prefs.getString(KEY_ACTIVE_MODEL, null) == model.id

        when {
            copying -> statusText.text = "Копирование модели…"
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
            copying -> addAction("Идёт копирование…") { }
            verified -> {
                addAction("Сохранить копию в Download") { exportModel() }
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
            else -> {
                addAction("Восстановить из Download") { restoreModel() }
                addAction("Скачать модель (Wi-Fi или мобильная сеть)") { startDownload() }
            }
        }

        if (file.exists() && !verified && !verifying && !isDownloadActive() &&
            downloadStatus != DownloadManager.STATUS_FAILED) {
            verifyModel()
        }
    }


    private fun exportModel() {
        if (!modelFile().isFile || !prefs.getBoolean(KEY_VERIFIED, false)) {
            toast("Сначала нужна проверенная модель.")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, requestExportFolder)
    }

    private fun restoreModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, requestRestoreModel)
    }

    @Deprecated("Use the platform document picker result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        if (requestCode == requestExportFolder) {
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
            exportModelToFolder(uri)
        } else if (requestCode == requestRestoreModel) {
            val flags = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
            restoreModelFromUri(uri)
        }
    }

    private fun exportModelToFolder(treeUri: Uri) {
        if (copying) return
        copying = true
        updateUi()
        verifier.execute {
            var success = false
            var error: String? = null
            try {
                val source = modelFile()
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri)
                )
                val target = DocumentsContract.createDocument(
                    contentResolver, parentUri, "application/octet-stream", model.fileName
                ) ?: throw IllegalStateException("Не удалось создать файл в выбранной папке.")
                val output = contentResolver.openOutputStream(target, "w")
                    ?: throw IllegalStateException("Папка не разрешила запись.")
                source.inputStream().use { input ->
                    output.use { out ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                        out.flush()
                    }
                }
                success = true
            } catch (e: Exception) {
                error = e.message ?: "ошибка копирования"
            }
            handler.post {
                copying = false
                if (success) toast("Копия сохранена. После переустановки выбери её через «Восстановить из Download».")
                else toast("Не удалось сохранить копию: $error")
                updateUi()
            }
        }
    }

    private fun restoreModelFromUri(uri: Uri) {
        if (copying) return
        copying = true
        statusText.text = "Копирую модель в Orvik…"
        actions.removeAllViews()
        addAction("Копирование файла…") { }
        verifier.execute {
            var valid = false
            var error: String? = null
            val destination = modelFile()
            val temporary = File(destination.parentFile, destination.name + ".restore")
            try {
                val parent = destination.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("Не удалось подготовить папку модели.")
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Не удалось открыть выбранный файл.")
                input.use { source ->
                    temporary.outputStream().buffered().use { out ->
                        val buffer = ByteArray(1024 * 1024)
                        var total = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val count = source.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > model.sizeBytes) throw IllegalStateException("Выбранный файл больше ожидаемого.")
                            out.write(buffer, 0, count)
                        }
                    }
                }
                if (temporary.length() != model.sizeBytes ||
                    !sha256(temporary).equals(model.sha256, ignoreCase = true)) {
                    throw IllegalStateException("Размер или SHA-256 не совпадает. Это не та модель либо файл повреждён.")
                }
                if (destination.exists() && !destination.delete()) throw IllegalStateException("Не удалось заменить старый файл модели.")
                if (!temporary.renameTo(destination)) throw IllegalStateException("Не удалось переместить восстановленный файл.")
                valid = true
            } catch (e: Exception) {
                error = e.message ?: "ошибка восстановления"
                temporary.delete()
            }
            handler.post {
                copying = false
                if (valid) {
                    prefs.edit().putBoolean(KEY_VERIFIED, true).putString(KEY_ACTIVE_MODEL, model.id).remove(KEY_DOWNLOAD_ID).apply()
                    toast("Модель восстановлена и проверена. Скачивать заново не нужно.")
                } else toast("Не удалось восстановить модель: $error")
                updateUi()
            }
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
                    prefs.edit()
                        .putBoolean(KEY_VERIFIED, true)
                        .putString(KEY_ACTIVE_MODEL, model.id)
                        .remove(KEY_DOWNLOAD_ID)
                        .apply()
                    toast("Модель загружена, проверена и выбрана. Можно открывать чат.")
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
