package dev.openstream.app.count

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.app.R
import dev.openstream.app.SettingsActivity
import dev.openstream.app.deck.DeckStyle
import dev.openstream.app.deck.dp
import dev.openstream.app.deck.dress
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Adds 1 to a public count on days the phone streams, if the user agreed. Sends no ID: the
 * phone itself remembers when it was last counted. See usage-counter/ in the repository.
 */
object UserCount {
    const val PAGE = "https://openstream-count.yash0.in/"
    private const val KEY_HAS_STREAMED = "count_has_streamed"
    private const val KEY_LAST_DAY = "count_last_day"
    private val sending = AtomicBoolean()

    /** Asks once, and only after an earlier stream showed that the app is useful. */
    fun askIfReady(activity: Activity) {
        val prefs = prefs(activity)
        if (!prefs.getBoolean(KEY_HAS_STREAMED, false) || prefs.contains(SettingsActivity.KEY_COUNT_ME)) return
        val answer = { yes: Boolean -> prefs.edit().putBoolean(SettingsActivity.KEY_COUNT_ME, yes).apply() }
        val dialog = AlertDialog.Builder(activity)
            .setView(question(activity))
            .setPositiveButton("Count me in") { _, _ -> answer(true) }
            .setNegativeButton("No thanks") { _, _ -> answer(false) }
            .setNeutralButton("What is sent?", null)
            .setOnCancelListener { answer(false) }
            .show()
        dialog.dress()
        // Reading the details is not an answer, so the question stays open.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { openPage(activity) }
    }

    private fun question(activity: Activity) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(20), dp(24), dp(4))
        fun line(value: String, size: Float, weight: Int, colour: Int, gap: Int = 0) = TextView(context).also {
            it.text = value
            it.textSize = size
            it.typeface = DeckStyle.face(context, weight)
            it.setTextColor(context.getColor(colour))
            it.setPadding(0, dp(gap), 0, 0)
            addView(it)
        }
        line("+1", 64f, 600, R.color.deck_orange).apply {
            letterSpacing = -0.04f
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        line("Can I count you in?", 22f, 600, R.color.deck_ink, 12).isAccessibilityHeading = true
        line(
            "OpenStream is free, and I can't see how many people use it. Say yes to add 1 to a public count on " +
                "days you stream.",
            16f, 400, R.color.deck_ink, 8,
        )
        line(
            "Sends the app version. No ID, and nothing about you, your video or your phone. You can change this " +
                "in Settings.",
            14f, 400, R.color.deck_ink_soft, 12,
        )
    }

    fun openPage(activity: Activity) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGE))) }
    }

    /** Call when a stream goes live. Does nothing unless the user said yes. */
    fun streamStarted(context: Context) {
        val app = context.applicationContext
        val prefs = prefs(app)
        if (!prefs.getBoolean(KEY_HAS_STREAMED, false)) prefs.edit().putBoolean(KEY_HAS_STREAMED, true).apply()
        if (!prefs.getBoolean(SettingsActivity.KEY_COUNT_ME, false)) return
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: return
        if (version.endsWith("-dev")) return
        val today = LocalDate.now(ZoneOffset.UTC)
        val last = prefs.getString(KEY_LAST_DAY, null)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val message = message(last, today, version) ?: return
        if (!sending.compareAndSet(false, true)) return
        Thread({
            try {
                // Offline, for example on a hotspot without internet. Try again with the next stream.
                if (runCatching { send(message) }.getOrDefault(false)) {
                    prefs.edit().putString(KEY_LAST_DAY, today.toString()).apply()
                }
            } finally {
                sending.set(false)
            }
        }, "OpenStreamUserCount").apply { isDaemon = true; start() }
    }

    /** The whole message, or null when this phone was already counted today. */
    internal fun message(last: LocalDate?, today: LocalDate, version: String): String? {
        if (last == today) return null
        val first = JSONArray().put("day")
        if (last == null || monday(last) != monday(today)) first.put("week")
        if (last == null || last.withDayOfMonth(1) != today.withDayOfMonth(1)) first.put("month")
        if (last == null) first.put("ever")
        return JSONObject().put("app", "android").put("version", version).put("os", "android")
            .put("first", first).toString()
    }

    private fun monday(day: LocalDate) = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    private fun send(message: String): Boolean {
        val body = message.toByteArray()
        val connection = URL(PAGE + "v1/count").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            // Android's default names the phone model.
            connection.setRequestProperty("User-Agent", "OpenStream")
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            return connection.responseCode == 204
        } finally {
            connection.disconnect()
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
}
