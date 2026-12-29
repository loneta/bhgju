package ir.ahramit.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class AhramitCategory(
    val id: String,
    val name: String,
    val color: Int,
    val system: Boolean
)

internal enum class AhramitTaskState { ACTIVE, DONE, TRASH }

internal data class AhramitTask(
    val id: String,
    val title: String,
    val description: String,
    val dueAtMillis: Long,
    val hasTime: Boolean,
    val durationMinutes: Int?,
    val categoryId: String,
    val state: AhramitTaskState,
    val createdAtMillis: Long
)

/** Small local-only repository. All user data stays in app-private SharedPreferences. */
internal class AhramitRepository(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("ahramit_local_v1", Context.MODE_PRIVATE)

    @Synchronized fun categories(): List<AhramitCategory> {
        val raw = prefs.getString(KEY_CATEGORIES, null)
        if (raw.isNullOrBlank()) {
            val defaults = defaultCategories()
            saveCategories(defaults)
            return defaults
        }
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    add(AhramitCategory(
                        id = item.optString("id"),
                        name = item.optString("name"),
                        color = item.optInt("color", 0xFF7C3AED.toInt()),
                        system = item.optBoolean("system", false)
                    ))
                }
            }.ifEmpty { defaultCategories() }
        } catch (_: Exception) { defaultCategories() }
    }

    @Synchronized fun addCategory(name: String, color: Int): AhramitCategory {
        val clean = name.trim().take(32)
        require(clean.isNotEmpty()) { "نام دسته‌بندی را وارد کن" }
        require(categories().none { it.name.equals(clean, ignoreCase = true) }) { "این دسته‌بندی از قبل وجود دارد" }
        val category = AhramitCategory(UUID.randomUUID().toString(), clean, color, false)
        saveCategories(categories() + category)
        return category
    }

    @Synchronized fun tasks(): List<AhramitTask> {
        val raw = prefs.getString(KEY_TASKS, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.optJSONObject(i) ?: continue
                    add(AhramitTask(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        description = o.optString("description"),
                        dueAtMillis = o.optLong("dueAt", 0L),
                        hasTime = o.optBoolean("hasTime", false),
                        durationMinutes = if (o.isNull("duration")) null else o.optInt("duration"),
                        categoryId = o.optString("category", "storage"),
                        state = runCatching { AhramitTaskState.valueOf(o.optString("state", "ACTIVE")) }.getOrDefault(AhramitTaskState.ACTIVE),
                        createdAtMillis = o.optLong("createdAt", System.currentTimeMillis())
                    ))
                }
            }
        } catch (_: Exception) { emptyList() }
    }

    @Synchronized fun saveTask(task: AhramitTask) {
        val all = tasks().toMutableList()
        val index = all.indexOfFirst { it.id == task.id }
        if (index >= 0) all[index] = task else all.add(task)
        saveTasks(all)
    }

    @Synchronized fun updateState(id: String, state: AhramitTaskState) {
        val item = tasks().firstOrNull { it.id == id } ?: return
        saveTask(item.copy(state = state))
    }

    @Synchronized fun deletePermanently(id: String) {
        saveTasks(tasks().filterNot { it.id == id })
    }

    @Synchronized fun profile(): JSONObject = try {
        JSONObject(prefs.getString(KEY_PROFILE, "{}") ?: "{}")
    } catch (_: Exception) { JSONObject() }

    @Synchronized fun saveProfile(profile: JSONObject) { prefs.edit().putString(KEY_PROFILE, profile.toString()).apply() }

    @Synchronized fun setting(key: String, default: String = ""): String = prefs.getString("setting_$key", default) ?: default
    @Synchronized fun setSetting(key: String, value: String) { prefs.edit().putString("setting_$key", value).apply() }

    @Synchronized fun exportJson(): String {
        val root = JSONObject()
        root.put("format", "ahramit-backup-v1")
        root.put("tasks", JSONArray(prefs.getString(KEY_TASKS, "[]")))
        root.put("categories", JSONArray(prefs.getString(KEY_CATEGORIES, categoriesJson(defaultCategories()))))
        root.put("profile", profile())
        root.put("settings", JSONObject().apply {
            prefs.all.filterKeys { it.startsWith("setting_") }.forEach { (key, value) -> put(key.removePrefix("setting_"), value.toString()) }
        })
        return root.toString(2)
    }

    @Synchronized fun importJson(text: String) {
        val root = JSONObject(text)
        require(root.optString("format") == "ahramit-backup-v1") { "فایل پشتیبان اهرمیت معتبر نیست" }
        val tasks = root.optJSONArray("tasks") ?: JSONArray()
        val categories = root.optJSONArray("categories") ?: JSONArray()
        val profile = root.optJSONObject("profile") ?: JSONObject()
        val settings = root.optJSONObject("settings") ?: JSONObject()
        prefs.edit()
            .putString(KEY_TASKS, tasks.toString())
            .putString(KEY_CATEGORIES, categories.toString())
            .putString(KEY_PROFILE, profile.toString())
            .apply()
        val editor = prefs.edit()
        val settingNames = settings.names()
        if (settingNames != null) {
            for (i in 0 until settingNames.length()) {
                val name = settingNames.optString(i)
                editor.putString("setting_$name", settings.optString(name))
            }
        }
        editor.apply()
    }

    private fun saveTasks(tasks: List<AhramitTask>) {
        val array = JSONArray()
        tasks.forEach { task ->
            array.put(JSONObject().apply {
                put("id", task.id); put("title", task.title); put("description", task.description)
                put("dueAt", task.dueAtMillis); put("hasTime", task.hasTime)
                put("duration", task.durationMinutes ?: JSONObject.NULL)
                put("category", task.categoryId); put("state", task.state.name); put("createdAt", task.createdAtMillis)
            })
        }
        prefs.edit().putString(KEY_TASKS, array.toString()).apply()
    }

    private fun saveCategories(categories: List<AhramitCategory>) {
        prefs.edit().putString(KEY_CATEGORIES, categoriesJson(categories)).apply()
    }

    private fun categoriesJson(categories: List<AhramitCategory>): String {
        val array = JSONArray()
        categories.forEach { item -> array.put(JSONObject().apply {
            put("id", item.id); put("name", item.name); put("color", item.color); put("system", item.system)
        }) }
        return array.toString()
    }

    private fun defaultCategories() = listOf(
        AhramitCategory("storage", "انبار شهر", 0xFF7C3AED.toInt(), true),
        AhramitCategory("gate", "دروازه‌ی شهر", 0xFF0EA5E9.toInt(), true),
        AhramitCategory("done", "انجام‌شده‌ها", 0xFF34D399.toInt(), true),
        AhramitCategory("trash", "سطل زباله", 0xFF64748B.toInt(), true)
    )

    private companion object {
        const val KEY_TASKS = "tasks_json"
        const val KEY_CATEGORIES = "categories_json"
        const val KEY_PROFILE = "profile_json"
    }
}
