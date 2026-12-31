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
 * Stops init's `hapaneld_helper` service only when this can account, in init's own mount view, for every
 * file init 8.1 reads (root `*.rc`, the system, vendor, odm and product `etc/init` directories, and every
 * import from them), none of them but the deleted provisioner's exact 131-byte `/data/local` registration
 * (and identical siblings such as `.rc.new`) names the service, and init reports it `restarting`, so no
 * process of it runs. When init already reports the service `stopped`, it returns at once without scanning
 * the init files. Anything it cannot account for leaves the service alone: an `ro.boot.init_rc`, a
 * linked directory, a quoted or escaped import, an import whose property it cannot resolve as init would,
 * or one that resolves to an existing file outside that list. Another definition may be a working helper.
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
        # Already stopped on an earlier start this boot: no need to scan every init file.
        [ "${dollar}(getprop init.svc.hapaneld_helper)" = stopped ] && exit 0
        # From here, a configuration this cannot account for in full leaves the service alone (exit 0).
        # Android 8.1 init reads only ro.boot.init_rc when that is set.
        [ -z "${dollar}(getprop ro.boot.init_rc)" ] || exit 0
        # A linked directory would resolve outside init's view from this shell.
        for dir in system system/etc system/etc/init vendor vendor/etc vendor/etc/init odm odm/etc odm/etc/init product product/etc product/etc/init; do
          [ ! -L "${dollar}init_root/${dollar}dir" ] || exit 0
        done
        rc_files() {
          for rc in "${dollar}init_root"/*.rc; do [ -f "${dollar}rc" ] && [ ! -L "${dollar}rc" ] && printf '%s\n' "${dollar}rc"; done
          for dir in system vendor odm product; do
            [ ! -d "${dollar}init_root/${dollar}dir/etc/init" ] || find "${dollar}init_root/${dollar}dir/etc/init" -type f || return 1
          done
        }
        files=${dollar}(rc_files) || exit 1
        [ -n "${dollar}files" ] || exit 1
        # Any other file naming the service, quoted, escaped or split across lines, may define it first.
        for rc in ${dollar}files; do
          case "${dollar}rc" in "${dollar}registration"|"${dollar}registration"?*) continue ;; esac
          text=${dollar}(tr -d ' \t\r\n\\"'"'" < "${dollar}rc") || exit 1
          case "${dollar}text" in *hapaneld_helper*) exit 0 ;; esac
        done
        # Every import must be one plain path, and resolve to a file listed above, a scanned directory or nothing.
        all=${dollar}(for rc in ${dollar}files; do cat "${dollar}rc" || exit 1; echo; done) || exit 1
        # init's tokeniser reads a carriage return as a separator or, after a backslash, a continuation: not modelled here.
        case "${dollar}all" in *"${dollar}(printf '\r')"*) exit 0 ;; esac
        # Comments end at the line's end, continuation or not, so they go before lines are joined.
        joined=${dollar}(printf '%s\n' "${dollar}all" | sed -E 's/(^|[[:space:]])#.*${dollar}//' | sed -e ':a' -e '/\\${dollar}/{N;s/\\\n[[:space:]]*//;ba' -e '}') || exit 1
        loose=${dollar}(printf '%s\n' "${dollar}joined" | tr -d '\\"'"'" | grep -c -E '^[[:space:]]*import([[:space:]]|${dollar})')
        imports=${dollar}(printf '%s\n' "${dollar}joined" | grep -E '^[[:space:]]*import[[:space:]]+[^[:space:]\\"'"'"']+[[:space:]]*${dollar}')
        [ "${dollar}loose" = "${dollar}(printf '%s\n' "${dollar}imports" | grep -c import)" ] || exit 0
        expand() {
          rest=${dollar}1; out=
          while :; do
            case "${dollar}rest" in *'${dollar}'*) ;; *) break ;; esac
            out=${dollar}out${dollar}{rest%%'${dollar}'*}; rest=${dollar}{rest#*'${dollar}'}
            case "${dollar}rest" in '{'*'}'*) ;; *) return 1 ;; esac
            name=${dollar}{rest#'{'}; name=${dollar}{name%%'}'*}; rest=${dollar}{rest#*'}'}
            case "${dollar}name" in ''|*[!A-Za-z0-9._-]*) return 1 ;; esac
            out=${dollar}out${dollar}(getprop "${dollar}name")
          done
          out=${dollar}out${dollar}rest
          case "${dollar}out" in /*) printf '%s\n' "${dollar}out" ;; *) printf '/%s\n' "${dollar}out" ;; esac
        }
        nl='
        '
        printf '%s\n' "${dollar}imports" | while read -r _ target; do
          [ -n "${dollar}target" ] || continue
          target=${dollar}(expand "${dollar}target") || exit 3
          case "${dollar}target" in *//*|*/./*|*/.|*/../*|*/..) exit 3 ;; esac
          absent "${dollar}init_root${dollar}target" && continue
          case "${dollar}target" in /system/etc/init|/vendor/etc/init|/odm/etc/init|/product/etc/init) continue ;; esac
          case "${dollar}nl${dollar}files${dollar}nl" in *"${dollar}nl${dollar}init_root${dollar}target${dollar}nl"*) ;; *) exit 3 ;; esac
        done || exit 0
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
 * Runs [stop] off the caller's thread at most once per process after the bundled helper is confirmed serving,
 * until it reports the service settled. Only one run is in flight at a time, so startup never waits on the
 * root script. A helper replaced in this process ([BundledHelperInstaller.Result.INSTALLED]) re-arms it,
 * including when a check is already running, so the check runs again behind the new helper.
 */
