package io.panelassistant.android

import io.panelassistant.android.control.BuiltinDashboard

/**
 * A visit to Android's network settings from the waiting-for-network screen. A locked kiosk pulls the
 * dashboard back over any other app within one poll, so for the visit the page counts as an
 * administration surface ([KioskAdminUi]). The owner is published before the page starts, as the Portal
 * rename's is, so no poll lands in the gap.
 *
 * The visit belongs to the dashboard activity owner that opened it, and ends when that activity comes
 * back, when the network arrives, or when [io.panelassistant.android.control.BuiltinDashboard] releases or
 * replaces the owner: an activity that is gone can never return over the page, so its visit must not
 * keep the exemption. Pure Kotlin, like the controller that reads it.
 */
internal object NetworkSettingsVisit {
    private val kioskOwner = Any()
    private var owner = 0L

    @Synchronized fun visiting(owner: Long): Boolean = owner != 0L && this.owner == owner

    /** [start] opens the page and returns what it opened, or null when nothing would start. Only the live
     *  dashboard activity gets the exemption: a replaced one still shows its screen until it is destroyed,
     *  and a visit it began could never be ended by either owner's release. */
    fun visit(owner: Long, start: () -> String?): String? {
        BuiltinDashboard.admitNetworkSettingsVisit(owner)
        return start().also { if (it == null) ended(owner) }
    }

    /** Called by [BuiltinDashboard] under its lock, once it has checked that [owner] is live. */
    @Synchronized internal fun begin(owner: Long) {
        this.owner = owner
        KioskAdminUi.setVisible(kioskOwner, true)
    }

    @Synchronized fun ended(owner: Long) {
        if (owner == 0L || this.owner != owner) return
        this.owner = 0L
        KioskAdminUi.setVisible(kioskOwner, false)
    }
}
