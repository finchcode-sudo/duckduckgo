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

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import com.duckduckgo.app.browser.R
import com.duckduckgo.app.browser.databinding.ActivityBackupBinding
import com.duckduckgo.codegen.annotations.InjectWith
import com.duckduckgo.common.ui.DuckDuckGoActivity
import com.duckduckgo.common.ui.viewbinding.viewBinding
import com.duckduckgo.common.utils.edgetoedge.EdgeToEdgeHandler
import com.duckduckgo.di.scopes.ActivityScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@InjectWith(ActivityScope::class)
class BackupActivity : DuckDuckGoActivity() {

    @Inject
    lateinit var backupManager: BackupManager

    @Inject
    lateinit var edgeToEdgeHandler: EdgeToEdgeHandler

    private val binding: ActivityBackupBinding by viewBinding()

    private var pendingPassword: String = ""

    private val createDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@registerForActivityResult
        runTask(R.string.backupDone) {
            val output = contentResolver.openOutputStream(uri, "wt") ?: return@runTask false
            output.use { backupManager.writeBackup(it, pendingPassword) }
        }
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        confirmRestore {
            askPassword(confirm = false) { password ->
                runTask(R.string.backupRestoreDone) {
                    val input = contentResolver.openInputStream(uri) ?: return@runTask false
                    input.use { backupManager.readBackup(it, password) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableTransparentEdgeToEdge()
        setContentView(binding.root)
        setupToolbar(binding.includeToolbar.toolbar)

        edgeToEdgeHandler.applyHorizontalSystemBarInsets(binding.root)
        edgeToEdgeHandler.applyStatusBarInsets(binding.includeToolbar.appBarLayout)
        edgeToEdgeHandler.applyNavigationBarInsets(binding.contentScrollView, drawBehindGestureNav = true)

        binding.backupLocalExport.setClickListener {
            askPassword(confirm = true) { password ->
                pendingPassword = password
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                createDocument.launch("duckduckgo-backup-$stamp.bak")
            }
        }
        binding.backupLocalRestore.setClickListener { openDocument.launch(arrayOf("*/*")) }
        binding.backupWebDavServer.setClickListener { showWebDavDialog() }
        binding.backupWebDavUpload.setClickListener { webDavUpload() }
        binding.backupWebDavDownload.setClickListener { webDavDownload() }
        renderWebDav()
    }

    private fun renderWebDav() {
        val url = backupManager.webDavConfig().url
        binding.backupWebDavServer.setSecondaryText(url.ifEmpty { getString(R.string.backupWebDavNotSet) })
    }

    private fun webDavUpload() {
        if (!requireWebDav()) return
        askPassword(confirm = true) { password ->
            runTask(R.string.backupDone) {
                val buffer = ByteArrayOutputStream()
                backupManager.writeBackup(buffer, password) && backupManager.webDavUpload(buffer.toByteArray())
            }
        }
    }

    private fun webDavDownload() {
        if (!requireWebDav()) return
        confirmRestore {
            askPassword(confirm = false) { password ->
                runTask(R.string.backupRestoreDone) {
                    val data = backupManager.webDavDownload() ?: return@runTask false
                    backupManager.readBackup(ByteArrayInputStream(data), password)
                }
            }
        }
    }

    private fun requireWebDav(): Boolean {
        if (backupManager.isWebDavConfigured()) return true
        Toast.makeText(this, R.string.backupWebDavNotSet, Toast.LENGTH_LONG).show()
        return false
    }

    private fun runTask(
        @StringRes successMessage: Int,
        task: suspend () -> Boolean,
    ) {
        Toast.makeText(this, R.string.backupWorking, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val success = withContext(Dispatchers.IO) { runCatching { task() }.getOrDefault(false) }
            Toast.makeText(this@BackupActivity, if (success) successMessage else R.string.backupFailed, Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmRestore(onConfirmed: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.backupConfirmTitle)
            .setMessage(R.string.backupConfirmMessage)
            .setPositiveButton(R.string.backupRestoreAction) { _, _ -> onConfirmed() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askPassword(
        confirm: Boolean,
        onOk: (String) -> Unit,
    ) {
        val input = EditText(this).apply {
            setSingleLine()
            setHint(R.string.backupPasswordHint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val again = if (confirm) {
            EditText(this).apply {
                setSingleLine()
                setHint(R.string.backupPasswordAgainHint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        } else {
            null
        }
        val padding = resources.getDimensionPixelSize(com.duckduckgo.mobile.android.R.dimen.keyline_5)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            addView(input)
            again?.let { addView(it) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.backupPasswordTitle)
            .setMessage(if (confirm) R.string.backupPasswordSetMessage else R.string.backupPasswordEnterMessage)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val password = input.text.toString()
                if (again != null && (password.isEmpty() || password != again.text.toString())) {
                    Toast.makeText(this, R.string.backupPasswordMismatch, Toast.LENGTH_LONG).show()
                } else {
                    onOk(password)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showWebDavDialog() {
        val config = backupManager.webDavConfig()
        val urlInput = EditText(this).apply {
            setSingleLine()
            setHint(R.string.backupWebDavUrlHint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(config.url)
        }
        val userInput = EditText(this).apply {
            setSingleLine()
            setHint(R.string.backupWebDavUserHint)
            setText(config.user)
        }
        val passwordInput = EditText(this).apply {
            setSingleLine()
            setHint(R.string.backupWebDavPasswordHint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(config.password)
        }
        val padding = resources.getDimensionPixelSize(com.duckduckgo.mobile.android.R.dimen.keyline_5)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            addView(urlInput)
            addView(userInput)
            addView(passwordInput)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.backupWebDavServer)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                backupManager.saveWebDavConfig(
                    BackupManager.WebDavConfig(urlInput.text.toString(), userInput.text.toString(), passwordInput.text.toString()),
                )
                renderWebDav()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
