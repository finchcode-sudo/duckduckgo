/*
 * Copyright (c) 2026 DuckDuckGo
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.duckduckgo.app.backup

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.duckduckgo.app.browser.omnibar.SearchEngine
import com.duckduckgo.app.browser.omnibar.SearchEnginePreference
import com.duckduckgo.downloads.api.DownloadPreferences
import com.duckduckgo.savedsites.api.service.ExportSavedSitesResult
import com.duckduckgo.savedsites.api.service.ImportSavedSitesResult
import com.duckduckgo.savedsites.api.service.SavedSitesExporter
import com.duckduckgo.savedsites.api.service.SavedSitesImporter
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

/** Backs up bookmarks and a few settings into one zip file, and restores them. Passwords and tabs are not included. */
class BackupManager @Inject constructor(
    private val context: Context,
    private val exporter: SavedSitesExporter,
    private val importer: SavedSitesImporter,
    private val searchEnginePreference: SearchEnginePreference,
) {

    private val webDavPrefs by lazy { context.getSharedPreferences(WEBDAV_FILE, Context.MODE_PRIVATE) }

    suspend fun writeBackup(output: OutputStream): Boolean {
        val bookmarksFile = File(context.cacheDir, "backup-bookmarks.html")
        try {
            val result = exporter.export(Uri.fromFile(bookmarksFile))
            if (result is ExportSavedSitesResult.Error) return false
            ZipOutputStream(output).use { zip ->
                if (result is ExportSavedSitesResult.Success && bookmarksFile.length() > 0) {
                    zip.putNextEntry(ZipEntry(BOOKMARKS_ENTRY))
                    bookmarksFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry(SETTINGS_ENTRY))
                zip.write(settingsJson().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            return true
        } finally {
            bookmarksFile.delete()
        }
    }

    /** Bookmarks are added to the existing ones. Settings are replaced. */
    suspend fun readBackup(input: InputStream): Boolean {
        val bookmarksFile = File(context.cacheDir, "restore-bookmarks.html")
        var hasBookmarks = false
        var settings: String? = null
        try {
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    when (entry.name) {
                        BOOKMARKS_ENTRY -> {
                            bookmarksFile.outputStream().use { zip.copyTo(it) }
                            hasBookmarks = true
                        }
                        SETTINGS_ENTRY -> settings = zip.readBytes().toString(Charsets.UTF_8)
                    }
                    entry = zip.nextEntry
                }
            }
            if (!hasBookmarks && settings == null) return false
            if (hasBookmarks && importer.import(Uri.fromFile(bookmarksFile)) is ImportSavedSitesResult.Error) return false
            settings?.let { applySettings(it) }
            return true
        } finally {
            bookmarksFile.delete()
        }
    }

    private fun settingsJson(): String = JSONObject()
        .put("searchEngine", searchEnginePreference.searchEngine.name)
        .put("downloadFolder", DownloadPreferences.folder(context))
        .put("skipDownloadConfirmation", DownloadPreferences.skipConfirmation(context))
        .toString()

    private fun applySettings(json: String) {
        val settings = runCatching { JSONObject(json) }.getOrNull() ?: return
        SearchEngine.entries.firstOrNull { it.name == settings.optString("searchEngine") }?.let { searchEnginePreference.searchEngine = it }
        if (settings.has("downloadFolder")) DownloadPreferences.setFolder(context, settings.optString("downloadFolder"))
        if (settings.has("skipDownloadConfirmation")) {
            DownloadPreferences.setSkipConfirmation(context, settings.optBoolean("skipDownloadConfirmation", false))
        }
    }

    // WebDAV

    class WebDavConfig(val url: String, val user: String, val password: String)

    fun webDavConfig(): WebDavConfig = WebDavConfig(
        url = webDavPrefs.getString(KEY_URL, "").orEmpty(),
        user = webDavPrefs.getString(KEY_USER, "").orEmpty(),
        password = webDavPrefs.getString(KEY_PASSWORD, "").orEmpty(),
    )

    fun saveWebDavConfig(config: WebDavConfig) {
        webDavPrefs.edit()
            .putString(KEY_URL, config.url.trim())
            .putString(KEY_USER, config.user.trim())
            .putString(KEY_PASSWORD, config.password)
            .apply()
    }

    fun isWebDavConfigured(): Boolean = webDavConfig().url.startsWith("https://") || webDavConfig().url.startsWith("http://")

    fun webDavUpload(data: ByteArray): Boolean = webDavRequest("PUT") { connection ->
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(data.size)
        connection.outputStream.use { it.write(data) }
        connection.responseCode in HTTP_SUCCESS
    } ?: false

    fun webDavDownload(): ByteArray? = webDavRequest("GET") { connection ->
        if (connection.responseCode == HttpURLConnection.HTTP_OK) connection.inputStream.use { it.readBytes() } else null
    }

    private fun <T> webDavRequest(
        method: String,
        action: (HttpURLConnection) -> T,
    ): T? {
        val config = webDavConfig()
        if (!isWebDavConfigured()) return null
        val connection = runCatching { URL(config.url.trimEnd('/') + "/" + REMOTE_FILE_NAME).openConnection() as HttpURLConnection }.getOrNull()
            ?: return null
        return try {
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (config.user.isNotEmpty()) {
                val credentials = Base64.encodeToString("${config.user}:${config.password}".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                connection.setRequestProperty("Authorization", "Basic $credentials")
            }
            action(connection)
        } catch (e: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val BOOKMARKS_ENTRY = "bookmarks.html"
        const val SETTINGS_ENTRY = "settings.json"
        const val REMOTE_FILE_NAME = "duckduckgo-backup.zip"
        const val WEBDAV_FILE = "com.duckduckgo.app.backup.webdav"
        const val KEY_URL = "url"
        const val KEY_USER = "user"
        const val KEY_PASSWORD = "password"
        const val TIMEOUT_MS = 30_000
        val HTTP_SUCCESS = 200..299
    }
}
