package dev.openstream.app.update

import android.content.Context
import android.os.Build
import dev.openstream.app.SettingsActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Asks GitHub for the newest release at most once a day. Sends nothing about the user or phone. */
object UpdateCheck {
    const val RELEASE_PAGE = "https://github.com/YashasVM/OpenStream/releases/latest"
    private const val LATEST = "https://api.github.com/repos/YashasVM/OpenStream/releases/latest"
    private const val KEY_LAST = "update_last_check"
    private const val KEY_LATEST = "update_latest"
    private const val DAY_MS = 86_400_000L

    /** The newest known release, if it is newer than this app and checks are on. */
    fun available(context: Context): String? {
        val prefs = prefs(context)
        if (fromStore(context) || !prefs.getBoolean(SettingsActivity.KEY_UPDATE_CHECK, true)) return null
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: return null
        return prefs.getString(KEY_LATEST, null)?.takeIf { isNewer(it, installed) }
    }

    /** [onFound] runs on a background thread, and only when a check finds a newer release. */
    fun checkIfDue(context: Context, onFound: (String) -> Unit) {
        val app = context.applicationContext
        val prefs = prefs(app)
        if (fromStore(app) || !prefs.getBoolean(SettingsActivity.KEY_UPDATE_CHECK, true)) return
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST, 0) in 0 until DAY_MS) return
        Thread({
            // Offline, for example on a hotspot without internet. Try again next time.
            val tag = runCatching { fetch() }.getOrNull() ?: return@Thread
            prefs.edit().putLong(KEY_LAST, now).putString(KEY_LATEST, tag).apply()
            available(app)?.let(onFound)
        }, "OpenStreamUpdateCheck").apply { isDaemon = true; start() }
    }

    /** Stores update the app themselves, with their own signature. */
    fun fromStore(context: Context): Boolean {
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        }.getOrNull()
        return installer == "com.android.vending" || installer?.startsWith("org.fdroid.") == true
    }

    private fun fetch(): String? {
        val connection = URL(LATEST).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            // Android's default names the phone model.
            connection.setRequestProperty("User-Agent", "OpenStream")
            if (connection.responseCode != 200) return null
            val tag = JSONObject(connection.inputStream.bufferedReader().readText()).optString("tag_name")
            return tag.takeIf { parse(it) != null }
        } finally {
            connection.disconnect()
        }
    }

    internal fun isNewer(latest: String, installed: String): Boolean {
        val a = parse(latest) ?: return false
        val b = parse(installed) ?: return false
        for (i in 0 until 3) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }

    private fun parse(version: String): List<Int>? =
        Regex("v?(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})(-dev)?").matchEntire(version)
            ?.groupValues?.subList(1, 4)?.map(String::toInt)

    private fun prefs(context: Context) =
        context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
}
