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

package com.duckduckgo.downloads.api

import android.content.Context
import android.os.Environment

/** User settings for downloads. Files can only be saved in the public Download folder or one of its subfolders. */
object DownloadPreferences {
    private const val FILE_NAME = "com.duckduckgo.downloads.user_preferences"
    private const val KEY_FOLDER = "folder"
    private const val KEY_SKIP_CONFIRMATION = "skip_confirmation"
    private val INVALID_CHARS = Regex("""[\\:*?"<>|\p{Cntrl}]""")

    /** Folder below Download chosen by the user, empty when Download itself is used. */
    fun folder(context: Context): String = prefs(context).getString(KEY_FOLDER, null).orEmpty()

    fun setFolder(context: Context, folder: String) {
        prefs(context).edit().putString(KEY_FOLDER, sanitize(folder)).apply()
    }

    /** Path relative to the external storage root, e.g. "Download/DuckDuckGo". */
    fun subfolder(context: Context): String {
        val folder = folder(context)
        return if (folder.isEmpty()) Environment.DIRECTORY_DOWNLOADS else "${Environment.DIRECTORY_DOWNLOADS}/$folder"
    }

    fun skipConfirmation(context: Context): Boolean = prefs(context).getBoolean(KEY_SKIP_CONFIRMATION, false)

    fun setSkipConfirmation(context: Context, skip: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_CONFIRMATION, skip).apply()
    }

    private fun sanitize(folder: String): String =
        folder.split('/')
            .map { it.replace(INVALID_CHARS, "").trim().trimEnd('.') }
            .filter { it.isNotEmpty() }
            .joinToString("/")

    private fun prefs(context: Context) = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
}
