/*
 * Copyright (c) 2022 DuckDuckGo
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

import androidx.annotation.WorkerThread
import com.duckduckgo.common.utils.formatters.time.DatabaseDateFormatter
import com.duckduckgo.downloads.api.DownloadFailReason.ConnectionRefused
import com.duckduckgo.downloads.api.DownloadFailReason.Other
import com.duckduckgo.downloads.api.FileDownloader
import com.duckduckgo.downloads.api.model.DownloadItem
import com.duckduckgo.downloads.impl.feature.FileDownloadFeature
import com.duckduckgo.downloads.store.DownloadStatus.STARTED
import logcat.asLog
import logcat.logcat
import okhttp3.ResponseBody
import okio.Buffer
import okio.sink
import java.io.File
import retrofit2.Response
import retrofit2.Call
import java.util.concurrent.TimeUnit
import java.net.HttpURLConnection.HTTP_PARTIAL
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_CLIENT_TIMEOUT
import java.io.IOException
import javax.inject.Inject
import kotlin.math.exp
import kotlin.math.floor
import kotlin.random.Random

class UrlFileDownloader @Inject constructor(
    private val downloadFileService: DownloadFileService,
    private val urlFileDownloadCallManager: UrlFileDownloadCallManager,
    private val cookieManagerWrapper: CookieManagerWrapper,
    private val fileDownloadFeature: FileDownloadFeature,
    private val resumeStore: DownloadResumeStore,
) {

    @WorkerThread
    fun downloadFile(
        pendingFileDownload: FileDownloader.PendingFileDownload,
        fileName: String,
        downloadCallback: DownloadCallback,
    ) {
        val url = pendingFileDownload.url
        val directory = pendingFileDownload.directory
        val reservedFile = runCatching { createUniqueFile(directory, fileName) }.getOrElse {
            logcat { "Failed to create file $fileName: ${it.asLog()}" }
            downloadCallback.onError(url = url, reason = Other)
            return
        }
        @Suppress("NAME_SHADOWING")
        val fileName = reservedFile.name
        val cookie = cookieManagerWrapper.getCookie(url, pendingFileDownload.browserMode).handleNull()
        val call = downloadFileService.downloadFile(
            urlString = url,
            cookie = cookie,
        )
        val downloadId = Random.nextLong()
        urlFileDownloadCallManager.add(downloadId, call)

        logcat { "Starting download $fileName / $url" }
        downloadCallback.onStart(
            DownloadItem(
                downloadId = downloadId,
                downloadStatus = STARTED,
                fileName = fileName,
                contentLength = 0,
                filePath = directory.path + File.separatorChar + fileName,
                createdAt = DatabaseDateFormatter.timestamp(),
            ),

        )

        runCatching {
            val response = call.execute()

            if (response.isSuccessful) {
                if (response.body() == null) reservedFile.delete()
                response.body()?.let {
                    val file = directory.getOrCreate(fileName)
                    val remote = RemoteFile.from(response, it)
                    resumeStore.put(
                        downloadId,
                        ResumeInfo(
                            url = url,
                            mimeType = pendingFileDownload.mimeType,
                            subfolder = pendingFileDownload.subfolder,
                            directory = directory.absolutePath,
                            browserMode = pendingFileDownload.browserMode.name,
                            fileName = fileName,
                            validator = remote.validator,
                            length = remote.length,
                            resumable = remote.resumable,
                        ),
                    )
                    val writeResult = writeStreamingResponseBodyToDisk(downloadId, file, it, 0, remote.length, downloadCallback)
                    transfer(downloadId, file, url, cookie, call, remote, writeResult, pendingFileDownload.mimeType, downloadCallback)
                }
            } else {
                logcat { "Failed to download $fileName / ${response.errorBody()?.string()}" }
                downloadCallback.onError(url = url, downloadId = downloadId, reason = ConnectionRefused)
                resumeStore.remove(downloadId)
                reservedFile.delete()
            }
        }.onFailure {
            failTransfer(it, downloadId, File(directory, fileName), url, call, downloadCallback)
        }
    }

    /** Continues a stopped download from the bytes that were already saved. */
    @WorkerThread
    fun resumeFile(
        downloadId: Long,
        pendingFileDownload: FileDownloader.PendingFileDownload,
        downloadCallback: DownloadCallback,
    ) {
        val url = pendingFileDownload.url
        val info = resumeStore.get(downloadId)
        val fileName = pendingFileDownload.fileName
        val file = fileName?.let { File(pendingFileDownload.directory, it) }
        if (info == null || file == null || !file.exists()) {
            logcat { "Cannot resume download $downloadId" }
            resumeStore.remove(downloadId)
            downloadCallback.onError(url = url, downloadId = downloadId, reason = Other)
            return
        }
        val cookie = cookieManagerWrapper.getCookie(url, pendingFileDownload.browserMode).handleNull()
        // only used to be able to cancel while waiting, the real request is made by the reconnect step
        val placeholder = downloadFileService.resumeDownload(cookie = cookie, range = null, ifRange = null, urlString = url)
        urlFileDownloadCallManager.add(downloadId, placeholder)
        logcat { "Resuming download $fileName / $url" }
        runCatching {
            val remote = RemoteFile(info.length, info.validator, info.resumable)
            transfer(downloadId, file, url, cookie, placeholder, remote, WriteResult.NETWORK_ERROR, info.mimeType, downloadCallback)
        }.onFailure {
            failTransfer(it, downloadId, file, url, placeholder, downloadCallback)
        }
    }

    private fun failTransfer(
        error: Throwable,
        downloadId: Long,
        file: File,
        url: String,
        call: Call<ResponseBody>,
        downloadCallback: DownloadCallback,
    ) {
        logcat { "Failed to download ${file.name}: ${error.asLog()}" }
        if (urlFileDownloadCallManager.isStopped(downloadId)) {
            downloadCallback.onCancel(downloadId)
            return
        }
        if (call.isCanceled) {
            downloadCallback.onCancel(downloadId)
        } else {
            downloadCallback.onError(url = url, downloadId = downloadId, reason = ConnectionRefused)
        }
        // clean up
        resumeStore.remove(downloadId)
        file.delete()
    }

    /** Finishes a download, reconnecting and continuing from the saved bytes whenever the connection drops. */
    private fun transfer(
        downloadId: Long,
        file: File,
        url: String,
        cookie: String?,
        initialCall: Call<ResponseBody>,
        remote: RemoteFile,
        initialResult: WriteResult,
        mimeType: String?,
        downloadCallback: DownloadCallback,
    ) {
        var call = initialCall
        var writeResult = initialResult
        val retryState = RetryState(file.length())

        // the connection dropped: reconnect and continue from the bytes already saved
        while (writeResult == WriteResult.NETWORK_ERROR && !call.isCanceled) {
            val resumed = reconnect(downloadId, url, cookie, file, remote, retryState, call) { newCall -> call = newCall } ?: break
            writeResult = writeStreamingResponseBodyToDisk(downloadId, file, resumed.body, resumed.offset, remote.length, downloadCallback)
            retryState.onBytesSaved(file.length())
        }

        if (writeResult == WriteResult.COMPLETE) {
            resumeStore.remove(downloadId)
            // for file length we don't use body.contentLength() as it is not reliable. Eg. when downloading image from DDG search
            // as the link is a re-direct, contentLength() will be -1
            downloadCallback.onSuccess(downloadId, file.length(), file, mimeType)
        } else if (urlFileDownloadCallManager.isStopped(downloadId)) {
            // stopped by the user: keep the file and the information needed to continue
            logcat { "Download ${file.name} stopped" }
            downloadCallback.onCancel(downloadId)
        } else {
            if (call.isCanceled) {
                logcat { "Download ${file.name} cancelled" }
                downloadCallback.onCancel(downloadId)
            } else {
                logcat { "Download ${file.name} failed" }
                downloadCallback.onError(url = url, downloadId = downloadId, reason = Other)
            }
            // clean up
            resumeStore.remove(downloadId)
            file.delete()
        }
    }

    /**
     * Waits and requests the file again. Returns the data still to be saved, or null when the download has to be given up:
     * it was cancelled, the server refused it, or nothing new could be received for too long.
     */
    private fun reconnect(
        downloadId: Long,
        url: String,
        cookie: String?,
        file: File,
        remote: RemoteFile,
        retryState: RetryState,
        previousCall: Call<ResponseBody>,
        onNewCall: (Call<ResponseBody>) -> Unit,
    ): Resumed? {
        var currentCall = previousCall
        while (retryState.canRetry()) {
            if (!waitUnlessCancelled(retryState.nextDelayMs(), currentCall)) return null

            val saved = if (remote.resumable) file.length() else 0L
            val newCall = downloadFileService.resumeDownload(
                cookie = cookie,
                range = if (saved > 0) "bytes=$saved-" else null,
                ifRange = if (saved > 0) remote.validator else null,
                urlString = url,
            )
            urlFileDownloadCallManager.add(downloadId, newCall)
            // the user may have cancelled while the new request was being created
            if (currentCall.isCanceled) {
                urlFileDownloadCallManager.remove(downloadId)
                return null
            }
            currentCall = newCall
            onNewCall(newCall)

            logcat { "Resuming download $downloadId from byte $saved" }
            val response = try {
                newCall.execute()
            } catch (e: IOException) {
                logcat { "Could not reconnect: ${e.message}" }
                if (newCall.isCanceled) return null
                continue
            }

            val body = response.body()
            val code = response.code()
            when {
                code == HTTP_PARTIAL && saved > 0 && body != null -> {
                    if (remote.matchesRange(response.headers()["Content-Range"], saved)) return Resumed(body, saved)
                    body.close()
                    return null
                }
                code == HTTP_OK && body != null -> {
                    // the server doesn't support ranges, or the file changed: start again from the beginning
                    if (!remote.restartWith(response, body)) {
                        body.close()
                        return null
                    }
                    return Resumed(body, 0)
                }
                code == HTTP_CLIENT_TIMEOUT || code == HTTP_TOO_MANY_REQUESTS || code >= HTTP_INTERNAL_ERROR -> {
                    body?.close()
                    response.errorBody()?.close()
                }
                else -> {
                    logcat { "Cannot resume download, server returned $code" }
                    body?.close()
                    response.errorBody()?.close()
                    return null
                }
            }
        }
        return null
    }

    private fun waitUnlessCancelled(
        delayMs: Long,
        call: Call<ResponseBody>,
    ): Boolean {
        var remaining = delayMs
        while (remaining > 0) {
            if (call.isCanceled) return false
            try {
                Thread.sleep(minOf(remaining, CANCEL_CHECK_MS))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            remaining -= CANCEL_CHECK_MS
        }
        return !call.isCanceled
    }

    /** Saves [body] into [file], appending to it when [offset] is greater than zero and replacing its content otherwise. */
    private fun writeStreamingResponseBodyToDisk(
        downloadId: Long,
        file: File,
        body: ResponseBody,
        offset: Long,
        totalLength: Long?,
        downloadCallback: DownloadCallback,
    ): WriteResult {
        val fileName = file.name
        logcat { "Writing streaming response body to disk $fileName from byte $offset" }

        val calculateProgress: (Long) -> Int = if (totalLength != null) {
            // Calculate real progress when content length is known
            { bytesWritten -> (bytesWritten * 100 / totalLength).toInt() }
        } else {
            // Calculate fake progress when content length is not known
            var progressSteps = 0.0
            { floor(calculateFakeProgress(progressSteps) * 100.0).toInt().also { progressSteps += 0.0001 } }
        }

        val sink = try {
            file.sink(append = offset > 0)
        } catch (t: Throwable) {
            logcat { "Failed to open $fileName: ${t.asLog()}" }
            body.close()
            return WriteResult.DISK_ERROR
        }
        val source = body.source()

        var totalRead = offset
        val buffer = Buffer()
        return try {
            var progress = 0
            while (true) {
                val didRead = try {
                    if (source.exhausted()) break
                    source.read(buffer, READ_SIZE_BYTES)
                } catch (e: IOException) {
                    logcat { "Connection lost while downloading $fileName: ${e.message}" }
                    return WriteResult.NETWORK_ERROR
                }
                totalRead += didRead
                sink.write(buffer, didRead)
                val newProgress = calculateProgress(totalRead)
                if (newProgress != progress) {
                    progress = newProgress
                    downloadCallback.onProgress(downloadId, fileName, progress)
                    DownloadProgressStore.update(downloadId, totalRead, totalLength)
                }
            }
            if (totalLength != null && totalRead < totalLength) WriteResult.NETWORK_ERROR else WriteResult.COMPLETE
        } catch (t: Throwable) {
            logcat { "Failed to write to disk $fileName: ${t.asLog()}" }
            WriteResult.DISK_ERROR
        } finally {
            runCatching { source.close() }
            runCatching { sink.close() }
        }
    }

    private enum class WriteResult { COMPLETE, NETWORK_ERROR, DISK_ERROR }

    private class Resumed(
        val body: ResponseBody,
        val offset: Long,
    )

    /** What is known about the file on the server, used to make sure that resumed data belongs to the same file. */
    private class RemoteFile(
        var length: Long?,
        var validator: String?,
        var resumable: Boolean,
    ) {
        fun matchesRange(
            contentRange: String?,
            offset: Long,
        ): Boolean {
            val match = contentRange?.let { CONTENT_RANGE.find(it) } ?: return false
            if (match.groupValues[1].toLongOrNull() != offset) return false
            val total = match.groupValues[2].toLongOrNull()
            return length == null || total == null || total == length
        }

        fun restartWith(
            response: Response<ResponseBody>,
            body: ResponseBody,
        ): Boolean {
            // compressed data can't be saved as it is
            if (!response.headers()["Content-Encoding"].isIdentityEncoding()) return false
            val fresh = from(response, body)
            length = fresh.length
            validator = fresh.validator
            resumable = true
            return true
        }

        companion object {
            private val CONTENT_RANGE = Regex("""bytes (\d+)-\d+/(\d+|\*)""")

            fun from(
                response: Response<ResponseBody>,
                body: ResponseBody,
            ): RemoteFile {
                val eTag = response.headers()["ETag"]?.takeUnless { it.startsWith("W/") }
                // when OkHttp decompresses the response, the saved bytes don't match the server's byte ranges
                val encoding = response.raw().networkResponse?.header("Content-Encoding")
                return RemoteFile(
                    length = body.contentLength().takeIf { it > 0 },
                    validator = eTag ?: response.headers()["Last-Modified"],
                    resumable = encoding.isIdentityEncoding(),
                )
            }

            private fun String?.isIdentityEncoding(): Boolean = this == null || equals("identity", ignoreCase = true)
        }
    }

    /** Waits longer after every failure, and starts over whenever new data arrives. */
    private class RetryState(private var mostBytesSaved: Long) {
        private var attempts = 0
        private var failuresInARow = 0
        private var lastProgressAt = System.nanoTime()

        fun onBytesSaved(bytes: Long) {
            if (bytes > mostBytesSaved) {
                mostBytesSaved = bytes
                failuresInARow = 0
                lastProgressAt = System.nanoTime()
            }
        }

        fun canRetry(): Boolean = attempts < MAX_ATTEMPTS && System.nanoTime() - lastProgressAt < GIVE_UP_AFTER_NANOS

        fun nextDelayMs(): Long {
            attempts++
            val delay = minOf(FIRST_DELAY_MS shl minOf(failuresInARow, MAX_DELAY_SHIFT), MAX_DELAY_MS)
            failuresInARow++
            return delay
        }
    }

    /**
     * Returns a file in the given directory, creating it if it doesn't exist.
     */
    private fun File.getOrCreate(filename: String): File {
        val file = File(this, filename)

        if (!this.exists()) this.mkdirs()
        if (!file.exists()) file.createNewFile()
        return file
    }

    private fun String?.handleNull(): String? {
        if (this != null) return this

        // if there are no cookies, we omit sending the cookie header when ff is enabled
        return if (fileDownloadFeature.omitEmptyCookieHeader().isEnabled()) {
            null
        } else {
            "" // legacy behavior, we send an empty cookie header
        }
    }

    /**
     * This method calculates fake progress that will be used in cases where the file content length is not known.
     * The fake progress curve follows 1-Math.exp(-step)
     */
    private fun calculateFakeProgress(step: Double): Double {
        return(1 - exp(-step))
    }

    companion object {
        const val READ_SIZE_BYTES = 1024L * 100
        private const val CANCEL_CHECK_MS = 500L
        private const val FIRST_DELAY_MS = 2_000L
        private const val MAX_DELAY_MS = 30_000L
        private const val MAX_DELAY_SHIFT = 4
        private const val MAX_ATTEMPTS = 100
        private val GIVE_UP_AFTER_NANOS = TimeUnit.MINUTES.toNanos(10)
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