internal class LeftoverBootServiceLatch(
    private val dispatch: (Runnable) -> Unit = ::startLeftoverBootServiceThread,
    private val stop: () -> Boolean,
) {
    private var settled = false
    private var running = false
    private var rearmed = false

    fun afterCheck(result: BundledHelperInstaller.Result) {
        val shouldStart = synchronized(this) {
            when (result) {
                BundledHelperInstaller.Result.INSTALLED -> {
                    settled = false
                    if (running) rearmed = true
                }
                BundledHelperInstaller.Result.ALREADY_CURRENT -> Unit
                else -> return
            }
            if (settled || running) {
                false
            } else {
                running = true
                rearmed = false
                true
            }
        }
        if (!shouldStart) return
        var dispatched = false
        try {
            dispatch(Runnable { runLoop() })
            dispatched = true
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not start leftover helper service check; retrying on the next check", failure)
        } finally {
            if (!dispatched) synchronized(this) {
                running = false
                rearmed = false
            }
        }
    }

    private fun runLoop() {
        while (true) {
            var ok = false
            var completed = false
            var again = false
            try {
                ok = try {
                    stop()
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "leftover helper service check threw; retrying on the next check", failure)
                    false
                }
                completed = true
            } finally {
                again = synchronized(this) {
                    if (!completed) {
                        running = false
                        rearmed = false
                        false
                    } else if (rearmed) {
                        rearmed = false
                        true
                    } else {
                        settled = ok
                        running = false
                        false
                    }
                }
            }
            if (!again) return
        }
    }
}

private fun startLeftoverBootServiceThread(task: Runnable) {
    Thread(task, "ha-paneld-leftover-boot-service").apply { isDaemon = true }.start()
}

/** The app's one latch, run by [BundledHelperInstaller.ensureCurrent]. */
internal val leftoverBootService = LeftoverBootServiceLatch {
    stopLeftoverBootService(Su::rootKnownUnusable, Su::available) {
        Su.runSingleAttempt(leftoverBootServiceStopCommand(), STOP_TIMEOUT_MS)
    }.also { settled ->
        if (!settled) Log.w(TAG, "init's leftover helper service not confirmed stopped; retrying on the next check")
    }
}
