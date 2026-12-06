package com.orvik.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

const val DEFAULT_CONVERSATION_TITLE = "Новый диалог"

/** Ошибка проверки или восстановления резервной копии. Данные приложения при ней не меняются. */
class BackupException(message: String) : Exception(message)

/** Описание таблицы SQLite, которая входит в резервную копию. id в копию пишется, но при импорте не переносится. */
class TableSpec(
    val name: String,
    val textCols: List<String>,
    val intCols: List<String>,
    val hasId: Boolean = false
)

object BackupSchema {
    val tables: List<TableSpec> = listOf(
        TableSpec("memories", listOf("category", "title", "body"), listOf("created_at")),
        TableSpec("conversations", listOf("title"), listOf("created_at"), true),
        TableSpec("messages", listOf("role", "body"), listOf("conversation_id", "created_at")),
        TableSpec("goals", listOf("title", "details", "priority", "status"), listOf("created_at")),
        TableSpec("activity_log", listOf("title", "details"), listOf("created_at")),
        TableSpec("lab_entries", listOf("question", "hypothesis", "experiment", "result"), listOf("created_at")),
        TableSpec("skills", listOf("name", "notes"), listOf("created_at"))
    )
    val names: List<String> = tables.map { it.name }
}

/** Одна строка копии. values содержит только известные колонки: String или Long. */
class BackupRow(val sourceId: Long?, val values: Map<String, Any>)

class ParsedIdentity(val fields: Map<String, String>, val history: List<JSONObject>)

class ParsedBackup(
    val tables: Map<String, List<BackupRow>>,
    val identity: ParsedIdentity?,
    val state: Map<String, Int>?
) {
    fun count(table: String): Int = tables[table]?.size ?: 0
}

object BackupParser {
    const val FORMAT = "orvik-backup-1"

    /**
     * Полностью проверяет файл и ничего не пишет в базу.
     * Любая проблема (битый JSON, неполный файл, неверные типы, сообщение без диалога) — BackupException.
     */
    fun parse(raw: String): ParsedBackup {
        val text = raw.removePrefix("\uFEFF").trim()
        val root: JSONObject = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw BackupException("Файл пустой, повреждён или это не JSON.")
        }
        if (root.optString("format", "") != FORMAT) {
            throw BackupException("Это не резервная копия Orvik Core (ожидался формат $FORMAT).")
        }

