package io.panelassistant.android.util

/** Decide whether a Companion release updates the installed version. */
object ComponentUpdater {
    /**
     * True when [targetVersion] should be applied over [installed]: either [force] is set, or the target
     * parses as strictly newer. [installedNormalize] strips any non-version suffix (e.g. the Companion's
     * `-minimal`) from the installed version before comparison; identity by default. Malformed versions compare as not newer.
     */
    fun isUpdate(
        targetVersion: String,
        installed: String,
        force: Boolean = false,
        installedNormalize: (String) -> String = { it },
    ): Boolean = force || UpdateChecker.compareCompanionVersions(targetVersion, installedNormalize(installed))?.let { it > 0 } == true
}
