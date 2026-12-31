package io.panelassistant.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.util.LocalAdminEndpoint
import io.panelassistant.android.util.LocalAdminReadiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read SQLite-backed Activity state without running the read on Android's looper. */
internal suspend fun <T> readActivityStateOffMain(read: () -> T): T =
    withContext(Dispatchers.IO) { read() }

/**
 * In-app config screen: a WebView onto the local config page (127.0.0.1:8888). Panels are usually
 * kiosks with no browser installed, so an `ACTION_VIEW http://…` intent finds no handler and silently
 * does nothing — this guarantees the config page opens on the panel itself. Cleartext to localhost is
 * permitted by `usesCleartextTraffic` in the manifest.
 *
 * Opened from the built-in dashboard's "App Configuration" sidebar entry, so it carries a top bar with
 * a back control that returns to the dashboard, and it pins the web UI to the panel's own light/dark.
 */
class ConfigActivity : AppCompatActivity() {

    private val maintenanceFence = GuardDbActivityMaintenanceFence()
    private lateinit var web: WebView
    // The external picker stops this Activity, so it needs its own kiosk owner until the result.
    private val pickerOwner = Any()
    private var pendingFile: ValueCallback<Array<Uri>>? = null

    private fun finishPicker(uri: Uri?) {
        val callback = pendingFile
        pendingFile = null
        KioskAdminUi.setVisible(pickerOwner, false)
        callback?.onReceiveValue(uri?.takeIf { it.scheme == "content" }?.let { arrayOf(it) })
    }

