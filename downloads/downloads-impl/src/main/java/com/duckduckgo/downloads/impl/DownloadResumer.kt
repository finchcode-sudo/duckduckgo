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

import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.duckduckgo.browsermode.api.BrowserMode
import com.duckduckgo.downloads.api.DownloadsRepository
import com.duckduckgo.downloads.api.FileDownloader.PendingFileDownload
import com.duckduckgo.downloads.api.model.DownloadItem
import com.duckduckgo.downloads.store.DownloadStatus
import java.io.File
import javax.inject.Inject

/** Stops downloads while keeping what was already saved, and continues them later. */
class DownloadResumer @Inject constructor(
    private val downloadsRepository: DownloadsRepository,
    private val urlFileDownloadCallManager: UrlFileDownloadCallManager,
    private val resumeStore: DownloadResumeStore,
    private val workManager: WorkManager,
) {

    suspend fun stop(item: DownloadItem) {
        // the downloader checks this mark when its connection is closed, so the partial file isn't deleted
        urlFileDownloadCallManager.markStopped(item.downloadId)
        downloadsRepository.update(item.downloadId, DownloadStatus.STOPPED, 0)
    }

    /** Returns false when the download can't be continued. */
    suspend fun resume(item: DownloadItem): Boolean {
        val info = resumeStore.get(item.downloadId) ?: return false
        if (!File(item.filePath).exists()) return false
        val pending = PendingFileDownload(
            url = info.url,
            mimeType = info.mimeType,
            subfolder = info.subfolder,
            directory = File(info.directory),
            fileName = info.fileName,
            browserMode = runCatching { BrowserMode.valueOf(info.browserMode) }.getOrDefault(BrowserMode.REGULAR),
        )
        downloadsRepository.update(item.downloadId, DownloadStatus.STARTED, 0)
        OneTimeWorkRequestBuilder<FileDownloadWorker>()
            .setInputData(pending.toResumeInputData(item.downloadId))
            .build()
            .let { workManager.enqueue(it) }
        return true
    }

    /** Downloads still marked as running after the app was closed are shown as stopped. */
    suspend fun markInterruptedAsStopped(items: List<DownloadItem>) {
        items
            .filter { it.downloadStatus == DownloadStatus.STARTED && !urlFileDownloadCallManager.isActive(it.downloadId) }
            .forEach {
                urlFileDownloadCallManager.markStopped(it.downloadId)
                downloadsRepository.update(it.downloadId, DownloadStatus.STOPPED, 0)
            }
    }
}