        val counts = root.optJSONObject("counts")
        val tables = LinkedHashMap<String, List<BackupRow>>()
        for (spec in BackupSchema.tables) {
            val arr: JSONArray = if (!root.has(spec.name) || root.isNull(spec.name)) {
                JSONArray()
            } else {
                root.optJSONArray(spec.name) ?: throw BackupException("Раздел «${spec.name}» должен быть списком.")
            }
            if (counts != null && counts.has(spec.name)) {
                val expected = counts.optInt(spec.name, -1)
                if (expected != arr.length()) {
                    throw BackupException("Раздел «${spec.name}»: в файле ${arr.length()} записей, а должно быть $expected. Файл неполный.")
                }
            }
            val rows = ArrayList<BackupRow>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                    ?: throw BackupException("Раздел «${spec.name}», запись №${i + 1}: это не объект.")
                rows.add(parseRow(spec, o, i + 1))
            }
            tables[spec.name] = rows
        }

        // Связи: id диалогов уникальны, каждое сообщение ссылается на диалог из этого же файла.
        val convIds = HashSet<Long>()
        for (r in tables["conversations"].orEmpty()) {
            val sid = r.sourceId ?: throw BackupException("Диалог без id.")
            if (!convIds.add(sid)) throw BackupException("В копии два диалога с одинаковым id $sid.")
        }
        val msgs = tables["messages"].orEmpty()
        for (i in msgs.indices) {
            val cid = msgs[i].values["conversation_id"] as Long
            if (!convIds.contains(cid)) {
                throw BackupException("Сообщение №${i + 1} ссылается на диалог $cid, которого нет в копии.")
            }
        }

        val identity: ParsedIdentity? = if (root.has("identity") && !root.isNull("identity")) {
            parseIdentity(root.optJSONObject("identity") ?: throw BackupException("Раздел «identity» должен быть объектом."))
        } else null
        val state: Map<String, Int>? = if (root.has("internal_state") && !root.isNull("internal_state")) {
            parseState(root.optJSONObject("internal_state") ?: throw BackupException("Раздел «internal_state» должен быть объектом."))
        } else null

        return ParsedBackup(tables, identity, state)
    }

    private fun parseRow(spec: TableSpec, o: JSONObject, n: Int): BackupRow {
        val place = "Раздел «${spec.name}», запись №$n"
        val values = LinkedHashMap<String, Any>()
        for (c in spec.textCols) values[c] = readText(o, c, place)
        for (c in spec.intCols) {
            val v = readLong(o, c, place)
            if (v < 0) throw BackupException("$place: поле «$c» не может быть отрицательным.")
            values[c] = v
        }
        if (spec.name == "conversations") {
            val title = values["title"] as String
            if (title.isBlank()) values["title"] = DEFAULT_CONVERSATION_TITLE
        }
        val sourceId: Long? = if (spec.hasId) readLong(o, "id", place) else null
        return BackupRow(sourceId, values)
    }

    private fun parseIdentity(o: JSONObject): ParsedIdentity {
        val fields = LinkedHashMap<String, String>()
        for (k in IdentityFields.keys) {
            if (o.has(k) && !o.isNull(k)) {
                val v = readText(o, k, "identity")
                fields[k] = if (k == "name" && v.isBlank()) IdentityFields.DEFAULT_NAME else v
            }
        }
        val hist = ArrayList<JSONObject>()
        if (o.has("history") && !o.isNull("history")) {
            val arr = o.optJSONArray("history") ?: throw BackupException("identity.history должен быть списком.")
            for (i in 0 until arr.length()) {
                val place = "identity.history[${i + 1}]"
                val h = arr.optJSONObject(i) ?: throw BackupException("$place: это не объект.")
                val savedAt = readLong(h, "saved_at", place)
                if (savedAt < 0) throw BackupException("$place: неверная дата.")
                val f = LinkedHashMap<String, String>()
                for (k in IdentityFields.keys) {
                    f[k] = if (h.has(k) && !h.isNull(k)) readText(h, k, place) else ""
                }
                val restored: Long = if (h.has("restored_from_saved_at") && !h.isNull("restored_from_saved_at")) {
                    readLong(h, "restored_from_saved_at", place)
                } else 0L
                hist.add(IdentityFields.snapshot(f, i + 1, savedAt, restored, h.optBoolean("auto_saved", false)))
            }
        }
        return ParsedIdentity(fields, hist)
    }

    private fun parseState(o: JSONObject): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (k in StateParams.keys) {
            if (o.has(k) && !o.isNull(k)) {
                val v = readLong(o, k, "internal_state")
                if (v < 0 || v > 100) throw BackupException("internal_state: значение «$k» должно быть от 0 до 100.")
                out[k] = v.toInt()
            }
        }
        return out
    }

    private fun readText(o: JSONObject, key: String, place: String): String {
        if (!o.has(key) || o.isNull(key)) throw BackupException("$place: нет поля «$key».")
        val v: Any = o.get(key)
        return when (v) {
            is String -> v
            is Number -> v.toString()
            is Boolean -> v.toString()
            else -> throw BackupException("$place: поле «$key» имеет неверный тип.")
        }
    }

    private fun readLong(o: JSONObject, key: String, place: String): Long {
        if (!o.has(key) || o.isNull(key)) throw BackupException("$place: нет поля «$key».")
        val v: Any = o.get(key)
        return when (v) {
            is Long -> v
            is Int -> v.toLong()
            is Double -> {
                if (v.isNaN() || v.isInfinite() || v != Math.floor(v)) {
                    throw BackupException("$place: поле «$key» должно быть целым числом.")
                }
                v.toLong()
            }
            is String -> v.trim().toLongOrNull() ?: throw BackupException("$place: поле «$key» должно быть числом.")
            else -> throw BackupException("$place: поле «$key» имеет неверный тип.")
        }
    }
}
