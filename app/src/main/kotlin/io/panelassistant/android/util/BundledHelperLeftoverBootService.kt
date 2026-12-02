package io.panelassistant.android.util

import android.util.Log
import io.panelassistant.android.control.Su

/*
 * init's service for the deleted provisioner's rc. That rc names this app's own /data/local helper, which
 * init cannot exec (the nosuid /data mount refuses its su transition), so init retries it every 5 s for the
 * whole boot: one fork and one SELinux denial each time, up to 17,280 a day per panel. The fresh install
 * stops it after a reboot; a panel whose app was updated in place, with its helper still serving, never
 * reaches the fresh install, so this stops it there too, once per app process.
 */

private const val TAG = "ha-paneld/helper-migrate"
private const val STOP_TIMEOUT_MS = 30_000L

/**
 * Stops init's `hapaneld_helper` service only when, in init's own mount view, every rc file that defines
 * it is exactly the deleted provisioner's 131-byte `/data/local` registration (identical siblings such as
 * `.rc.new` allowed) and init reports it `restarting`, so no process of it runs. init reads the rc files at
 * its root and in the system, vendor, odm and product `etc/init` directories, plus whatever they import;
 * an import that resolves anywhere else could define the service out of sight, so it leaves the service
 * alone, as does any other definition, which may be the working helper's own boot service.
 *
 * Exits 0 when there is nothing (more) to do: stopped, already stopped, running, or not ours to stop.
 * Exits non-zero when it could not tell (init's view or state unreadable) or the stop was not confirmed,
 * so the caller tries again later.
 */
internal fun leftoverBootServiceStopCommand(filesystemRoot: String = ""): String {
    require(filesystemRoot.isEmpty() ||
        (filesystemRoot.startsWith("/") && !filesystemRoot.endsWith("/") &&
            SAFE_ABSOLUTE_PATH.matches(filesystemRoot) &&
            filesystemRoot.split('/').none { it == ".." }))
    val dollar = '$'
    return """
        root=$filesystemRoot
        # The su shell may have its own mount namespace: only init's view says what init reads.
        init_root=${dollar}root/proc/1/root
        registration=${dollar}init_root/system/etc/init/hapaneld-helper.rc
        absent() { [ ! -e "${dollar}1" ] && [ ! -L "${dollar}1" ]; }
        getprop() { "${dollar}root/system/bin/getprop" "${dollar}1" 2>/dev/null; }
        [ -d "${dollar}init_root/system/etc/init" ] || exit 1
        absent "${dollar}registration" && exit 0
        rc_files() {
          for rc in "${dollar}init_root"/*.rc; do [ -f "${dollar}rc" ] && printf '%s\n' "${dollar}rc"; done
          for dir in system vendor odm product; do
            [ ! -d "${dollar}init_root/${dollar}dir/etc/init" ] || find "${dollar}init_root/${dollar}dir/etc/init" -type f || return 1
          done
        }
        files=${dollar}(rc_files) || exit 1
        [ -n "${dollar}files" ] || exit 1
        # grep exits 1 for no match and 2 for an unreadable file: only the second is a reason to retry.
        imports=${dollar}(grep -h -E '^[[:space:]]*import[[:space:]]' ${dollar}files; [ ${dollar}? -le 1 ]) || exit 1
        expand() {
          path=${dollar}1
          while :; do
            case "${dollar}path" in *'${dollar}{'*'}'*) ;; *) break ;; esac
            name=${dollar}{path#*'${dollar}{'}; name=${dollar}{name%%'}'*}
            path="${dollar}{path%%'${dollar}{'*}${dollar}(getprop "${dollar}name")${dollar}{path#*'}'}"
          done
          case "${dollar}path" in /*) printf '%s\n' "${dollar}path" ;; *) printf '/%s\n' "${dollar}path" ;; esac
        }
        printf '%s\n' "${dollar}imports" | while read -r _ target _; do
          [ -n "${dollar}target" ] || continue
          target=${dollar}(expand "${dollar}target")
          case "${dollar}target" in
            */..|*/../*) exit 3 ;;
            /system/etc/init|/system/etc/init/*|/vendor/etc/init|/vendor/etc/init/*) ;;
            /odm/etc/init|/odm/etc/init/*|/product/etc/init|/product/etc/init/*) ;;
            /*/*) exit 3 ;;
          esac
        done || exit 0
        defining=${dollar}(grep -l -E '^[[:space:]]*service[[:space:]]+hapaneld_helper([[:space:]]|${dollar})' ${dollar}files; [ ${dollar}? -le 1 ]) || exit 1
        for rc in ${dollar}defining; do
          case "${dollar}rc" in "${dollar}registration"|"${dollar}registration"?*) ;; *) exit 0 ;; esac
        done
        for rc in "${dollar}registration" "${dollar}registration"?*; do
          absent "${dollar}rc" && continue
          # stat does not follow a link, so a link to the right bytes reads 777 and is left alone.
          meta=${dollar}(stat -c '%u:%g:%a:%h:%s' "${dollar}rc" 2>/dev/null || toybox stat -c '%u:%g:%a:%h:%s' "${dollar}rc" 2>/dev/null) || exit 1
          [ "${dollar}meta" = "0:0:644:1:131" ] || exit 0
          hash=${dollar}(sha256sum "${dollar}rc" 2>/dev/null || toybox sha256sum "${dollar}rc" 2>/dev/null) || exit 1
          [ "${dollar}{hash%% *}" = "$PROVISIONED_DATA_LOCAL_REGISTRATION_SHA256" ] || exit 0
        done
        current=${dollar}(getprop init.svc.hapaneld_helper)
        # A fork caught between init's start and the refused exec reads running for a moment.
        if [ "${dollar}current" = running ]; then sleep 1; current=${dollar}(getprop init.svc.hapaneld_helper); fi
        case "${dollar}current" in
          restarting) ;;
          stopped|running) exit 0 ;;
          *) exit 1 ;;
        esac
        "${dollar}root/system/bin/stop" hapaneld_helper >/dev/null 2>&1 || exit 1
        attempt=0
        while [ "${dollar}attempt" -lt 3 ]; do
          [ "${dollar}(getprop init.svc.hapaneld_helper)" = stopped ] && exit 0
          sleep 1; attempt=${dollar}((attempt + 1))
        done
        exit 1
    """.trimIndent()
}

/**
 * Whether the leftover service is settled: true without root at all (nothing this process can do), false
 * when su did not answer this time (it may answer at the next check), else the stop command's verdict.
 */
internal fun stopLeftoverBootService(
    rootKnownUnusable: () -> Boolean,
    rootAnswers: () -> Boolean,
    stop: () -> Boolean,
): Boolean = when {
    rootKnownUnusable() -> true
    !rootAnswers() -> false
    else -> stop()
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

/** The app's one latch, run by [BundledHelperInstaller.ensureCurrent]. */
internal val leftoverBootService = LeftoverBootServiceLatch {
    stopLeftoverBootService(Su::rootKnownUnusable, Su::available) {
        Su.runSingleAttempt(leftoverBootServiceStopCommand(), STOP_TIMEOUT_MS)
    }.also { settled ->
        if (!settled) Log.w(TAG, "init's leftover helper service not confirmed stopped; retrying on the next check")
    }
}
