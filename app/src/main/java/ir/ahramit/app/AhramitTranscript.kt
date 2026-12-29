package ir.ahramit.app

import org.json.JSONArray
import org.json.JSONObject

/** Converts TinyASR event JSON into stable and replaceable text fragments. */
internal object AhramitTranscript {
    data class Update(val committed: String, val partial: String)

    fun apply(json: String?, currentCommitted: String, currentPartial: String): Update {
        if (json.isNullOrBlank() || json == "[]") return Update(currentCommitted, currentPartial)
        val events = JSONArray(json)
        var committed = currentCommitted
        var partial = currentPartial
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            when (event.optString("type")) {
                "commit" -> {
                    val text = join(event.optJSONArray("words"))
                    if (text.isNotBlank()) {
                        committed = if (committed.isBlank()) text else "$committed $text"
                        partial = ""
                    }
                }
                "partial" -> {
                    val open = join(event.optJSONArray("open"))
                    val tail = join(event.optJSONArray("tail"))
                    partial = when {
                        open.isBlank() -> tail
                        tail.isBlank() -> open
                        event.optJSONArray("tail")?.optJSONObject(0)?.optBoolean("join", false) == true -> open + tail
                        else -> "$open $tail"
                    }
                }
            }
        }
        return Update(committed, partial)
    }

    private fun join(words: JSONArray?): String {
        if (words == null) return ""
        val result = StringBuilder()
        for (index in 0 until words.length()) {
            val word: JSONObject = words.optJSONObject(index) ?: continue
            val text = word.optString("text", "")
            if (text.isBlank()) continue
            if (result.isNotEmpty() && !word.optBoolean("join", false)) result.append(' ')
            result.append(text)
        }
        return result.toString()
    }
}
