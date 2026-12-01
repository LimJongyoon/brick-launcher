package com.brick.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Everything the launcher remembers. Apps are stored by [AppEntry.key]. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("brick", Context.MODE_PRIVATE)

    var skin: Skin
        get() = Skin.byId(sp.getString("skin", null))
        set(v) = sp.edit().putString("skin", v.id).apply()

    /** Home apps, in order. The cover screen shows the first [coverCount], the inner screen [innerCount]. */
    var favorites: List<String>
        get() = sp.getString("favorites", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = sp.edit().putString("favorites", v.joinToString("\n")).apply()

    var hidden: Set<String>
        get() = sp.getString("hidden", "")!!.split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = sp.edit().putString("hidden", v.joinToString("\n")).apply()

    var coverCount: Int
        get() = sp.getInt("coverCount2", 10)
        set(v) = sp.edit().putInt("coverCount2", v).apply()

    var innerCount: Int
        get() = sp.getInt("innerCount", 20)
        set(v) = sp.edit().putInt("innerCount", v).apply()

    /** Index into [TEXT_SCALES]: 0 = 아주 작게 … 3 = 크게. */
    var textSize: Int
        get() = sp.getInt("textLevel", 3 + (sp.getInt("textSize", 1) - 1))
        set(v) = sp.edit().putInt("textLevel", v).apply()

    companion object {
        val TEXT_SCALES = floatArrayOf(0.66f, 0.76f, 0.86f, 1f)
        val TEXT_LABELS = arrayOf("아주 작게", "작게", "중간", "크게")
    }

    var hideStatusBar: Boolean
        get() = sp.getBoolean("hideStatusBar", true)
        set(v) = sp.edit().putBoolean("hideStatusBar", v).apply()

    /** Brick's bar over One UI's status bar: everywhere (true) or only on home (false). */
    var barAll: Boolean
        get() = sp.getBoolean("barAll", false)
        set(v) = sp.edit().putBoolean("barAll", v).apply()

    /** Faint LCD pixel grid / CRT scanlines over the flat background. */
    var texture: Boolean
        get() = sp.getBoolean("texture", true)
        set(v) = sp.edit().putBoolean("texture", v).apply()

    // ── folders: favorites hold "folder:<id>" entries ──

    var folders: Map<String, Folder>
        get() {
            val out = LinkedHashMap<String, Folder>()
            runCatching {
                val o = JSONObject(sp.getString("folders", "{}")!!)
                for (id in o.keys()) {
                    val f = o.getJSONObject(id)
                    val arr = f.optJSONArray("apps") ?: JSONArray()
                    out[id] = Folder(id, f.optString("name", "폴더"), List(arr.length()) { arr.getString(it) })
                }
            }
            return out
        }
        set(v) {
            val o = JSONObject()
            for ((id, f) in v) o.put(id, JSONObject().put("name", f.name).put("apps", JSONArray(f.apps)))
            sp.edit().putString("folders", o.toString()).apply()
        }

    // ── agenda widget ──

    var widgetOn: Boolean
        get() = sp.getBoolean("widgetOn", true)
        set(v) = sp.edit().putBoolean("widgetOn", v).apply()

    var calendarOn: Boolean
        get() = sp.getBoolean("calendarOn", false)
        set(v) = sp.edit().putBoolean("calendarOn", v).apply()

    /** Personal API token from Todoist (Settings → Integrations → Developer). Stays on the phone. */
    var todoistToken: String
        get() = sp.getString("todoistToken", "")!!
        set(v) = sp.edit().putString("todoistToken", v.trim()).apply()

    var agendaCache: String
        get() = sp.getString("agendaCache", "")!!
        set(v) = sp.edit().putString("agendaCache", v).apply()

    /** Re-apply the matching home/lock wallpaper whenever the theme changes. */
    var wallpaperSync: Boolean
        get() = sp.getBoolean("wallpaperSync", true)
        set(v) = sp.edit().putBoolean("wallpaperSync", v).apply()

    /** Skin+texture the wallpaper was last made for, so it is re-made only when that changes. */
    var wallpaperSig: String
        get() = sp.getString("wallpaperSig", "")!!
        set(v) = sp.edit().putString("wallpaperSig", v).apply()

    /** App key → custom name. */
    var renames: Map<String, String>
        get() = runCatching {
            val o = JSONObject(sp.getString("renames", "{}")!!)
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit().putString("renames", JSONObject(v).toString()).apply()

    /** 0 brightness+bold (default), 1 brightness, 2 bold+glow, 3 blinking cursor. */
    var unreadStyle: Int
        get() = sp.getInt("unreadStyle4", 0)
        set(v) = sp.edit().putInt("unreadStyle4", v).apply()

    var searchSeeded: Boolean
        get() = sp.getBoolean("searchSeeded", false)
        set(v) = sp.edit().putBoolean("searchSeeded", v).apply()
}

data class Folder(val id: String, val name: String, val apps: List<String>) {
    val key get() = "folder:$id"
}
