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

package com.duckduckgo.privacy.dashboard.impl.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.http.SslCertificate
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.duckduckgo.app.global.model.Site
import com.duckduckgo.app.statistics.pixels.Pixel
import com.duckduckgo.app.tabs.BrowserNav
import com.duckduckgo.app.tabs.model.TabRepository
import com.duckduckgo.autoconsent.api.AutoconsentNav
import com.duckduckgo.brokensite.api.ReportFlow
import com.duckduckgo.codegen.annotations.ContributeToActivityStarter
import com.duckduckgo.codegen.annotations.InjectWith
import com.duckduckgo.common.ui.DuckDuckGoActivity
import com.duckduckgo.common.ui.viewbinding.viewBinding
import com.duckduckgo.common.utils.edgetoedge.EdgeToEdgeHandler
import com.duckduckgo.di.scopes.ActivityScope
import com.duckduckgo.feedback.api.FeedbackScreenNoParams
import com.duckduckgo.navigation.api.GlobalActivityStarter
import com.duckduckgo.navigation.api.getActivityParams
import com.duckduckgo.privacy.dashboard.api.ui.DashboardOpener
import com.duckduckgo.privacy.dashboard.api.ui.PrivacyDashboardHybridScreenParams
import com.duckduckgo.privacy.dashboard.api.ui.PrivacyDashboardHybridScreenParams.BrokenSiteForm
import com.duckduckgo.privacy.dashboard.api.ui.PrivacyDashboardHybridScreenParams.PrivacyDashboardPrimaryScreen
import com.duckduckgo.privacy.dashboard.api.ui.PrivacyDashboardHybridScreenParams.PrivacyDashboardToggleReportScreen
import com.duckduckgo.privacy.dashboard.api.ui.PrivacyDashboardHybridScreenResult
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.duckduckgo.privacy.dashboard.impl.databinding.ActivityPrivacyHybridDashboardBinding
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.FetchToggleData
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.GoBack
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.LaunchAppFeedback
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.LaunchToggleReport
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.OpenSettings
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardHybridViewModel.Command.OpenURL
import com.duckduckgo.privacy.dashboard.impl.ui.PrivacyDashboardRenderer.InitialScreen
import java.security.MessageDigest
import java.text.DateFormat
import com.duckduckgo.privacy.dashboard.impl.R
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@InjectWith(ActivityScope::class)
@ContributeToActivityStarter(PrivacyDashboardHybridScreenParams::class)
class PrivacyDashboardHybridActivity : DuckDuckGoActivity() {

    @Inject
    lateinit var repository: TabRepository

    @Inject
    lateinit var pixel: Pixel

    @Inject
    lateinit var rendererFactory: PrivacyDashboardRendererFactory

    @Inject
    lateinit var autoconsentNav: AutoconsentNav

    @Inject
    lateinit var browserNav: BrowserNav

    @Inject
    lateinit var globalActivityStarter: GlobalActivityStarter

    @Inject
    lateinit var edgeToEdgeHandler: EdgeToEdgeHandler

    private val binding: ActivityPrivacyHybridDashboardBinding by viewBinding()

    private val webView
        get() = binding.privacyDashboardWebview

