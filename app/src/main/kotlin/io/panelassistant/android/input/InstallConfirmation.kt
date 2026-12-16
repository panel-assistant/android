package io.panelassistant.android.input

/**
 * Which button on Android's install confirmation the accessibility service may press: the positive button
 * of the installer that shows this app's own update, found by view id because its label is translated.
 */
internal object InstallConfirmation {
    /**
     * AOSP's alert-dialog positive button, and the older installer layout's own Install button. A renamed
     * installer (Google's `com.google.android.packageinstaller` on Android 9) keeps AOSP's resource ids.
     */
    fun buttonIds(installer: String): List<String> =
        listOf("android:id/button1", "$installer:id/ok_button", "com.android.packageinstaller:id/ok_button").distinct()

    /**
     * Press only while this app's own update waits in [awaitingInstaller], only in that installer's window,
     * only when the window names this app ([appLabel], exactly as Android shows it, among [texts]), and only
     * an enabled Install button. An installer can show another app's confirmation while this app's waits;
     * that window names the other app and is never pressed.
     */
    fun shouldPress(
        awaitingInstaller: String?,
        windowPackage: String?,
        viewId: String?,
        enabled: Boolean,
        texts: List<CharSequence?>,
        appLabel: String,
    ): Boolean =
        awaitingInstaller != null && windowPackage == awaitingInstaller && enabled &&
            viewId != null && viewId in buttonIds(awaitingInstaller) &&
            appLabel.isNotBlank() && texts.any { it?.toString()?.trim() == appLabel }

    /**
     * Whether the active window the service would read is the awaited installer's, and the very window the
     * event came from: a prompt that has just been covered by another app's window is neither read nor logged.
     */
    fun isAwaitedWindow(awaitingInstaller: String, windowPackage: String?, eventWindowId: Int, rootWindowId: Int): Boolean =
        windowPackage == awaitingInstaller && eventWindowId == rootWindowId

    /** One Install button found on the prompt: its view id, whether it is enabled, and [shouldPress]'s verdict. */
    data class Button(val id: String, val enabled: Boolean, val pressable: Boolean)

    /**
     * Click the first pressable button. Null when [click] accepted it; otherwise what was declined and why,
     * a refused click included, for the session's failure line. Ids only, never a window's text.
     */
    fun pressFirst(buttons: List<Button>, click: (Button) -> Boolean): List<String>? {
        val declined = mutableListOf<String>()
        for (button in buttons) {
            if (!button.pressable) {
                declined += "${button.id} enabled=${button.enabled}"
                continue
            }
            if (click(button)) return null
            declined += "${button.id} click refused"
            break
        }
        return declined
    }
}
