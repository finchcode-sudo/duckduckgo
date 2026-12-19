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

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.duckduckgo.browser.api.pdf.PdfViewerAvailability
import com.duckduckgo.browser.api.ui.BrowserScreens.PdfViewerActivityParams
import com.duckduckgo.browser.api.ui.BrowserScreens.PdfViewerSource
import com.duckduckgo.codegen.annotations.ContributeToActivityStarter
import com.duckduckgo.codegen.annotations.InjectWith
import com.duckduckgo.common.ui.DuckDuckGoActivity
import com.duckduckgo.common.ui.view.SearchBar
import com.duckduckgo.common.ui.view.gone
import com.duckduckgo.common.ui.view.hideKeyboard
import com.duckduckgo.common.ui.view.show
import com.duckduckgo.common.ui.view.showKeyboard
import com.duckduckgo.common.ui.viewbinding.viewBinding
import com.duckduckgo.common.utils.edgetoedge.EdgeToEdgeHandler
import com.duckduckgo.di.scopes.ActivityScope
import com.duckduckgo.downloads.api.DownloadsFileActions
import com.duckduckgo.downloads.api.DownloadsScreens.DownloadsScreenNoParams
import com.duckduckgo.downloads.api.model.DownloadItem
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.CancelDownload
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.DisplayMessage
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.DisplayUndoMessage
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.OpenFile
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShareFile
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShareFiles
import com.duckduckgo.downloads.impl.DownloadsViewModel.Command.ShowRenameDialog
import com.duckduckgo.downloads.impl.DownloadsViewModel.ViewState
import com.duckduckgo.downloads.impl.databinding.ActivityDownloadsBinding
import com.duckduckgo.navigation.api.GlobalActivityStarter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@InjectWith(ActivityScope::class)
@ContributeToActivityStarter(DownloadsScreenNoParams::class)
class DownloadsActivity : DuckDuckGoActivity() {

    private val viewModel: DownloadsViewModel by bindViewModel()
    private val binding: ActivityDownloadsBinding by viewBinding()

    @Inject
    lateinit var downloadsAdapter: DownloadsAdapter

    @Inject
    lateinit var downloadsFileActions: DownloadsFileActions

    @Inject
    lateinit var pdfViewerAvailability: PdfViewerAvailability

    @Inject
    lateinit var globalActivityStarter: GlobalActivityStarter

    @Inject
    lateinit var edgeToEdgeHandler: EdgeToEdgeHandler

    private val toolbar
        get() = binding.toolbar

    private val searchBar
        get() = binding.searchBar

    private var searchMenuItem: MenuItem? = null
    private var deleteAllMenuItem: MenuItem? = null
    private var selectAllMenuItem: MenuItem? = null
    private var shareSelectedMenuItem: MenuItem? = null
    private var deleteSelectedMenuItem: MenuItem? = null
    private var isSearching = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableTransparentEdgeToEdge()
        setContentView(binding.root)
        setupToolbar(toolbar)
        setupRecyclerView()
        configureEdgeToEdgeInsets()

        lifecycleScope.launch {
            viewModel.viewState
                .flowWithLifecycle(lifecycle, STARTED)
                .collectLatest { render(it) }
        }