    private val dashboardRenderer by lazy {
        rendererFactory.createRenderer(
            RendererViewHolder.WebviewRenderer(
                holder = webView,
                onPrivacyProtectionSettingChanged = { userChangedValues -> if (userChangedValues) finish() },
                onPrivacyProtectionsClicked = { payload ->
                    viewModel.onPrivacyProtectionsClicked(payload, dashboardOpenedFromCustomTab())
                },
                onUrlClicked = { payload ->
                    viewModel.onUrlClicked(payload)
                },
                onOpenSettings = { payload ->
                    viewModel.onOpenSettings(payload)
                },
                onClose = { this@PrivacyDashboardHybridActivity.finish() },
                onShowNativeFeedback = {
                    viewModel.launchAppFeedbackFlow()
                    finish()
                },
                onSubmitBrokenSiteReport = { payload ->
                    val reportFlow = when (val params = params) {
                        is BrokenSiteForm -> {
                            when (params.reportFlow) {
                                BrokenSiteForm.BrokenSiteFormReportFlow.MENU -> ReportFlow.MENU
                                BrokenSiteForm.BrokenSiteFormReportFlow.RELOAD_THREE_TIMES_WITHIN_20_SECONDS ->
                                    ReportFlow.RELOAD_THREE_TIMES_WITHIN_20_SECONDS
                            }
                        }
                        else -> ReportFlow.DASHBOARD
                    }

                    val opener = when (reportFlow) {
                        ReportFlow.MENU -> DashboardOpener.MENU
                        ReportFlow.RELOAD_THREE_TIMES_WITHIN_20_SECONDS -> DashboardOpener.RELOAD_THREE_TIMES_WITHIN_20_SECONDS
                        else -> DashboardOpener.DASHBOARD
                    }

                    viewModel.onSubmitBrokenSiteReport(payload, reportFlow, opener)
                    setResult(PrivacyDashboardHybridScreenResult.REPORT_SUBMITTED)
                    finish()
                },
                onGetToggleReportOptions = { viewModel.onGetToggleReportOptions() },
                onSendToggleReport = {
                    val opener = params?.opener ?: DashboardOpener.DASHBOARD
                    viewModel.onSubmitToggleReport(opener)
                },
                onRejectToggleReport = {
                    viewModel.onToggleReportPromptDismissed()
                    this@PrivacyDashboardHybridActivity.finish()
                },
                onSeeWhatIsSent = {},
                onReportBrokenSiteShown = {
                    val opener = when (val params = params) {
                        is BrokenSiteForm -> {
                            when (params.reportFlow) {
                                BrokenSiteForm.BrokenSiteFormReportFlow.MENU -> DashboardOpener.MENU
                                BrokenSiteForm.BrokenSiteFormReportFlow.RELOAD_THREE_TIMES_WITHIN_20_SECONDS ->
                                    DashboardOpener.RELOAD_THREE_TIMES_WITHIN_20_SECONDS
                            }
                        }
                        else -> DashboardOpener.DASHBOARD
                    }
                    viewModel.onReportBrokenSiteShown(opener)
                },
            ),
        )
    }

    private val viewModel: PrivacyDashboardHybridViewModel by bindViewModel()

    private var currentSite: Site? = null

    private val params: PrivacyDashboardHybridScreenParams?
        get() = intent.getActivityParams(PrivacyDashboardHybridScreenParams::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableTransparentEdgeToEdge()
        setContentView(binding.root)
        configureEdgeToEdgeInsets()
        configureWebView()
        binding.siteCertificateButton.setOnClickListener { showCertificate() }
        binding.siteCookiesButton.setOnClickListener { showCookies() }

        val initialScreen = when (params) {
            is PrivacyDashboardPrimaryScreen, null -> InitialScreen.PRIMARY
            is BrokenSiteForm -> InitialScreen.BREAKAGE_FORM
            is PrivacyDashboardToggleReportScreen -> InitialScreen.TOGGLE_REPORT
        }

        val toggleOpener = params?.opener ?: DashboardOpener.NONE

        dashboardRenderer.loadDashboard(webView, initialScreen, toggleOpener)
        configureObservers()
    }

    private fun configureEdgeToEdgeInsets() {
        edgeToEdgeHandler.applyStatusBarAndHorizontalInsets(binding.root)
        // Keep the web content clear of the navigation bar rather than drawing behind the gesture nav.
        edgeToEdgeHandler.applyNavigationBarInsets(binding.webViewContainer, drawBehindGestureNav = false)
    }

    private fun configureObservers() {
        repository.retrieveSiteData(params!!.tabId).observe(
            this,
        ) {
            currentSite = it
            viewModel.onSiteChanged(it)
        }

        lifecycleScope.launch {
            viewModel.commands()
                .flowWithLifecycle(lifecycle, STARTED)
                .collectLatest { processCommands(it) }
        }
    }

