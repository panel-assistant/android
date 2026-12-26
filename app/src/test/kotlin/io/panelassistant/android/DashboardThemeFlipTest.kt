package io.panelassistant.android

import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.util.DashboardTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** An Ambient panel's dashboard when the room's light changes: the page on screen flips, and only a page that cannot is rebuilt. */
class DashboardThemeFlipTest {
    private var answer: String? = "true"
    private val rig = DashboardRendererRig(
        DashboardRendererRig.SIGNED_IN + mapOf(
            "dashboard_entity_learning" to true, "device_local_setup_ever_completed" to true,
            "dashboard_theme" to DashboardTheme.AMBIENT, "auto_brightness" to true, "dashboard_theme_ambient_dark" to true,
        ),
        entityGateScope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        }),
    )
    private val page = RecordingWebView("$HA/lovelace/0", answerScripts = true, answer = { answer })
    private val rebuilds get() = page.calls.count { it == "destroy" }
    private val flips get() = page.calls.count { it == "evaluateJavascript" }

    init {
        rig.show(page)
        rig.admitted()
        rig.set("builtAuthOwner", rig.config.haAuthSnapshot().stableOwner())
        rig.set("dashboardThemePolicy", rig.config.dashboardTheme)
        rig.set("dashboardThemeSignature", DashboardTheme.DARK)
        BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.DARK)
        rig.phase = RendererPhase.CONNECTED
        page.calls.clear()
    }

    @After fun release() = rig.close()

    private fun roomTurnsLight() {
        rig.config.setDashboardAmbientDark(false)
        rig.relaunch(null)
    }

    @Test fun aConnectedPageFlipsWithoutARebuildOrANotice() {
        roomTurnsLight()
        rig.relaunch(null)
        assertEquals("one flip, and nothing more once it is taken", 1, flips)
        assertEquals(0, rebuilds)
        assertEquals(emptyList<String>(), rig.reloadNotices)
        assertEquals("the service is told, so it asks no more", DashboardTheme.LIGHT, BuiltinDashboard.appliedThemeSignature)
    }

    @Test fun aPageThatDoesNotTakeTheFlipIsRebuilt() {
        answer = "false"
        roomTurnsLight()
        rig.relaunch(null)
        assertEquals(1, rebuilds)
        assertEquals("the owner is told why the page went", listOf(THEME_RELOAD_REASON), rig.reloadNotices)
    }

    @Test fun aPageThatIsNotConnectedIsRebuilt() {
        rig.phase = RendererPhase.LOADING
        roomTurnsLight()
        assertEquals(0, flips)
        assertEquals(1, rebuilds)
    }

    @Test fun aRoomWithNoVerdictHandsThePageBackThroughARebuild() {
        rig.config.edit { putBoolean("auto_brightness", false) }
        rig.relaunch(null)
        assertEquals(0, flips)
        assertEquals(1, rebuilds)
    }
}
