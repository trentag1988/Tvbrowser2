package com.example.tvbrowser

import android.content.Context
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Blocks requests to ad and tracker domains listed in a hosts file. */
class AdBlocker(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("adblock", Context.MODE_PRIVATE)
    private val listFile = File(app.filesDir, "hosts.txt")

    // Used until the first download succeeds.
    private val fallback = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "adnxs.com", "taboola.com", "outbrain.com",
        "amazon-adsystem.com", "criteo.com", "scorecardresearch.com"
    )

    @Volatile private var domains: Set<String> = fallback
    @Volatile private var updating = false

    @Volatile var enabled = prefs.getBoolean("enabled", true)
        private set

    val size get() = domains.size

    fun toggle() {
        enabled = !enabled
        prefs.edit().putBoolean("enabled", enabled).apply()
    }

    /** Loads the saved list, then refreshes it if it is over a week old. */
    fun start() {
        thread {
            if (listFile.exists()) {
                try {
                    val saved = listFile.useLines { parse(it) }
                    if (saved.isNotEmpty()) domains = saved
                } catch (e: Exception) {
                    Log.w(TAG, "Could not read saved list", e)
                }
            }
            val age = System.currentTimeMillis() - listFile.lastModified()
            if (!listFile.exists() || age > WEEK_MS) update {}
        }
    }

    /** Downloads a new list. [done] runs on a background thread. */
    @Synchronized
    fun update(done: (Boolean) -> Unit) {
        if (updating) return
        updating = true
        thread {
            val temp = File(app.filesDir, "hosts.tmp")
            var ok = false
            try {
                val connection = URL(LIST_URL).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                try {
                    check(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
                    connection.inputStream.use { input ->
                        temp.outputStream().use { input.copyTo(it) }
                    }
                } finally {
                    connection.disconnect()
                }
                val fresh = temp.useLines { parse(it) }
                // Reject error pages and truncated downloads.
                check(fresh.size > 1000) { "List too small: ${fresh.size}" }
                check(temp.renameTo(listFile)) { "Could not save list" }
                domains = fresh
                ok = true
            } catch (e: Exception) {
                Log.w(TAG, "Update failed", e)
            } finally {
                temp.delete()
                updating = false
            }
            done(ok)
        }
    }

    /** Returns an empty response for a blocked request, or null to allow it. */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (!enabled || request.isForMainFrame) return null
        var host = request.url.host?.lowercase() ?: return null
        val list = domains
        // Check the host and each parent domain.
        while (host.contains('.')) {
            if (host in list) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            host = host.substringAfter('.')
        }
        return null
    }

    // Accepts "0.0.0.0 domain" lines and ignores comments.
    private fun parse(lines: Sequence<String>): Set<String> =
        lines.mapNotNull { line ->
            val parts = line.substringBefore('#').trim().split(SPACES)
            val host = parts.getOrNull(1)?.lowercase()
            if (parts[0] == "0.0.0.0" && host != null && host != "0.0.0.0" && '.' in host) host else null
        }.toHashSet()

    private companion object {
        const val TAG = "AdBlocker"
        const val LIST_URL = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
        val SPACES = Regex("\\s+")
    }
}
