package com.brick.launcher

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import java.text.Collator
import java.util.Locale

/** One launchable activity (work-profile apps included). */
class AppEntry(
    val label: String,
    val component: ComponentName,
    val user: UserHandle,
    val userSerial: Long,
    /** The name the app itself has (before any rename). */
    val systemLabel: String = label,
) {
    /** Stable id for prefs: package/class#user. */
    val key: String = "${component.flattenToString()}#$userSerial"
    val initials: String = KoreanReading.initials(label)
    val section: Char = KoreanReading.section(label)
    val isWork: Boolean = user != Process.myUserHandle()
}

/** All launchable apps, sorted in Korean index order, kept fresh with package callbacks. */
class AppRepo(
    private val context: Context,
    /** Custom name for an app key (renamed by the user), or null for the system label. */
    private val rename: (String) -> String? = { null },
    private val onChanged: () -> Unit,
) {

    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    var apps: List<AppEntry> = emptyList()
        private set

    private val collator = Collator.getInstance(Locale.KOREAN)
    private val sectionOrder = KoreanReading.INDEX + '#'

    private val callback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String?, user: UserHandle?) = reloadAsync()
        override fun onPackageAdded(packageName: String?, user: UserHandle?) = reloadAsync()
        override fun onPackageChanged(packageName: String?, user: UserHandle?) = reloadAsync()
        override fun onPackagesAvailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reloadAsync()
        override fun onPackagesUnavailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reloadAsync()
    }

    fun start() {
        launcherApps.registerCallback(callback, main)
        reloadAsync()
    }

    fun stop() = runCatching { launcherApps.unregisterCallback(callback) }

    fun reloadAsync() {
        Thread {
            val list = load()
            main.post { apps = list; onChanged() }
        }.start()
    }

    fun byKey(key: String): AppEntry? = apps.firstOrNull { it.key == key }

    private fun load(): List<AppEntry> {
        val out = ArrayList<AppEntry>()
        for (user in userManager.userProfiles) {
            val serial = userManager.getSerialNumberForUser(user)
            val acts = runCatching { launcherApps.getActivityList(null, user) }.getOrNull() ?: continue
            for (a in acts) {
                if (a.componentName.packageName == context.packageName) continue
                val sys = a.label?.toString()?.trim().orEmpty().ifEmpty { a.componentName.packageName }
                val custom = rename("${a.componentName.flattenToString()}#$serial")
                out += AppEntry(custom ?: sys, a.componentName, user, serial, systemLabel = sys)
            }
        }
        // Korean index order: section first (English apps sit under their Korean reading),
        // then by name with the Korean collator.
        return out.sortedWith(
            compareBy<AppEntry> { sectionOrder.indexOf(it.section).let { i -> if (i < 0) 99 else i } }
                .thenComparator { a, b -> collator.compare(a.label, b.label) }
        )
    }

    /** Search: name, 초성 (also of English apps' Korean reading) and cross-script sound. */
    fun search(query: String, hidden: Set<String>): List<AppEntry> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        // Hidden only keeps an app out of the list; a search still finds it.
        val pool = apps
        val starts = pool.filter { it.label.startsWith(q, ignoreCase = true) }
        val contains = pool.filter { it !in starts && it.label.contains(q, ignoreCase = true) }
        val initials = pool.filter { it !in starts && it !in contains && KoreanReading.matchesInitials(it.label, q) }
            .sortedBy { it.initials.indexOf(q) }
        val taken = (starts + contains + initials).toHashSet()
        val sounds = pool.mapNotNull { a ->
            if (a in taken) null else PhoneticSearch.score(a.label, q)?.let { a to it }
        }.sortedBy { it.second }.map { it.first }
        return starts + contains + initials + sounds
    }
}
