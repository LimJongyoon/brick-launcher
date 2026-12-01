package com.brick.launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** One line of the top-left agenda: a dim prefix (time / box) and the text. */
data class AgendaLine(val prefix: String, val text: String, val late: Boolean = false)

data class Agenda(
    val events: List<AgendaLine>?,   // null = calendar off
    val tasks: List<AgendaLine>?,    // null = Todoist not connected
    val taskError: String? = null,
) {
    fun toJson(): String = JSONObject().apply {
        events?.let { put("events", lines(it)) }
        tasks?.let { put("tasks", lines(it)) }
        taskError?.let { put("taskError", it) }
    }.toString()

    private fun lines(l: List<AgendaLine>) = JSONArray().apply {
        l.forEach { put(JSONObject().put("p", it.prefix).put("t", it.text).put("l", it.late)) }
    }

    companion object {
        fun fromJson(s: String): Agenda? = runCatching {
            val o = JSONObject(s)
            fun read(k: String) = o.optJSONArray(k)?.let { a ->
                List(a.length()) { val j = a.getJSONObject(it); AgendaLine(j.getString("p"), j.getString("t"), j.optBoolean("l")) }
            }
            Agenda(read("events"), read("tasks"), o.optString("taskError").ifEmpty { null })
        }.getOrNull()
    }
}

/**
 * Reads today's agenda: events from the phone's calendars (Google Calendar syncs into them, so
 * no Google API key is needed) and today/overdue tasks from Todoist's API with the user's token.
 */
object AgendaSource {

    fun load(context: Context, prefs: Prefs, maxEvents: Int, maxTasks: Int): Agenda {
        val events = if (prefs.calendarOn && hasCalendar(context)) events(context, maxEvents) else null
        val token = prefs.todoistToken
        var tasks: List<AgendaLine>? = null
        var err: String? = null
        if (token.isNotEmpty()) {
            val r = runCatching { todoist(token, maxTasks) }
            tasks = r.getOrNull() ?: emptyList()
            err = r.exceptionOrNull()?.let { "Todoist 연결 확인 (${it.message?.take(24) ?: "오류"})" }
        }
        return Agenda(events, tasks, err)
    }

    fun hasCalendar(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun events(context: Context, max: Int): List<AgendaLine> {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        val todayStart = cal.timeInMillis
        val tomorrowStart = todayStart + 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(todayStart.toString()).appendPath((todayStart + 7 * 86_400_000L).toString()).build()
        val proj = arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY,
        )
        val out = ArrayList<Pair<Long, AgendaLine>>()
        val hm = SimpleDateFormat("HH:mm", Locale.KOREA)
        val md = SimpleDateFormat("M/d", Locale.KOREA)
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        runCatching {
            context.contentResolver.query(uri, proj, "${CalendarContract.Instances.VISIBLE}=1", null,
                "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val title = c.getString(0)?.trim().orEmpty().ifEmpty { "(제목 없음)" }
                    var begin = c.getLong(1); var end = c.getLong(2)
                    val allDay = c.getInt(3) == 1
                    if (allDay) {
                        // all-day instances are in UTC midnights: move them to local midnights
                        utc.timeInMillis = begin
                        val l = Calendar.getInstance().apply { clear(); set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH)) }
                        val days = (end - begin) / 86_400_000L
                        begin = l.timeInMillis; end = begin + days * 86_400_000L
                    }
                    if (end <= now) continue
                    val prefix = when {
                        begin < tomorrowStart && allDay -> "종일"
                        begin <= now && !allDay -> "지금"
                        begin < tomorrowStart -> hm.format(begin)
                        begin < tomorrowStart + 86_400_000L -> "내일"
                        else -> md.format(begin)
                    }
                    out += begin to AgendaLine(prefix, title)
                }
            }
        }
        // Today first; when today is empty, show what comes next.
        val today = out.filter { it.first < tomorrowStart }.map { it.second }
        return (if (today.isNotEmpty()) today else out.map { it.second }).take(max)
    }

    /**
     * Every open task in the Todoist Inbox (관리함), in the order shown in Todoist; subtasks
     * are left out to keep the widget short. Overdue ones get a "!".
     */
    private fun todoist(token: String, max: Int): List<AgendaLine> {
        fun results(json: String): JSONArray =
            if (json.trimStart().startsWith("[")) JSONArray(json) else JSONObject(json).optJSONArray("results") ?: JSONArray()
        val projects = results(get("https://api.todoist.com/api/v1/projects?limit=200", token)
            ?: get("https://api.todoist.com/rest/v2/projects", token) ?: error("HTTP"))
        val inbox = (0 until projects.length()).map { projects.getJSONObject(it) }
            .firstOrNull { it.optBoolean("inbox_project") || it.optBoolean("is_inbox_project") }
            ?.optString("id") ?: error("관리함 없음")
        val arr = results(get("https://api.todoist.com/api/v1/tasks?project_id=$inbox&limit=200", token)
            ?: get("https://api.todoist.com/rest/v2/tasks?project_id=$inbox", token) ?: error("HTTP"))
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(System.currentTimeMillis())
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.isNull("parent_id") || it.optString("parent_id").isEmpty() }
            .filter { !it.optBoolean("checked") && !it.optBoolean("is_completed") }
            .sortedBy { it.optInt("child_order", it.optInt("order", 0)) }
            .take(max)
            .map { t ->
                val due = t.optJSONObject("due")
                val date = due?.optString("date").orEmpty().take(10)
                val late = date.isNotEmpty() && date < today
                val prefix = when {
                    date.isEmpty() -> "□"
                    date == today -> "오늘"
                    else -> date.substring(5).replace("-", "/").trimStart('0')
                }
                AgendaLine(prefix, t.optString("content").trim(), late)
            }
    }

    /** Body on 2xx, null on 404/410 (try the other API), throws on anything else. */
    private fun get(url: String, token: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("Authorization", "Bearer $token")
            val code = c.responseCode
            if (code == 404 || code == 410) return null
            if (code == 401 || code == 403) error("토큰")
            if (code !in 200..299) {
                val body = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                android.util.Log.w("BrickAgenda", "HTTP $code $url $body")
                error("HTTP $code " + url.substringAfter("/api/").substringBefore("?").take(16))
            }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
