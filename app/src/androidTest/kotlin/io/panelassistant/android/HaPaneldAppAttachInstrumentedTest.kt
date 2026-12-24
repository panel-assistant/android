package io.panelassistant.android

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.control.RemoteDebugSecurityAuthorityStore
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.control.Su
import io.panelassistant.android.dashboard.HistoricalCatalogFixture
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.GuardDbProcessAdmission
import io.panelassistant.android.util.guardDbTerminalRetirementStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Android creates an app's providers after attaching its Application and before Application.onCreate. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class HaPaneldAppAttachInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext

    @Test fun providerStartupObservesGuardAdmissionAndSealedEpoch() {
        val empty = panelContext("empty")
        val saved = panelContext("saved")
        try {
            File(saved.noBackupFilesDir, "guard-db-maintenance.v1").writeText("not a maintenance record")
            val store = RemoteDebugSecurityAuthorityStore(saved.noBackupFilesDir, nextEpoch = { SEALED_EPOCH })
            assertEquals("fixture: transition saved", SEALED_EPOCH, store.publishTransition()?.epoch)
            assertTrue("fixture: debug-off record saved", store.publishHardened(SEALED_EPOCH))

            val (withoutRecords, withRecords) = keepingProcessState { stateAfterAttaching(empty) to stateAfterAttaching(saved) }

            assertEquals("a panel with no saved records starts normally", Seen(true, null), withoutRecords)
            assertFalse("a provider must find the database fenced", withRecords.ordinaryMutationsAllowed)
            assertEquals("a provider must find the saved debug-off epoch", SEALED_EPOCH, withRecords.debugOffEpoch)
        } finally {
            listOf(empty, saved).forEach { it.filesDir.parentFile!!.deleteRecursively() }
        }
    }

    private data class Seen(val ordinaryMutationsAllowed: Boolean, val debugOffEpoch: Long?)

    private fun processState() = Seen(
        GuardDbProcessAdmission.ordinaryMutationsAllowed(),
        RemoteDebugSecurityTransitionGate.debugOffAuthorityEpoch(),
    )

    /** Attaches the real application to [base], as Android does before it creates the first provider. */
    private fun stateAfterAttaching(base: Context): Seen {
        Instrumentation.newApplication(HaPaneldApp::class.java, base)
        return processState()
    }

    private fun panelContext(name: String): Context =
        object : ContextWrapper(HistoricalCatalogFixture.isolatedContext(target, "application-attach-$name")) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(filesDir.parentFile, "no_backup").apply { mkdirs() }
        }.also { it.filesDir.parentFile!!.deleteRecursively() }

    /**
     * Attaching replaces what this process loaded when it started, and the other core tests share the process,
     * so each part is put back afterwards. Main-thread callbacks and gated debug changes wait meanwhile; a
     * background thread of a running service could briefly see the fence and skip work. The remaining attach
     * steps keep their first value for the process or write only to the borrowed directory.
     */
    private fun <T> keepingProcessState(action: () -> T): T {
        val config by lazy { Config(target.applicationContext) }
        // A throw on the main thread would end the whole test process, so it is carried back to this one.
        var outcome: Result<T>? = null
        instrumentation.runOnMainSync {
            outcome = runCatching {
                RemoteDebugSecurityTransitionGate.withLock {
                    val before = processState()
                    val sentinel = GuardDbProcessAdmission.current()
                    try {
                        action()
                    } finally {
                        GuardDbProcessAdmission.update(sentinel)
                        GuardDbProcessAdmission.updateTerminalRetirement(guardDbTerminalRetirementStore(target).load())
                        RemoteDebugSecurityTransitionGate.install(target.noBackupFilesDir)
                        Su.installBootHistory(target.noBackupFilesDir)
                        HaServerTrust.setSource { config.haTrustBinding() }
                        assertEquals("the process keeps its own state", before, processState())
                    }
                }
            }
        }
        return outcome!!.getOrThrow()
    }

    private companion object {
        const val SEALED_EPOCH = 0x1122334455667788L
    }
}
