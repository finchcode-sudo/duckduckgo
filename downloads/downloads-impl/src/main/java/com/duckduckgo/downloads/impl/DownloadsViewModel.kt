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

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.duckduckgo.codegen.annotations.ContributesViewModel
import com.duckduckgo.common.utils.DispatcherProvider
import com.duckduckgo.common.utils.formatters.time.TimeDiffFormatter
import com.duckduckgo.di.scopes.ActivityScope
import com.duckduckgo.downloads.api.DownloadsRepository
import com.duckduckgo.downloads.api.model.DownloadItem
import com.duckduckgo.downloads.impl.DownloadViewItem.Empty
import com.duckduckgo.downloads.impl.DownloadViewItem.Header
import com.duckduckgo.downloads.impl.DownloadViewItem.Item
import com.duckduckgo.downloads.impl.DownloadViewItem.NotifyMe
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.CancelDownload
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.DisplayMessage
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.DisplayUndoMessage
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.OpenFile
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShareFile
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShareFiles
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShowRenameDialog
import com.duckduckgo.downloads.store.DownloadStatus
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import javax.inject.Inject

@ContributesViewModel(ActivityScope::class)
class DownloadsViewModel @Inject constructor(
    private val timeDiffFormatter: TimeDiffFormatter,
    private val downloadsRepository: DownloadsRepository,
    private val dispatcher: DispatcherProvider,
    private val newDownloadState: InternalNewDownloadState,
    private val mediaScanner: MediaScanner,
    private val downloadResumer: DownloadResumer,
) : ViewModel(), DownloadsItemListener {

    data class ViewState(
        val hasDownloads: Boolean = false,
        val downloadItems: List<DownloadViewItem> = emptyList(),
        val filteredItems: List<DownloadViewItem> = emptyList(),
        val selectedItems: List<DownloadItem> = emptyList(),
    )

    sealed class Command {
        data class DisplayMessage(@StringRes val messageId: Int, val arg: String = "") : Command()
        data class DisplayUndoMessage(@StringRes val messageId: Int, val arg: String = "", val items: List<DownloadItem> = emptyList()) : Command()
        data class OpenFile(val item: DownloadItem) : Command()
        data class ShareFile(val item: DownloadItem) : Command()
        data class ShareFiles(val items: List<DownloadItem>) : Command()
        data class CancelDownload(val item: DownloadItem) : Command()
        data class ShowRenameDialog(val item: DownloadItem) : Command()
    }

    private val command = Channel<Command>(1, DROP_OLDEST)

    private val downloadItems: Flow<List<DownloadViewItem>> = downloadsRepository.getDownloadsAsFlow().map {
        it.mapToDownloadViewItems()
    }

    private val showNotifyMe = MutableStateFlow(true)

    private val filterText = MutableStateFlow("")

    private val selectedKeys = MutableStateFlow<Set<String>>(emptySet())

    val viewState: StateFlow<ViewState> = combine(
        flow = downloadItems,
        flow2 = showNotifyMe,
        flow3 = filterText,
        flow4 = selectedKeys,
        flow5 = DownloadProgressStore.progress,
    ) { rawItems, showNotifyMe, filter, selected, progress ->
        val items = rawItems.map { item ->
            val downloadProgress = (item as? Item)?.let { progress[it.downloadItem.downloadId] }
            if (item is Item && item.downloadItem.downloadStatus != DownloadStatus.FINISHED && downloadProgress != null) {
                item.copy(bytesDownloaded = downloadProgress.bytes, totalBytes = downloadProgress.total)
            } else {
                item
            }
        }
        val downloadItemsList = when {
            showNotifyMe -> if (items.isEmpty()) listOf(NotifyMe, Empty) else listOf(NotifyMe).plus(items)
            else -> items.ifEmpty { listOf(Empty) }
        }
        val filteredItemsList = if (filter.isEmpty()) downloadItemsList else filtered(items, filter)
        // only visible items count as selected, so share and delete never touch items hidden by the search filter
        val selectedItems = filteredItemsList.filterIsInstance<Item>()
            .map { it.downloadItem }
            .filter { it.selectionKey in selected }
        ViewState(
            hasDownloads = items.any { it is Item },
            downloadItems = downloadItemsList,
            filteredItems = filteredItemsList,
            selectedItems = selectedItems,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), ViewState())

    fun commands(): Flow<Command> {
        return command.receiveAsFlow()
    }

    fun deleteAllDownloadedItems() {
        viewModelScope.launch(dispatcher.io()) {
            val itemsToDelete = downloadsRepository.getDownloads()
            if (itemsToDelete.isNotEmpty()) {
                downloadsRepository.deleteAll()
                command.send(DisplayUndoMessage(messageId = R.string.downloadsAllFilesDeletedMessage, items = itemsToDelete))
            }
        }
    }

    fun selectAll() {
        selectedKeys.value = viewState.value.filteredItems.filterIsInstance<Item>()
            .map { it.downloadItem }
            .filter { it.downloadStatus == DownloadStatus.FINISHED }
            .map { it.selectionKey }
            .toSet()
    }

    fun clearSelection() {
        selectedKeys.value = emptySet()
    }

    fun shareSelected() {
        val items = viewState.value.selectedItems
        if (items.isEmpty()) return
        clearSelection()
        viewModelScope.launch { command.send(ShareFiles(items)) }
    }

    fun deleteSelected() {
        val items = viewState.value.selectedItems
        if (items.isEmpty()) return
        clearSelection()
        viewModelScope.launch(dispatcher.io()) {
            val ids = items.map { it.downloadId }.toSet()
            val selected = items.map { it.selectionKey }.toSet()
            // some downloads share the same id (0), keep the ones which were not selected
            val toKeep = downloadsRepository.getDownloads().filter { it.downloadId in ids && it.selectionKey !in selected }
            downloadsRepository.delete(ids.toList())
            if (toKeep.isNotEmpty()) downloadsRepository.insertAll(toKeep)
            command.send(DisplayUndoMessage(messageId = R.string.downloadsSelectedFilesDeletedMessage, items = items))
        }
    }

    override fun onItemSelectionToggled(item: DownloadItem) {
        if (item.downloadStatus != DownloadStatus.FINISHED) return
        // start from the visible selection so hidden leftovers are dropped
        val current = viewState.value.selectedItems.map { it.selectionKey }.toSet()
        val key = item.selectionKey
        selectedKeys.value = if (key in current) current - key else current + key
    }

    fun delete(item: DownloadItem) {
        viewModelScope.launch(dispatcher.io()) {
            downloadsRepository.delete(item.downloadId)
            command.send(DisplayMessage(R.string.downloadsFileNotFoundErrorMessage))
        }
    }

    fun insert(items: List<DownloadItem>) {
        viewModelScope.launch(dispatcher.io()) {
            downloadsRepository.insertAll(items)
        }
    }

    fun removeFromDiskAndFromDownloadManager(items: List<DownloadItem>) {
        items.forEach {
            File(it.filePath).delete()
        }

        // Remove all unfinished downloads from DownloadManager.
        items.filter { it.downloadStatus != DownloadStatus.FINISHED }.forEach { removeFromDownloadManager(it.downloadId) }
    }

    fun removeFromDownloadManager(downloadId: Long) {
        viewModelScope.launch(dispatcher.io()) {
            downloadsRepository.delete(downloadId)
        }
    }

    fun onQueryTextChange(newText: String) {
        viewModelScope.launch {
            filterText.emit(newText)
        }
    }

    fun syncDownloads() {
        viewModelScope.launch(dispatcher.io()) {
            val downloads = downloadsRepository.getDownloads()
            downloadResumer.markInterruptedAsStopped(downloads)
            val staleDownloadIds = downloads
                .filter { it.downloadStatus == DownloadStatus.FINISHED && !File(it.filePath).exists() }
                .map { it.downloadId }
            if (staleDownloadIds.isNotEmpty()) {
                downloadsRepository.delete(staleDownloadIds)
            }
            newDownloadState.onNewDownloadAcknowledged()
        }
    }

    private fun filtered(items: List<DownloadViewItem>, newText: String): List<DownloadViewItem> {
        val filtered = LinkedHashMap<Header, List<Item>>()
        items.forEach { item ->
            if (item is Header) {
                filtered[item] = mutableListOf()
            } else if (item is Item) {
                if (item.downloadItem.fileName.lowercase().contains(newText.lowercase())) {
                    val list = filtered[filtered.keys.last()]
                    val newList = list?.plus(item) ?: listOf(item)
                    filtered[filtered.keys.last()] = newList
                }
            }
        }

        val list = mutableListOf<DownloadViewItem>()
        filtered.forEach {
            if (it.value.isNotEmpty()) {
                list.add(it.key)
                list.addAll(it.value)
            }
        }

        if (list.isEmpty()) {
            list.add(Empty)
        }

        return list
    }

    override fun onItemClicked(item: DownloadItem) {
        viewModelScope.launch { command.send(OpenFile(item)) }
    }

    override fun onShareItemClicked(item: DownloadItem) {
        viewModelScope.launch { command.send(ShareFile(item)) }
    }

    override fun onRenameItemClicked(item: DownloadItem) {
        viewModelScope.launch { command.send(ShowRenameDialog(item)) }
    }

    fun rename(item: DownloadItem, newName: String) {
        val name = newName.trim()
        if (name == item.fileName) return
        viewModelScope.launch(dispatcher.io()) {
            val newFile = renameFile(File(item.filePath), name)
            if (newFile == null) {
                command.send(DisplayMessage(R.string.downloadsRenameFailedMessage))
            } else {
                downloadsRepository.rename(item.filePath, newFile.name, newFile.absolutePath)
                mediaScanner.scan(newFile)
            }
        }
    }

    /** Renames [source] without overwriting other files, appending -1, -2, ... if [newName] is taken. */
    private fun renameFile(source: File, newName: String): File? {
        val directory = source.parentFile ?: return null
        if (!source.exists() || newName.isEmpty() || newName == "." || newName == ".." || '/' in newName) return null
        return try {
            // a change of letter case only: shared storage ignores case, so the new name looks taken by the file itself
            if (newName.equals(source.name, ignoreCase = true)) {
                File(directory, newName).takeIf { source.renameTo(it) }
            } else {
                // the empty placeholder reserves the name and is then replaced by the renamed file
                val target = createUniqueFile(directory, newName)
                if (source.renameTo(target)) {
                    target
                } else {
                    target.delete()
                    null
                }
            }
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    override fun onDeleteItemClicked(item: DownloadItem) {
        viewModelScope.launch(dispatcher.io()) {
            downloadsRepository.delete(item.downloadId)
            command.send(DisplayUndoMessage(messageId = R.string.downloadsFileDeletedMessage, arg = item.fileName, items = listOf(item)))
        }
    }

    override fun onCancelItemClicked(item: DownloadItem) {
        // stops the download but keeps what was saved, so it can be continued later
        viewModelScope.launch(dispatcher.io()) {
            downloadResumer.stop(item)
        }
    }

    override fun onResumeItemClicked(item: DownloadItem) {
        viewModelScope.launch(dispatcher.io()) {
            if (!downloadResumer.resume(item)) {
                command.send(DisplayMessage(R.string.downloadsDownloadGenericErrorMessage))
            }
        }
    }

    override fun onItemVisibilityChanged(visible: Boolean) {
        viewModelScope.launch {
            showNotifyMe.emit(visible)
        }
    }

    private fun DownloadItem.mapToDownloadViewItem(): DownloadViewItem = Item(this)

    private fun List<DownloadItem>.mapToDownloadViewItems(): List<DownloadViewItem> {
        if (this.isEmpty()) return listOf(Empty)

        val itemViews = mutableListOf<DownloadViewItem>()
        var previousDate = timeDiffFormatter.formatTimePassedInDaysWeeksMonthsYears(
            startLocalDateTime = LocalDateTime.parse(this[0].createdAt),
        )

        this.forEachIndexed { index, downloadItem ->
            if (index == 0) {
                itemViews.add(Header(previousDate))
                itemViews.add(downloadItem.mapToDownloadViewItem())
            } else {
                val thisDate = timeDiffFormatter.formatTimePassedInDaysWeeksMonthsYears(
                    startLocalDateTime = LocalDateTime.parse(downloadItem.createdAt),
                )
                if (previousDate == thisDate) {
                    itemViews.add(downloadItem.mapToDownloadViewItem())
                } else {
                    itemViews.add(Header(thisDate))
                    itemViews.add(downloadItem.mapToDownloadViewItem())
                    previousDate = thisDate
                }
            }
        }

        return itemViews
    }
}