    private fun processCommands(it: Command) {
        when (it) {
            is LaunchAppFeedback -> {
                globalActivityStarter.startIntent(this, FeedbackScreenNoParams)?.let { startActivity(it) }
            }
            is FetchToggleData -> fetchToggleData(it.toggleData)
            is LaunchToggleReport -> {
                params?.tabId?.let { tabId ->
                    globalActivityStarter.startIntent(this, PrivacyDashboardToggleReportScreen(tabId, opener = DashboardOpener.DASHBOARD))
                        ?.let { startActivity(it) }
                }
            }
            is OpenURL -> openUrl(it.url)
            is OpenSettings -> openSettings(it.target)
            GoBack -> {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        }
    }

    private fun showCertificate() {
        val certificate = currentSite?.certificate
        showInfoDialog(R.string.dashboardViewCertificate, certificate?.let { describeCertificate(it) } ?: getString(R.string.dashboardNoCertificate))
    }

    private fun describeCertificate(certificate: SslCertificate): String {
        val dateFormat = DateFormat.getDateTimeInstance()
        val builder = StringBuilder()
        builder.append(getString(R.string.dashboardCertIssuedTo)).append('\n')
        builder.append(describeName(certificate.issuedTo.cName, certificate.issuedTo.oName)).append("\n\n")
        builder.append(getString(R.string.dashboardCertIssuedBy)).append('\n')
        builder.append(describeName(certificate.issuedBy.cName, certificate.issuedBy.oName)).append("\n\n")
        certificate.validNotBeforeDate?.let {
            builder.append(getString(R.string.dashboardCertValidFrom)).append('\n').append(dateFormat.format(it)).append("\n\n")
        }
        certificate.validNotAfterDate?.let {
            builder.append(getString(R.string.dashboardCertValidUntil)).append('\n').append(dateFormat.format(it)).append("\n\n")
        }
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) certificate.x509Certificate else null)?.let {
            val digest = MessageDigest.getInstance("SHA-256").digest(it.encoded)
            builder.append(getString(R.string.dashboardCertFingerprint)).append('\n')
            builder.append(digest.joinToString(":") { byte -> "%02X".format(byte) })
        }
        return builder.toString().trim()
    }

    private fun describeName(
        commonName: String?,
        organization: String?,
    ): String = listOfNotNull(commonName, organization).filter { it.isNotBlank() }.joinToString("\n")

    private fun showCookies() {
        val url = currentSite?.url
        val cookies = url?.let { CookieManager.getInstance().getCookie(it) }.orEmpty()
        val text = cookies.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .ifEmpty { getString(R.string.dashboardNoCookies) }
        showInfoDialog(R.string.dashboardViewCookies, text)
    }

    private fun showInfoDialog(
        title: Int,
        text: String,
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton(R.string.dashboardCopy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(getString(title), text))
                Toast.makeText(this, R.string.dashboardCopied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.dashboardClose, null)
            .show()
            .findViewById<android.widget.TextView>(android.R.id.message)
            ?.setTextIsSelectable(true)
    }

    private fun fetchToggleData(data: String) {
        webView.post {
            webView.evaluateJavascript(
                "javascript:window.onGetToggleReportOptionsResponse($data);",
                null,
            )
        }
    }

    private fun openUrl(url: String) {
        startActivity(browserNav.openInNewTab(this, url))
        finish()
    }

    private fun openSettings(target: String) {
        if (target == "cpm") {
            startActivity(autoconsentNav.openAutoconsentSettings(this))
        } else {
            finish()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        with(webView.settings) {
            builtInZoomControls = false
            javaScriptEnabled = true
        }

        webView.webViewClient = object : WebViewClient() {
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                url: String?,
            ): Boolean {
                return false
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                return false
            }

            override fun onPageFinished(
                view: WebView?,
                url: String?,
            ) {
                super.onPageFinished(view, url)
                configViewStateObserver()
            }
        }
    }

    private fun configViewStateObserver() {
        lifecycleScope.launch {
            viewModel.viewState()
                .flowWithLifecycle(lifecycle, STARTED)
                .collectLatest {
                    if (it == null) return@collectLatest
                    binding.loadingIndicator.hide()
                    dashboardRenderer.render(it)
                }
        }
    }

    override fun onBackPressed() {
        if (params is PrivacyDashboardToggleReportScreen) {
            viewModel.onToggleReportPromptDismissed()
        }
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun dashboardOpenedFromCustomTab(): Boolean {
        return params?.tabId?.startsWith("CustomTab-") ?: false
    }
}
