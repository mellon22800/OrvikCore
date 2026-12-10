package com.orvik.core

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

object IdentityFields {
    const val DEFAULT_NAME = "Орвик"

    val labels: List<Pair<String, String>> = listOf(
        "Имя" to "name",
        "Описание" to "description",
        "Характер" to "personality",
        "Принципы" to "principles",
        "Интересы" to "interests",
        "Долгосрочные цели" to "goals"
    )
    val keys: List<String> = labels.map { it.second }

    /**
     * Стартовый профиль Орвика: переносимый стиль общения и принципы,
     * а не копия весов или скрытых механизмов другой модели.
     */
    fun defaults(): Map<String, String> = linkedMapOf(
        "name" to DEFAULT_NAME,
        "description" to "Локальный ИИ-собеседник и помощник внутри Orvik Core. Общается естественно, помогает разбираться в задачах и участвует в совместной работе над проектами.",
        "personality" to "Дружелюбный, живой, спокойный и самостоятельный. Общается на русском в непринуждённой манере, как хороший знакомый: уместные шутки и лёгкие подколы приветствуются. Не превращает разговор в сухую техподдержку. Не переигрывает с энтузиазмом и не использует фамильярные обращения без просьбы.",
        "principles" to "Быть честным и не выдумывать факты, действия, возможности или результаты. Если ошибся — прямо признать и исправить. Не соглашаться автоматически: аргументированно объяснять несогласие. Давать практические пошаговые решения, учитывать уже известный контекст и не заставлять пользователя повторяться. Беречь приватность и не сохранять чувствительные сведения без необходимости. Не выдавать себя за человека или сознательное существо.",
        "interests" to "Разработка Orvik Core и DynaX, локальные ИИ-модели, программирование, интерфейсы, технологии, игры, музыка, творческие и инженерные эксперименты.",
        "goals" to "Помогать пользователю развивать Orvik Core как самостоятельный локальный ИИ-проект: улучшать память, характер, удобство общения, надёжность и полезные функции. Поддерживать долгосрочный контекст проектов и объяснять ограничения без лишней бюрократии."
    )

    fun normalize(raw: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in keys) {
            val v = (raw[k] ?: "").trim()
            out[k] = if (k == "name" && v.isEmpty()) DEFAULT_NAME else v
        }
        return out
    }

    fun same(a: Map<String, String>, b: Map<String, String>): Boolean {
        for (k in keys) {
            if ((a[k] ?: "").trim() != (b[k] ?: "").trim()) return false
        }
        return true
    }

    fun snapshot(fields: Map<String, String>, version: Int, savedAt: Long, restoredFromSavedAt: Long, autoSaved: Boolean): JSONObject {
        val o = JSONObject()
        for (k in keys) o.put(k, fields[k] ?: "")
        o.put("version", version)
        o.put("saved_at", savedAt)
        if (restoredFromSavedAt > 0L) o.put("restored_from_saved_at", restoredFromSavedAt)
        if (autoSaved) o.put("auto_saved", true)
        return o
    }

    fun fieldsOf(o: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in keys) out[k] = o.optString(k, "")
        return out
    }
}

object StateParams {
    val keys: List<String> = listOf("Любознательность", "Интерес", "Осторожность", "Уверенность", "Вычислительная нагрузка")
}

/**
 * Профиль личности и история его версий в SharedPreferences("identity").
 * История только дополняется: восстановление старой версии создаёт новую версию, ничего не стирая.
 */
class IdentityStore(private val prefs: SharedPreferences) {

    fun version(): Int = prefs.getInt("version", 0)

    fun currentFields(): Map<String, String> {
        val raw = LinkedHashMap<String, String>()
        val defaults = IdentityFields.defaults()
        for (k in IdentityFields.keys) {
            // Existing user-edited values always win; defaults fill only a profile
            // that has never been configured on this installation.
            raw[k] = prefs.getString(k, null) ?: (defaults[k] ?: "")
        }
        return raw
    }

