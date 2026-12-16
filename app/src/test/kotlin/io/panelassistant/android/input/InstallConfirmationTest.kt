package io.panelassistant.android.input

import org.junit.Assert.assertEquals
import org.junit.Test

class InstallConfirmationTest {
    private val installer = "com.android.packageinstaller"
    private val label = "Panel Assistant"
    private val renamed = "com.google.android.packageinstaller"

    private fun press(
        awaiting: String? = installer,
        window: String? = installer,
        id: String? = "android:id/button1",
        enabled: Boolean = true,
        texts: List<CharSequence?> = listOf("Panel Assistant", "Do you want to install an update to this existing app?"),
    ) = InstallConfirmation.shouldPress(awaiting, window, id, enabled, texts, label)

    @Test fun onlyTheEnabledInstallButtonOfThisAppsOwnConfirmationIsPressed() {
        val cases = listOf(
            // This app's own update waits in this installer, and the window names this app: either layout.
            press() to true,
            press(id = "$installer:id/ok_button") to true,
            // A renamed installer (Google's on Android 9, measured on an API 28 image) keeps AOSP's resource ids.
            press(awaiting = renamed, window = renamed, id = "com.android.packageinstaller:id/ok_button") to true,
            press(awaiting = renamed, window = renamed, id = "com.android.packageinstaller:id/cancel_button") to false,
            // Still disabled just after the window opened: wait for a later event.
            press(enabled = false) to false,
            // Cancel, or any other button.
            press(id = "android:id/button2") to false,
            press(id = null) to false,
            // Another app's window, even one with a positive button.
            press(window = "com.example.other") to false,
            // Nothing of this app's is waiting: press nothing, whatever is on screen.
            press(awaiting = null) to false,
            // The same installer confirming another app while this app's update waits.
            press(texts = listOf("Other App", "Do you want to install this app?")) to false,
            // A name that only contains this app's, and a window that names no app.
            press(texts = listOf("Panel Assistant Pro")) to false,
            press(texts = emptyList()) to false,
        )
        cases.forEachIndexed { index, (actual, expected) -> assertEquals("case $index", expected, actual) }
    }

    @Test fun onlyTheAwaitedInstallersOwnEventWindowIsRead() {
        assertEquals(true, InstallConfirmation.isAwaitedWindow(renamed, renamed, eventWindowId = 7, rootWindowId = 7))
        // Another app's window has become active since the installer's event.
        assertEquals(false, InstallConfirmation.isAwaitedWindow(renamed, "com.example.other", eventWindowId = 7, rootWindowId = 9))
        // The installer, but not the window the event came from.
        assertEquals(false, InstallConfirmation.isAwaitedWindow(renamed, renamed, eventWindowId = 7, rootWindowId = 9))
        // The event's window id, but the active root belongs to another package.
        assertEquals(false, InstallConfirmation.isAwaitedWindow(renamed, "com.example.other", eventWindowId = 7, rootWindowId = 7))
        assertEquals(false, InstallConfirmation.isAwaitedWindow(renamed, null, eventWindowId = 7, rootWindowId = 7))
    }

    @Test fun aRefusedClickIsReportedNotSwallowed() {
        val off = InstallConfirmation.Button("android:id/button1", enabled = false, pressable = false)
        val ok = InstallConfirmation.Button("com.android.packageinstaller:id/ok_button", enabled = true, pressable = true)
        val clicked = mutableListOf<String>()
        assertEquals(null, InstallConfirmation.pressFirst(listOf(off, ok)) { clicked += it.id; true })
        assertEquals(listOf(ok.id), clicked)
        assertEquals(
            listOf("android:id/button1 enabled=false", "com.android.packageinstaller:id/ok_button click refused"),
            InstallConfirmation.pressFirst(listOf(off, ok)) { false },
        )
        assertEquals(listOf("android:id/button1 enabled=false"), InstallConfirmation.pressFirst(listOf(off)) { true })
        assertEquals(emptyList<String>(), InstallConfirmation.pressFirst(emptyList()) { true })
    }
}
