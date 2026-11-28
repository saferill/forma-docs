package com.formadocs.app.background

import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Manual GitHub Releases update checker. Never runs automatically in the background — only invoked
 * when the user explicitly taps "Check for updates" in Settings.
 */
object UpdateChecker {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/saferill/forma-docs/releases/latest"
    private const val RELEASES_FALLBACK_URL =
        "https://github.com/saferill/forma-docs/releases/latest"

    sealed class Result {
        class UpToDate(val currentVersion: String) : Result()

        class UpdateAvailable(
            val latestVersion: String,
            val releaseUrl: String,
            val changelog: String,
        ) : Result()

        object Error : Result()
    }

    fun check(currentVersion: String, onResult: (Result) -> Unit) {
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
                val result = checkSync(currentVersion)
                mainHandler.post { onResult(result) }
            }
            .start()
    }

    private fun checkSync(currentVersion: String): Result {
        var connection: HttpURLConnection? = null
        return try {
            connection =
                (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "FormaDocs-Android/$currentVersion")
                }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return Result.Error
            }

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty()) return Result.Error

            val releaseUrl = json.optString("html_url", RELEASES_FALLBACK_URL)
            val notes = json.optString("body", "").trim()

            if (isNewer(tag, currentVersion)) {
                Result.UpdateAvailable(tag, releaseUrl, notes)
            } else {
                Result.UpToDate(currentVersion)
            }
        } catch (_: Exception) {
            Result.Error
        } finally {
            connection?.disconnect()
        }
    }

    internal fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseParts(remoteTag)
        val currentParts = parseParts(currentVersion)
        val len = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until len) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseParts(version: String): List<Int> =
        version
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .split(".")
            .mapNotNull { it.toIntOrNull() }
}
