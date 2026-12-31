package io.panelassistant.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.dashboard.SettingsBeforeVersion1
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.security.PendingApproval
import io.panelassistant.android.util.GuardDbMaintenance
import io.panelassistant.android.util.GuardDbMaintenanceClient
import io.panelassistant.android.util.GuardDbProcessAdmission
import java.util.concurrent.Executors

/** The screen to show instead of any other while the database may not be opened, or null when it may. */
private fun screenInsteadOfDatabase(activity: Activity): Class<out Activity>? = when {
    GuardDbProcessAdmission.maintenanceRequired() -> GuardDbMaintenanceActivity::class.java
    SettingsBeforeVersion1.present(activity) -> SettingsBeforeVersion1Activity::class.java
    else -> null
}

/**
 * A redirect from [Activity.onCreate] does not end that Activity's lifecycle: Android may still call
 * onStart/onResume, deliver a new intent, or restore focus before finish completes.  Keep the decision
 * sticky for the whole instance so none of those callbacks can construct Config or a database owner.
 *
 * [stop] is deliberately pure apart from the supplied callback, which lets the lifecycle contract be
 * tested without constructing an Android Activity.
 */
internal class GuardDbActivityMaintenanceFence {
    private var redirected = false

    internal fun stop(maintenanceRequired: Boolean, redirect: () -> Unit): Boolean {
        if (redirected) return true
        if (!maintenanceRequired) return false
        redirected = true
        redirect()
        return true
    }

    fun stop(activity: Activity): Boolean {
        val screen = if (redirected) null else screenInsteadOfDatabase(activity)
        return stop(maintenanceRequired = screen != null) {
            activity.startActivity(
                Intent(activity, screen).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            activity.finish()
        }
    }
}

/** Says why the app has not started on settings from before 1.0. Reads no setting and opens no database. */
class SettingsBeforeVersion1Activity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        val margin = PanelTokens.dp(20, resources.displayMetrics.density)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, margin, margin, margin)
        }
        content.addView(TextView(this).apply {
            setText(R.string.settings_before_version_1)
            textSize = 18f
        })
        // The way out where this app is the home screen and the panel shows no other.
        content.addView(Button(this).apply {
            isAllCaps = false
            setText(R.string.open_app_settings)
            setOnClickListener {
                val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                runCatching { startActivity(page) }.onFailure { Log.w("ha-paneld", "could not open Android's app settings", it) }
            }
        })
        setSwipeContentView(ScrollView(this).apply { addView(content) })
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        io.panelassistant.android.control.OwnScreenForeground.setActivityInFront(this, isTopResumedActivity)
    }
}

/** Native approval surface which never constructs Config, WebView, or a SQLite owner. */
class GuardDbMaintenanceActivity : AppCompatActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var approvals: LinearLayout
    private var drawnApprovals: List<PendingApproval>? = null
    private val refresh = object : Runnable {
        override fun run() {
            refreshState()
            main.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        GuardDbMaintenanceService.start(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            addView(TextView(this@GuardDbMaintenanceActivity).apply {
                setText(R.string.guard_db_activity_label)
                textSize = 22f
            })
            addView(TextView(this@GuardDbMaintenanceActivity).apply {
                setText(R.string.guard_db_do_not_restart)
                textSize = 15f
                setPadding(0, dp(12), 0, dp(12))
            })
            status = TextView(this@GuardDbMaintenanceActivity).apply { setText(R.string.guard_db_reading_journal) }
            addView(status)
            approvals = LinearLayout(this@GuardDbMaintenanceActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(16), 0, 0)
            }
            addView(approvals)
        }
        setSwipeContentView(ScrollView(this).apply { addView(content) })
    }

    override fun onResume() {
        super.onResume()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        io.panelassistant.android.control.OwnScreenForeground.setActivityInFront(this, isTopResumedActivity)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun refreshState() {
        renderApprovals(LocalApprovalBroker.instance.pending())
        worker.execute {
            val probe = GuardDbMaintenance.client.statusProbe()
            main.post {
                status.text = when (probe) {
                    is GuardDbMaintenanceClient.StatusProbe.Valid ->
                        buildString {
                            append(getString(R.string.guard_db_journal_status, probe.status.phase, probe.status.generation))
                            probe.status.outcome?.let { append(getString(R.string.guard_db_outcome, it)) }
                            if (probe.status.overallDeadlineElapsedMs > 0L) {
                                append('\n').append(getString(R.string.guard_db_deadline, probe.status.overallDeadlineElapsedMs))
                                append(getString(R.string.guard_db_forward_deadline, probe.status.forwardDeadlineElapsedMs))
                            }
                        }
                    GuardDbMaintenanceClient.StatusProbe.Unreachable -> getString(R.string.guard_db_unreachable)
                    GuardDbMaintenanceClient.StatusProbe.Malformed -> getString(R.string.guard_db_malformed)
                    GuardDbMaintenanceClient.StatusProbe.Unsupported -> getString(R.string.guard_db_unsupported)
                }
            }
        }
    }

    private fun renderApprovals(pending: List<PendingApproval>) {
        // Read every second: only a changed list is drawn, so a button in it keeps its focus and its press.
        if (pending == drawnApprovals) return
        drawnApprovals = pending
        approvals.removeAllViews()
        approvals.addView(TextView(this).apply {
            setText(if (pending.isEmpty()) R.string.no_pending_physical_approval else R.string.pending_physical_approval)
            textSize = 17f
        })
        pending.forEach { approval ->
            approvals.addView(Button(this).apply {
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                text = getString(
                    R.string.approval_list_item,
                    localizedLabel(approval.operation),
                    approval.summary,
                    approval.peer,
                )
                setOnClickListener { confirm(approval) }
            })
        }
    }

    private fun confirm(approval: PendingApproval) {
        AlertDialog.Builder(this)
            .setTitle(localizedLabel(approval.operation))
            .setMessage(getString(R.string.approval_exact_detail, approval.summary, approval.peer))
            .setPositiveButton(R.string.approve) { _, _ -> LocalApprovalBroker.instance.approve(approval.id) }
            .setNegativeButton(R.string.deny) { _, _ -> LocalApprovalBroker.instance.deny(approval.id) }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun dp(value: Int): Int = PanelTokens.dp(value, resources.displayMetrics.density)
}
