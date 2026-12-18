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

import kotlinx.coroutines.flow.MutableStateFlow

/** Bytes written so far for downloads in this process, so the list can show a progress bar. */
object DownloadProgressStore {

    class Progress(val bytes: Long, val total: Long)

    val progress = MutableStateFlow<Map<Long, Progress>>(emptyMap())

    fun update(downloadId: Long, bytes: Long, total: Long?) {
        progress.value = progress.value + (downloadId to Progress(bytes, total ?: 0L))
    }
}
