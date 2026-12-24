package io.panelassistant.android.util

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfCompileTest {
    private val stored = mutableMapOf<String, Any?>()
    private var installed = 1_000L
    private var quiet = true
    private var data: Pair<Long, Long>? = 2_000L.mib to 3_500L.mib
    private var answer: Boolean? = true
    private var compiles = 0

    private val Long.mib get() = this shl 20

    /** A new instance per check, as after a process restart: only the stored state carries over. */
    private fun check() = SelfCompile(preferences(), { installed }, { quiet }, { data }, { compiles++; answer }).check()

    @Test fun compilesOncePerInstalledUpdate() {
        repeat(3) { check() }
        assertEquals(1, compiles)
        installed = 2_000L
        repeat(3) { check() }
        assertEquals(2, compiles)
    }

    @Test fun waitsForAQuietMomentWithoutSpendingTheAttempt() {
        quiet = false
        check()
        assertEquals(0, compiles)
        quiet = true
        check()
        assertEquals(1, compiles)
    }

    @Test fun leavesAndroidsLowStorageReserveAndRoomToWork() {
        // 3,500 MiB of /data: a 350 MiB reserve plus 100 MiB to work in.
        for (short in listOf(449L.mib to 3_500L.mib, 599L.mib to 64_000L.mib, null)) {
            data = short
            check()
        }
        assertEquals(0, compiles)
        data = 450L.mib to 3_500L.mib
        check()
        assertEquals(1, compiles)
    }

    @Test fun aFailedCompileIsNotRepeatedForTheSameUpdate() {
        answer = false
        repeat(3) { check() }
        assertEquals(1, compiles)
    }

    @Test fun aPanelWithNoRootRouteYetTriesAgain() {
        answer = null
        repeat(2) { check() }
        assertEquals(2, compiles)
        answer = true
        repeat(2) { check() }
        assertEquals(3, compiles)
    }

    @Test fun anUnreadableInstallTimeCompilesNothing() {
        installed = 0L
        check()
        assertEquals(0, compiles)
    }

    private fun preferences(): SharedPreferences = proxy(SharedPreferences::class.java) { name, args ->
        when (name) {
            "getLong" -> stored[args[0]] ?: args[1]
            "edit" -> editor()
            else -> error(name)
        }
    }

    private fun editor(): SharedPreferences.Editor {
        lateinit var editor: SharedPreferences.Editor
        editor = proxy(SharedPreferences.Editor::class.java) { name, args ->
            when (name) {
                "putLong" -> { stored[args[0] as String] = args[1]; editor }
                "remove" -> { stored -= args[0] as String; editor }
                "commit" -> true
                else -> error(name)
            }
        }
        return editor
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type: Class<T>, answer: (String, Array<Any?>) -> Any?): T =
        java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T
}