        lifecycleScope.launch {
            viewModel.commands()
                .flowWithLifecycle(lifecycle, STARTED)
                .collectLatest { processCommands(it) }
        }
    }

    private fun configureEdgeToEdgeInsets() {
        edgeToEdgeHandler.applyHorizontalSystemBarInsets(binding.root)
        edgeToEdgeHandler.applyStatusBarInsets(binding.appBarLayout)
        edgeToEdgeHandler.applyScrollableNavigationBarInsets(binding.downloadsContentView)
    }

    override fun onResume() {
        super.onResume()
        viewModel.syncDownloads()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.downloads_activity_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.downloads_delete_all -> viewModel.deleteAllDownloadedItems()
            R.id.downloads_select_all -> viewModel.selectAll()
            R.id.downloads_share_selected -> viewModel.shareSelected()
            R.id.downloads_delete_selected -> viewModel.deleteSelected()
            android.R.id.home -> if (isSelecting()) {
                viewModel.clearSelection()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        searchMenuItem = menu.findItem(R.id.action_search)
        deleteAllMenuItem = menu.findItem(R.id.downloads_delete_all)
        selectAllMenuItem = menu.findItem(R.id.downloads_select_all)
        shareSelectedMenuItem = menu.findItem(R.id.downloads_share_selected)
        deleteSelectedMenuItem = menu.findItem(R.id.downloads_delete_selected)
        initializeSearchBar()
        renderToolbar(viewModel.viewState.value)
        return super.onPrepareOptionsMenu(menu)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isSelecting()) {
            viewModel.clearSelection()
        } else if (isSearching) {
            hideSearchBar()
        } else {
            super.onBackPressed()
        }
    }

    private fun processCommands(command: Command) {
        when (command) {
            is OpenFile -> showOpen(command)
            is ShareFile -> showShare(command)
            is ShareFiles -> showShareMultiple(command)
            is DisplayMessage -> showSnackbar(command.messageId, command.arg)
            is DisplayUndoMessage -> showUndo(command)
            is CancelDownload -> cancelDownload(command)
            is ShowRenameDialog -> showRenameDialog(command.item)
        }
    }

    private fun showOpen(command: OpenFile) {
        val file = File(command.item.filePath)
        if (!file.exists()) {
            viewModel.delete(command.item)
            return
        }

        if (command.item.fileName.endsWith(".pdf", ignoreCase = true) && pdfViewerAvailability.isAvailable()) {
            val cachedFileUri = downloadsFileActions.getShareableUri(this@DownloadsActivity, file)
            globalActivityStarter.start(
                this,
                PdfViewerActivityParams(cachedFileUri.toString(), command.item.fileName, PdfViewerSource.DOWNLOADS),
            )
            return
        }

        val result = downloadsFileActions.openFile(this@DownloadsActivity, file)
        if (!result) {
            showSnackbar(R.string.downloadsCannotOpenFileErrorMessage)
        }
    }

    private fun showRenameDialog(item: DownloadItem) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(item.fileName)
        }
        val padding = (DIALOG_PADDING_DP * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, 0, padding, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.downloadsRenameDialogTitle)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ -> viewModel.rename(item, input.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        // select the name without the extension
        input.requestFocus()
        val extensionStart = item.fileName.lastIndexOf('.').takeIf { it > 0 } ?: item.fileName.length
        input.setSelection(0, minOf(extensionStart, input.length()))
    }

    private fun showShare(command: ShareFile) {
        downloadsFileActions.shareFile(this@DownloadsActivity, File(command.item.filePath))
    }

    private fun showShareMultiple(command: ShareFiles) {
        val files = command.items.map { File(it.filePath) }.filter { it.exists() }.distinct()
        when (files.size) {
            0 -> showSnackbar(R.string.downloadsFileNotFoundErrorMessage)
            1 -> downloadsFileActions.shareFile(this, files.first())
            else -> shareMultipleFiles(files)
        }
    }

    private fun shareMultipleFiles(files: List<File>) {
        val uris = ArrayList(files.map { downloadsFileActions.getShareableUri(this, it) })
        val mimeTypes = uris.map { contentResolver.getType(it) ?: "*/*" }.distinct()
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mimeTypes.singleOrNull() ?: "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            // clip data grants the receiving app read access to every uri
            clipData = ClipData.newRawUri(null, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.downloadsShareTitle)))
        } catch (e: ActivityNotFoundException) {
            showSnackbar(R.string.downloadsCannotOpenFileErrorMessage)
        }
    }

    private fun showUndo(command: DisplayUndoMessage) {
        Snackbar.make(
            binding.root,
            getString(command.messageId, command.arg),
            Snackbar.LENGTH_LONG,
        ).setAction(R.string.downloadsUndoActionName) {
            // noop, handled in onDismissed callback
        }.addCallback(
            object : Snackbar.Callback() {
                override fun onDismissed(
                    transientBottomBar: Snackbar?,
                    event: Int,
                ) {
                    when (event) {
                        // handle the UNDO action here as we only have one
                        BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_ACTION -> viewModel.insert(command.items)
                        BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_SWIPE,
                        BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_MANUAL,
                        BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_TIMEOUT,
                        -> handleDeleteAll(command.items)
                        BaseTransientBottomBar.BaseCallback.DISMISS_EVENT_CONSECUTIVE -> { /* noop */ }
                    }
                }
            },
        ).show()
    }

    private fun handleDeleteAll(items: List<DownloadItem>) {
        viewModel.removeFromDiskAndFromDownloadManager(items)
    }

    private fun cancelDownload(command: CancelDownload) {
        viewModel.removeFromDownloadManager(command.item.downloadId)
    }

    private fun showSnackbar(@StringRes messageId: Int, arg: String = "") {
        Snackbar.make(binding.root, getString(messageId, arg), Snackbar.LENGTH_LONG).show()
    }

    private fun render(viewState: ViewState) {
        downloadsAdapter.updateData(viewState.filteredItems, viewState.selectedItems.map { it.selectionKey }.toSet())
        renderToolbar(viewState)
    }

    private fun isSelecting() = viewModel.viewState.value.selectedItems.isNotEmpty()

    private fun renderToolbar(viewState: DownloadsViewModel.ViewState) {
        val selectedCount = viewState.selectedItems.size
        val selecting = selectedCount > 0

        searchMenuItem?.isVisible = !selecting && viewState.hasDownloads
        deleteAllMenuItem?.isVisible = !selecting && viewState.hasDownloads
        selectAllMenuItem?.isVisible = selecting
        shareSelectedMenuItem?.isVisible = selecting
        deleteSelectedMenuItem?.isVisible = selecting

        supportActionBar?.title = if (selecting) {
            getString(R.string.downloadsSelectedCount, selectedCount)
        } else {
            getString(R.string.downloadsActivityTitle)
        }
        toolbar.setNavigationIcon(
            if (selecting) {
                com.duckduckgo.mobile.android.R.drawable.ic_close_24
            } else {
                com.duckduckgo.mobile.android.R.drawable.ic_arrow_left_24
            },
        )

        // the selection toolbar temporarily replaces the search bar
        if (selecting) searchBar.hideKeyboard()
        searchBar.isVisible = isSearching && !selecting
        toolbar.isVisible = !isSearching || selecting
    }

    private fun setupRecyclerView() {
        downloadsAdapter.setListener(viewModel)
        binding.downloadsContentView.layoutManager = LinearLayoutManager(this)
        binding.downloadsContentView.adapter = downloadsAdapter
        // progress rows update many times per second; the default change animation cross-fades old/new rows and ghosts the text
        (binding.downloadsContentView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    private fun initializeSearchBar() {
        searchMenuItem?.setOnMenuItemClickListener {
            showSearchBar()
            return@setOnMenuItemClickListener true
        }

        searchBar.onAction {
            when (it) {
                is SearchBar.Action.PerformUpAction -> hideSearchBar()
                is SearchBar.Action.PerformSearch -> viewModel.onQueryTextChange(it.searchText)
            }
        }
    }

    private fun showSearchBar() {
        isSearching = true
        toolbar.gone()
        searchBar.handle(SearchBar.Event.ShowSearchBar)
        searchBar.showKeyboard()
    }

    private fun hideSearchBar() {
        isSearching = false
        toolbar.show()
        searchBar.handle(SearchBar.Event.DismissSearchBar)
        searchBar.hideKeyboard()
    }

    companion object {
        private const val DIALOG_PADDING_DP = 20

        fun intent(context: Context): Intent = Intent(context, DownloadsActivity::class.java)
    }
}
