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

package com.duckduckgo.downloads.impl

import android.content.Context
import org.json.JSONObject
import javax.inject.Inject

/** What is needed to continue a download that was stopped. */
data class ResumeInfo(
    val url: String,
    val mimeType: String?,
    val subfolder: String,
    val directory: String,
    val browserMode: String,
    val fileName: String,
    val validator: String?,
    val length: Long?,
    val resumable: Boolean,
)

class DownloadResumeStore @Inject constructor(context: Context) {

    private val prefs = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun put(
        downloadId: Long,
        info: ResumeInfo,
    ) {
        val json = JSONObject()
            .put("url", info.url)
            .put("mimeType", info.mimeType)
            .put("subfolder", info.subfolder)
            .put("directory", info.directory)
            .put("browserMode", info.browserMode)
            .put("fileName", info.fileName)
            .put("validator", info.validator)
            .put("length", info.length ?: -1L)
            .put("resumable", info.resumable)
        prefs.edit().putString(downloadId.toString(), json.toString()).apply()
    }

    fun get(downloadId: Long): ResumeInfo? {
        val text = prefs.getString(downloadId.toString(), null) ?: return null
        return runCatching {
            val json = JSONObject(text)
            ResumeInfo(
                url = json.getString("url"),
                mimeType = json.optString("mimeType").takeIf { it.isNotEmpty() && it != "null" },
                subfolder = json.getString("subfolder"),
                directory = json.getString("directory"),
                browserMode = json.getString("browserMode"),
                fileName = json.getString("fileName"),
                validator = json.optString("validator").takeIf { it.isNotEmpty() && it != "null" },
                length = json.optLong("length", -1L).takeIf { it > 0 },
                resumable = json.optBoolean("resumable", true),
            )
        }.getOrNull()
    }

    fun remove(downloadId: Long) {
        prefs.edit().remove(downloadId.toString()).apply()
    }

    private companion object {
        const val FILE_NAME = "com.duckduckgo.downloads.resume_info"
    }
}
