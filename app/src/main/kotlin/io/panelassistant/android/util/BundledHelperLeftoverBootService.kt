package io.panelassistant.android.util

/*
 * init's service for the deleted provisioner's rc. That rc names this app's own /data/local helper, which
 * init cannot exec (the nosuid /data mount refuses its su transition), so init retries it every 5 s for the
 * whole boot: one fork and one SELinux denial each time, about 1,400 a day per panel. The fresh install
 * stops it after a reboot; a panel whose app was updated in place, with its helper still serving, never
 * reaches the fresh install, so this stops it there too, once per app process.
 */

/**
 * Stops init's `hapaneld_helper` service only when every rc that could define it is exactly the deleted
 * provisioner's 131-byte `/data/local` registration (an identical `.rc.new`-style copy beside it allowed,
 * no vendor copy) and init reports the service `restarting`, so no process of it runs. Any other rc may be
 * the working helper's own boot service and is never touched. Exits 0 when there is nothing (more) to do,
 * non-zero when the stop could not be confirmed, so the caller tries again later.
 */
internal fun leftoverBootServiceStopCommand(filesystemRoot: String = ""): String {
    require(filesystemRoot.isEmpty() ||
        (filesystemRoot.startsWith("/") && !filesystemRoot.endsWith("/") &&
            SAFE_ABSOLUTE_PATH.matches(filesystemRoot) &&
            filesystemRoot.split('/').none { it == ".." }))
    val dollar = '$'
    return """
        root=$filesystemRoot
        registration=${dollar}root/system/etc/init/hapaneld-helper.rc
        absent() { [ ! -e "${dollar}1" ] && [ ! -L "${dollar}1" ]; }
        absent "${dollar}registration" && exit 0
        for rc in "${dollar}root"/vendor/etc/init/hapaneld-helper.rc*; do absent "${dollar}rc" || exit 0; done
        for rc in "${dollar}registration" "${dollar}registration"?*; do
          absent "${dollar}rc" && continue
          # stat does not follow a link, so a link to the right bytes reads 777 and is left alone.
          meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}rc" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}rc" 2>/dev/null) || exit 0
          [ "${dollar}meta" = "0:0:644:1:131" ] || exit 0
          hash=${dollar}(sha256sum "${dollar}rc" 2>/dev/null || toybox sha256sum "${dollar}rc" 2>/dev/null) || exit 0
          [ "${dollar}{hash%% *}" = "$PROVISIONED_DATA_LOCAL_REGISTRATION_SHA256" ] || exit 0
        done
        state() { "${dollar}root/system/bin/getprop" init.svc.hapaneld_helper 2>/dev/null; }
        current=${dollar}(state)
        # A fork caught between init's start and the refused exec reads running for a moment.
        if [ "${dollar}current" = running ]; then sleep 1; current=${dollar}(state); fi
        [ "${dollar}current" = restarting ] || exit 0
        "${dollar}root/system/bin/stop" hapaneld_helper >/dev/null 2>&1 || exit 1
        attempt=0
        while [ "${dollar}attempt" -lt 3 ]; do
          [ "${dollar}(state)" = stopped ] && exit 0
          sleep 1; attempt=${dollar}((attempt + 1))
        done
        exit 1
    """.trimIndent()
}

/**
 * Runs [stop] at most once per process after the bundled helper is confirmed serving, until it reports
 * the service settled. A helper replaced in this process ([BundledHelperInstaller.Result.INSTALLED]) re-arms
 * it, so the check runs again behind the new helper.
 */
internal class LeftoverBootServiceLatch(private val stop: () -> Boolean) {
    private var settled = false

    @Synchronized
    fun afterCheck(result: BundledHelperInstaller.Result) {
        when (result) {
            BundledHelperInstaller.Result.INSTALLED -> settled = false
            BundledHelperInstaller.Result.ALREADY_CURRENT -> Unit
            else -> return
        }
        if (!settled) settled = stop()
    }
}
