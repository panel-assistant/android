package io.panelassistant.android.util

/**
 * An empty helper transaction lock (no pid, or an empty pid file) older than this was left by a writer
 * killed between its mkdir and its pid write: no app caller lets a root transaction shell run longer.
 * The native helper uses the same bound (HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS).
 */
internal const val HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS = LEGACY_TAKEOVER_TIMEOUT_MS / 1_000L

/**
 * Takes the helper transaction lock named by the shell variable `lock`, or exits 75 while another writer
 * may own it: anything but a real lock directory holding at most a plain pid file (the helper's own shape
 * checks), a live numeric holder, a non-numeric pid, an empty lock no older than the bound above, or another
 * reclaim in progress. Ownership and link counts are not checked: only root can create entries in /dev. An abandoned empty lock is reclaimed, and
 * so is a dead numeric holder's unless [reclaimDeadHolder] is false. A reclaim reads and replaces the lock
 * under `flock` on `<lock>.reclaim`, as the native helper does, so two reclaims never both remove it; the
 * kernel drops that flock with its holder. The marker is opened for append and never through a link, so a
 * refused reclaim leaves any entry at that name unchanged. Whole seconds: only an age above the bound is certainly past it.
 */
internal fun helperTransactionLockReleaseShell(): String {
    val d = '$'
    return """
        regular_marker() {
          [ ! -L "${d}lock.reclaim" ] && { [ ! -e "${d}lock.reclaim" ] || [ -f "${d}lock.reclaim" ]; }
        }
        # The release child can outlive the recorded shell. Keep its removal under the reclaim flock.
        release_helper_lock() {
          regular_marker || return 1
          (
            flock -x 9 || exit 1
            [ "${d}(cat "${d}lock/pid" 2>/dev/null)" = "${d}${d}" ] || exit 1
            rm -f "${d}lock/pid" && rmdir "${d}lock"
          ) 9>>"${d}lock.reclaim"
        }
    """.trimIndent()
}

internal fun helperTransactionLockAcquireShell(reclaimDeadHolder: Boolean = true): String {
    val d = '$'
    val numericHolder = if (reclaimDeadHolder) "[ ! -d \"/proc/${d}holder\" ] || exit 75" else "exit 75"
    return """
        ${helperTransactionLockReleaseShell().replace("\n", "\n        ")}
        regular_marker && command -v flock >/dev/null 2>&1 && { ( : ) 9>>"${d}lock.reclaim"; } 2>/dev/null || exit 75
        if mkdir "${d}lock" 2>/dev/null; then
          echo ${d}${d} > "${d}lock/pid" || { rm -rf "${d}lock"; exit 75; }
        else
          (
            flock -n -x 9 || exit 75
            [ -d "${d}lock" ] && [ ! -L "${d}lock" ] || exit 75
            # A normal release and fresh mkdir can race a reclaim. Pin this directory until removal.
            cd "${d}lock" || exit 75
            for entry in "${d}lock"/* "${d}lock"/.[!.]* "${d}lock"/..?*; do
              [ "${d}entry" = "${d}lock/pid" ] && continue
              if [ -e "${d}entry" ] || [ -L "${d}entry" ]; then exit 75; fi
            done
            if [ -e "${d}lock/pid" ] || [ -L "${d}lock/pid" ]; then
              [ -f "${d}lock/pid" ] && [ ! -L "${d}lock/pid" ] || exit 75
            fi
            holder=${d}(cat "${d}lock/pid" 2>/dev/null || true)
            case "${d}holder" in
              *[!0-9]*) exit 75 ;;
              '')
                [ ! -s "${d}lock/pid" ] || exit 75
                made=${d}(stat -c %Y "${d}lock" 2>/dev/null || toybox stat -c %Y "${d}lock" 2>/dev/null)
                now=${d}(date +%s)
                case "${d}made:${d}now" in *[!0-9:]*|:*|*:) exit 75 ;; esac
                [ ${d}((now - made)) -gt $HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS ] || exit 75
                ;;
              *) $numericHolder ;;
            esac
            [ . -ef "${d}lock" ] || exit 75
            rm -rf "${d}lock" 2>/dev/null || exit 75
            mkdir "${d}lock" 2>/dev/null || exit 75
            echo ${d}${d} > "${d}lock/pid" || { rm -rf "${d}lock"; exit 75; }
          ) 9>>"${d}lock.reclaim" || exit 75
        fi
    """.trimIndent().replace("\n", "\n        ") // keeps the enclosing script's common indent
}
