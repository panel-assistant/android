package io.panelassistant.android.control

/**
 * Back / Recents global navigation. Android forbids an app from injecting these from the sandbox, so
 * there are exactly two routes: root key injection, or an enabled accessibility service.
 *
 * The profile selects the preferred route, not the only route. A failed preferred action falls through
 * to the other live capability, covering stale profile assumptions and a temporarily unbound service.
 *
 * Both calls block on a `su`/binder round-trip — invoke from a background thread (the command
 * thread is fine; the overlay button offloads to a worker).
 */
object NavActions {

    fun back(appCanSu: Boolean, allowSuFallback: Boolean = true): Boolean =
        InteractiveController(canSu = appCanSu, allowSuFallback = allowSuFallback).back()

    fun recents(appCanSu: Boolean, allowSuFallback: Boolean = true): Boolean =
        InteractiveController(canSu = appCanSu, allowSuFallback = allowSuFallback).recents()

    fun tap(appCanSu: Boolean, x: Float, y: Float, allowSuFallback: Boolean = true): Boolean =
        InteractiveController(canSu = appCanSu, allowSuFallback = allowSuFallback).tap(x, y)

    /** Replay a tap from the swipe-reveal strip over another app: accessibility first when connected,
     *  then a single root attempt, never sending twice. */
    fun replayStripTap(appCanSu: Boolean, x: Float, y: Float, allowSuFallback: Boolean = true): Boolean =
        InteractiveController(canSu = appCanSu, allowSuFallback = allowSuFallback)
            .replayStripTapWithRoute(x, y) != null
}