    @Deprecated("Activity result for the WebView file input")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == PICK_FILE) finishPicker(if (resultCode == RESULT_OK) data?.data else null)
        else super.onActivityResult(requestCode, resultCode, data)
    }

    private companion object {
        const val PICK_FILE = 1
    }

    private lateinit var readinessPanel: LinearLayout
    private lateinit var readinessMessage: TextView
    private lateinit var readinessProgress: ProgressBar
    private lateinit var retryButton: Button
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val readiness = LocalAdminReadiness(attempts = 10, retryDelayMs = 250L)
    private var readinessJob: Job? = null
    private var pageUrl: String = ""
    private var healthUrl: String = ""
    /** This screen is the setup wizard ([SETUP_WIZARD_PATH]), and whether the person left it. */
    private var setupWizard = false
    private var leftByPerson = false

    /** The person leaves this screen themselves: the setup wizard must not come back on its own after that. */
    private fun leave() {
        markLeftByPerson()
        finish()
    }

    private fun markLeftByPerson() {
        leftByPerson = true
        if (setupWizard) SetupWizardResume.clear()
    }

    override fun onResume() {
        super.onResume()
        if (setupWizard) SetupWizardResume.clear()
    }

    override fun onPause() {
        // Paused without the person leaving: something came over the wizard, most often the built-in renderer
        // relaunched by one of the wizard's own answers. Arming here, before that renderer resumes, lets its
        // setup-question screen bring the wizard straight back (SetupWizardResume).
        if (setupWizard && !leftByPerson) SetupWizardResume.arm()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        io.panelassistant.android.control.OwnScreenForeground.setActivityInFront(
            this,
            isTopResumedActivity && !maintenanceFence.stop(this),
        )
    }

    override fun onStart() {
        super.onStart()
        if (maintenanceFence.stop(this)) return
        KioskAdminUi.setVisible(this, true)
    }

    override fun onStop() {
        KioskAdminUi.setVisible(this, false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (maintenanceFence.stop(this)) return
        KioskAdminUi.setVisible(this, true)
        supportActionBar?.hide()
        web = WebView(this).apply {
            visibility = View.GONE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowContentAccess = false
            settings.allowFileAccess = false
            settings.userAgentString += " PanelAssistantSettings"
            // WebChromeClient supplies Android's standard alert and confirmation dialogs.
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, file: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    if (pendingFile != null) return false
                    pendingFile = file
                    KioskAdminUi.setVisible(pickerOwner, true)
                    try {
                        // Backups and APKs can have vendor-specific or missing MIME types.
                        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        startActivityForResult(pick, PICK_FILE)
                    } catch (failure: RuntimeException) {
                        finishPicker(null)
                        if (failure !is ActivityNotFoundException && failure !is SecurityException) throw failure
                        view.evaluateJavascript("alert(HaI18n.t('shell.file_picker_missing'))", null)
                    }
                    return true
                }
            }
            setDownloadListener { _, _, _, _, _ ->
                evaluateJavascript("alert(HaI18n.t('shell.download.on_panel'))", null)
            }
            webViewClient = SettingsPageClient(
                shown = { NativeLocale.apply(Config(this@ConfigActivity).uiLanguage) },
                close = { finish() },
            )
        }
        readinessMessage = TextView(this).apply {
            setText(R.string.config_service_starting)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            typeface = PanelFont.regular(this@ConfigActivity)
            gravity = Gravity.CENTER
        }
        readinessProgress = ProgressBar(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // the message beneath it says what is under way
        }
        retryButton = Button(this).apply {
            setText(R.string.retry)
            typeface = PanelFont.medium(this@ConfigActivity)
            isAllCaps = false
            isEnabled = false
            setOnClickListener { waitForAdminServer(restartService = true) }
        }
        readinessPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            addView(readinessProgress)
            addView(
                readinessMessage,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 20
                },
            )
            addView(
                retryButton,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 20
                },
            )
        }
        // A top bar with a back arrow → return to the dashboard (finish this activity). Without it there
        // is no obvious way off the config page on a kiosk panel with no visible system nav.
        val bar = Toolbar(this).apply {
            title = getString(applicationInfo.labelRes).ifBlank { "Panel Assistant" }
            subtitle = getString(R.string.settings)
            navigationIcon = androidx.appcompat.content.res.AppCompatResources.getDrawable(
                this@ConfigActivity, R.drawable.ic_toolbar_back,
            )
            navigationContentDescription = getString(R.string.back_to_dashboard)
            setNavigationOnClickListener { leave() }
            // The title and subtitle take the panel's faces where a vendor font replaces Roboto (PanelFont).
            if (PanelFont.bundled) for (i in 0 until childCount) (getChildAt(i) as? TextView)?.let {
                it.typeface = if (it.text == title) PanelFont.medium(this@ConfigActivity) else PanelFont.regular(this@ConfigActivity)
            }
            menu.add(R.string.review_approvals).apply {
                setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_NEVER)
                setOnMenuItemClickListener {
                    showPendingApprovals()
                    true
                }
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(readinessPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setSwipeContentView(root)
        // Optional path (e.g. the sidebar "App Configuration" tap opens /configure); default = the info page.
        val path = intent?.getStringExtra("path")?.takeIf { it.startsWith("/") } ?: "/"
        setupWizard = path == SETUP_WIZARD_PATH
        // Pin the web UI to the panel's own light/dark (the app applies DayNight at process start, so the
        // activity's uiMode reflects the panel's dark_mode/system setting). The :8888 UI honours ?theme=.
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        // ConfigActivity can be entered from the launcher or dashboard during process recovery. Ensure the
        // service is requested, then wait for its actual liveness endpoint instead of racing WebView load.
        activityScope.launch {
            val port = readActivityStateOffMain { Config(applicationContext).httpPort }
            if (!isActive) return@launch
            pageUrl = LocalAdminEndpoint.loopbackUrl(port, LocalAdminEndpoint.withQuery(path, "theme=${if (dark) "dark" else "light"}"))
            healthUrl = LocalAdminEndpoint.loopbackUrl(port, "/health")
            PaneldService.start(this@ConfigActivity, fromVisibleActivity = true)
            waitForAdminServer()
        }
    }

    private fun showPendingApprovals() {
        val pending = LocalApprovalBroker.instance.pending()
        if (pending.isEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.pending_approvals).setMessage(R.string.no_pending_requests)
                .setPositiveButton(R.string.ok, null).show()
            return
        }
        val labels = pending.map {
            getString(R.string.approval_list_item, localizedLabel(it.operation), it.summary, it.peer)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.approve_one_request)
            .setItems(labels) { _, which -> confirmApproval(pending[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmApproval(pending: io.panelassistant.android.security.PendingApproval) {
        AlertDialog.Builder(this)
            .setTitle(localizedLabel(pending.operation))
            .setMessage(getString(R.string.approval_request_detail, pending.summary, pending.peer))
            .setPositiveButton(R.string.approve) { _, _ -> LocalApprovalBroker.instance.approve(pending.id) }
            .setNegativeButton(R.string.deny) { _, _ -> LocalApprovalBroker.instance.deny(pending.id) }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun waitForAdminServer(restartService: Boolean = false) {
        readinessJob?.cancel()
        web.visibility = View.GONE
        readinessPanel.visibility = View.VISIBLE
        readinessProgress.visibility = View.VISIBLE
        // Setting the same text again would have a screen reader say it again.
        val starting = getString(R.string.config_service_starting)
        if (readinessMessage.text.toString() != starting) readinessMessage.text = starting
        retryButton.isEnabled = false
        retryButton.visibility = View.GONE
        if (restartService) {
            // Register the fresh START_STICKY request synchronously while this Activity still owns the
            // main thread. Service teardown deliberately exits the process after cleanup, so an
            // in-process delayed restart could die before it reached ActivityManager.
            stopService(Intent(this, PaneldService::class.java))
            PaneldService.start(this, fromVisibleActivity = true)
        }
        readinessJob = activityScope.launch {
            val ready = withContext(Dispatchers.IO) {
                readiness.await(probe = { LocalAdminReadiness.healthProbe(healthUrl, timeoutMs = 350) })
            }
            if (!isActive) return@launch
            if (ready) {
                readinessPanel.visibility = View.GONE
                web.visibility = View.VISIBLE
                web.loadUrl(pageUrl)
            } else {
                readinessProgress.visibility = View.GONE
                readinessMessage.setText(R.string.config_page_not_opened)
                retryButton.visibility = View.VISIBLE
                retryButton.isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        KioskAdminUi.setVisible(this, false)
        readinessJob?.cancel()
        activityScope.cancel()
        finishPicker(null)
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (maintenanceFence.stop(this)) return
        if (web.canGoBack()) {
            web.goBack()
            return
        }
        markLeftByPerson()
        super.onBackPressed()
    }

}