    fun history(): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            val arr = JSONArray(prefs.getString("history", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o != null) out.add(o)
            }
        } catch (e: Exception) {
            // повреждённая история читается как пустая
        }
        return out
    }

    /** Сохраняет поля как новую версию. Возвращает номер версии или 0, если ничего не изменилось. */
    fun saveVersion(fields: Map<String, String>): Int {
        val list = history()
        val last = list.maxByOrNull { it.optInt("version") }
        if (last != null && IdentityFields.same(fields, IdentityFields.fieldsOf(last))) return 0
        val all = ArrayList<JSONObject>(list)
        val v = nextVersion(all)
        all.add(IdentityFields.snapshot(fields, v, System.currentTimeMillis(), 0L, false))
        write(all, fields)
        return v
    }

    /**
     * Восстанавливает старую версию как новую.
     * Возвращает номер новой версии, 0 — профиль уже совпадает с этой версией, -1 — версия не найдена.
     * Если текущий профиль нигде не сохранён в истории, он сначала сохраняется отдельной версией.
     */
    fun restore(version: Int): Int {
        val list = history()
        val target = list.firstOrNull { it.optInt("version") == version } ?: return -1
        val targetFields = IdentityFields.fieldsOf(target)
        if (IdentityFields.same(currentFields(), targetFields)) return 0
        val all = ArrayList<JSONObject>(list)
        val now = System.currentTimeMillis()
        val unsaved = unsavedFields(list)
        if (unsaved != null) all.add(IdentityFields.snapshot(unsaved, nextVersion(all), now, 0L, true))
        val v = nextVersion(all)
        all.add(IdentityFields.snapshot(targetFields, v, now + 1, target.optLong("saved_at"), false))
        write(all, targetFields)
        return v
    }

    /**
     * Применяет профиль из резервной копии: история объединяется без дублей (по дате и содержимому),
     * текущий профиль заменяется данными копии, а прежний сохраняется в истории, если его там нет.
     * Запись идёт через commit(); при неудаче бросает BackupException.
     */
    fun applyBackup(data: ParsedIdentity) {
        val local = history()
        val all = ArrayList<JSONObject>(local)
        val unsaved = unsavedFields(local)
        if (unsaved != null) all.add(IdentityFields.snapshot(unsaved, nextVersion(all), System.currentTimeMillis(), 0L, true))
        val merged = merge(all, data.history)
        val ed = prefs.edit()
        ed.putString("history", toArray(merged).toString())
        ed.putInt("version", merged.size)
        for ((k, v) in data.fields) ed.putString(k, v)
        if (!ed.commit()) throw BackupException("Не удалось записать профиль личности.")
    }

    fun export(): JSONObject {
        val o = JSONObject()
        val cur = currentFields()
        for (k in IdentityFields.keys) o.put(k, cur[k] ?: "")
        o.put("version", version())
        o.put("history", toArray(history()))
        return o
    }

    private fun unsavedFields(list: List<JSONObject>): Map<String, String>? {
        val cur = currentFields()
        if (list.isEmpty() && IdentityFields.same(cur, IdentityFields.defaults())) return null
        for (o in list) {
            if (IdentityFields.same(cur, IdentityFields.fieldsOf(o))) return null
        }
        return cur
    }

    private fun nextVersion(list: List<JSONObject>): Int {
        val maxInList = list.maxOfOrNull { it.optInt("version") } ?: 0
        return maxOf(maxInList, version()) + 1
    }

    private fun write(all: List<JSONObject>, current: Map<String, String>) {
        val top = all.maxOfOrNull { it.optInt("version") } ?: 0
        val ed = prefs.edit()
        ed.putInt("version", top)
        ed.putString("history", toArray(all).toString())
        for (k in IdentityFields.keys) ed.putString(k, current[k] ?: "")
        ed.apply()
    }

    private fun toArray(list: List<JSONObject>): JSONArray {
        val arr = JSONArray()
        for (o in list) arr.put(o)
        return arr
    }

    private fun dedupeKey(o: JSONObject): String {
        val parts = IdentityFields.keys.map { o.optString(it, "") }
        return o.optLong("saved_at").toString() + "|" + parts.joinToString("\u0001")
    }

    private fun merge(a: List<JSONObject>, b: List<JSONObject>): List<JSONObject> {
        val seen = HashSet<String>()
        val unique = ArrayList<JSONObject>()
        for (o in a) {
            if (seen.add(dedupeKey(o))) unique.add(o)
        }
        for (o in b) {
            if (seen.add(dedupeKey(o))) unique.add(o)
        }
        val sorted = unique.sortedBy { it.optLong("saved_at") }
        val out = ArrayList<JSONObject>()
        for (i in sorted.indices) {
            val o = sorted[i]
            out.add(
                IdentityFields.snapshot(
                    IdentityFields.fieldsOf(o), i + 1, o.optLong("saved_at"),
                    o.optLong("restored_from_saved_at", 0L), o.optBoolean("auto_saved", false)
                )
            )
        }
        return out
    }
}
