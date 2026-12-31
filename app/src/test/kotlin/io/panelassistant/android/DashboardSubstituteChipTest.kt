package io.panelassistant.android

import android.os.SystemClock
import android.view.View
import android.view.Gravity
import android.widget.FrameLayout
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.panelassistant.android.assist.MicrophoneMutedChip
import io.panelassistant.android.control.WorkingViews
import io.panelassistant.android.control.WorkingViewsRunner
import io.panelassistant.android.assist.VoiceTimerChip
import io.panelassistant.android.assist.VoiceTimers
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import io.panelassistant.android.testsupport.packagedCatalogues
import io.panelassistant.android.util.DashboardPath
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(WorkingViewsRunner::class)
class DashboardSubstituteChipTest {
    @Test fun `opposite microphone changes before one draw only animate the last state`() {
        val view = DashboardRendererRig.allocate(RecordingNoticeView::class.java).apply {
            host = DashboardRendererRig.allocate(NoticeRoot::class.java).apply { tags = mutableMapOf() }
        }
        val chip = MicrophoneMutedChip::class.java.getDeclaredConstructor(
            CompactNotice::class.java, String::class.java, String::class.java,
        ).apply { isAccessible = true }.newInstance(notice(view), "Muted", "On")
        SystemClock.beginSensorTest()
        try {
            for (muted in listOf(false, true)) {
                view.posts = 0
                chip.show(!muted, announce = true)
                chip.show(muted, announce = true)
                WorkingViews.draw()
                assertEquals(if (muted) "Muted" else "On", view.contentDescription)
                assertEquals("only the last transition may schedule an animation", 1, view.posts)
                checkNotNull(view.next).run()
                SystemClock.advanceSensorTest(1_000)
                assertEquals(if (muted) View.VISIBLE else View.GONE, view.visibility)
            }
        } finally {
            SystemClock.endSensorTest()
        }
    }

    @Test fun `substitute notice keeps configured path literal and clears when no substitute is shown`() {
        // The mockable Android jar cannot construct views. Only framework leaves are stand-ins;
        // DashboardSubstituteChip.update and CompactNotice.show and hide all execute unchanged.
        val view = DashboardRendererRig.allocate(RecordingNoticeView::class.java)
        val notice = notice(view)
        val strings = packagedCatalogues().strings("en")
        val chip = DashboardSubstituteChip::class.java.getDeclaredConstructor(
            CompactNotice::class.java, String::class.java, String::class.java,
        ).apply { isAccessible = true }.newInstance(
            notice, strings.get("shell.dashboard_substitute.title"), strings.get("shell.dashboard_substitute.detail"),
        )
        val substitute = HomeDashboardResolution("/lovelace", HomeDashboardSource.SYSTEM_DEFAULT)

        assertEquals("/missing?x={shown}", DashboardPath.canonical("/missing?x={shown}", preserveRoute = true))
        chip.update("  /missing?x={shown}  ", substitute)

        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(
            "Dashboard not found. This panel cannot open /missing?x={shown}, so it shows /lovelace. Choose a dashboard in Configure → Dashboard.",
            view.contentDescription,
        )
        chip.update("/missing?x={shown}", substitute)
        assertEquals("a screen reader is told once, not on every update", 1, view.announcements)

        chip.update("/lovelace", HomeDashboardResolution("/lovelace", HomeDashboardSource.EXPLICIT))
        assertEquals("an explicitly resolved dashboard needs no notice", View.GONE, view.visibility)
        chip.update("/missing", substitute)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals("a notice that comes back is told again", 2, view.announcements)
        chip.update("/missing", null)
        assertEquals("a missing resolution hides the previous notice", View.GONE, view.visibility)
    }

    @Test fun `the timer chip counts down the next timer while the dashboard shows and leaves with the last one`() {
        var now = 0L
        val timers = VoiceTimers { now }
        val view = DashboardRendererRig.allocate(RecordingNoticeView::class.java)
        val chip = VoiceTimerChip::class.java.getDeclaredConstructor(CompactNotice::class.java, VoiceTimers::class.java)
            .apply { isAccessible = true }.newInstance(notice(view), timers)
        timers.changed = chip::render

        timers.set(listOf(VoiceTimers.Timer(null, 3_700), VoiceTimers.Timer("pasta", 61)))
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals("1:01  +1. pasta", view.contentDescription)
        now += view.delay
        view.next?.run()
        assertEquals("1:00  +1. pasta", view.contentDescription)
        now = 61_000
        view.next?.run()
        assertEquals("1:00:39", view.contentDescription)

        view.next = null
        timers.rest()
        assertEquals("a paused dashboard shows no timer that may since be cancelled", View.GONE, view.visibility)
        chip.render()
        assertEquals("nor does an update already on its way", View.GONE, view.visibility)
        assertEquals("and the count stops", null, view.next)
        timers.changed = chip::render
        chip.render()
        assertEquals("1:00:39", view.contentDescription)
        assertEquals(View.VISIBLE, view.visibility)
        timers.set(emptyList())
        assertEquals(View.GONE, view.visibility)
    }

    private fun notice(view: View): CompactNotice {
        val notice = DashboardRendererRig.allocate(CompactNotice::class.java)
        val mark = DashboardRendererRig.allocate(RecordingMark::class.java).apply {
            params = DashboardRendererRig.allocate(LinearLayout.LayoutParams::class.java)
        }
        fun fill(name: String, value: Any) = CompactNotice::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.set(notice, value)
        fill("view", view)
        fill("title", DashboardRendererRig.allocate(TextView::class.java))
        fill("detail", DashboardRendererRig.allocate(TextView::class.java))
        fill("mark", mark)
        fill("scale", 1f)
        return notice
    }

    @Test fun `held notification buttons stay below bottom notices including notices shown later`() {
        val decor = DashboardRendererRig.allocate(NoticeRoot::class.java).apply { tags = mutableMapOf(); children = mutableListOf() }
        // These are the three bottom positions used by the substitute, network and microphone owners.
        val notices = listOf(Gravity.CENTER_HORIZONTAL, Gravity.END, Gravity.START).map { horizontal ->
            val view = DashboardRendererRig.allocate(RecordingNoticeView::class.java).apply {
                host = decor
                params = DashboardRendererRig.allocate(FrameLayout.LayoutParams::class.java).apply {
                    gravity = Gravity.BOTTOM or horizontal
                    bottomMargin = 12
                }
            }
            val notice = DashboardRendererRig.allocate(CompactNotice::class.java)
            val mark = DashboardRendererRig.allocate(RecordingMark::class.java).apply {
                params = DashboardRendererRig.allocate(LinearLayout.LayoutParams::class.java)
            }
            fun fill(name: String, value: Any) = CompactNotice::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.set(notice, value)
            fill("view", view); fill("title", DashboardRendererRig.allocate(TextView::class.java))
            fill("detail", DashboardRendererRig.allocate(TextView::class.java)); fill("mark", mark); fill("scale", 1f)
            // On the exact base the geometry adapter is absent: leave the old native owner unchanged.
            runCatching { fill("bottomBounds", { 500 to 60 }) }
            view.notice = notice
            decor.children += view
            notice
        }
        val substitute = DashboardSubstituteChip::class.java.getDeclaredConstructor(
            CompactNotice::class.java, String::class.java, String::class.java,
        ).apply { isAccessible = true }.newInstance(notices[0], "Dashboard not found", "{configured} is missing; showing {shown}")
        // A held renderer reports the top of its actual action row, in viewport coordinates.
        val message = HaPaneldV2Protocol.parse("""{"type":"notificationActions","payload":{"bounds":{"top":0.75,"bottom":1}}}""")
        val host = java.lang.reflect.Proxy.newProxyInstance(
            DashboardFrontendBridge.Host::class.java.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
        ) { _, method, args ->
            when (method.name) {
                "rendererCurrent", "routeCurrent" -> true
                "onNotificationActions" -> {
                    @Suppress("UNCHECKED_CAST") val bounds = args[0] as? Pair<Double, Double>
                    clearBottomActions(decor, bounds?.let {
                        (20 + (it.first * 480).toInt())..(20 + (it.second * 480).toInt())
                    })
                    null
                }
                else -> null
            }
        } as DashboardFrontendBridge.Host
        val bridge = DashboardFrontendBridge(DashboardRendererRig.allocate(android.os.Handler::class.java),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), host)
        val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN + ("notifications_enabled" to true)).instance)
        val session = bridge.openDocumentForCreate(config, 1).let { bridge.session!! }
        val receive = DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleHaPaneldV2" }.apply { isAccessible = true }
        receive.invoke(bridge, HaPaneldV2Protocol.Incoming.NotificationRendererReady(true), config, 1L, session, null)
        receive.invoke(bridge, message, config, 1L, session, null)
        substitute.update("/missing", HomeDashboardResolution("/lovelace", HomeDashboardSource.SYSTEM_DEFAULT))
        notices.drop(1).forEach { it.show("Warning") }
        notices.forEachIndexed { index, notice ->
            val params = notice.view.layoutParams as FrameLayout.LayoutParams
            assertEquals(132, params.bottomMargin)
            assertEquals(Gravity.BOTTOM or listOf(Gravity.CENTER_HORIZONTAL, Gravity.END, Gravity.START)[index], params.gravity)
            assertEquals(View.VISIBLE, notice.view.visibility)
        }
        // A resized or more crowded action row moves all three notices without accumulating a gap.
        receive.invoke(bridge, HaPaneldV2Protocol.parse("""{"type":"notificationActions","payload":{"bounds":{"top":0.5833333334,"bottom":1}}}"""), config, 1L, session, null)
        notices.forEach { assertEquals(212, (it.view.layoutParams as FrameLayout.LayoutParams).bottomMargin) }
        receive.invoke(bridge, HaPaneldV2Protocol.parse("""{"type":"notificationActions","payload":{"bounds":{"top":0.1666666667,"bottom":0.4791666667}}}"""), config, 1L, session, null)
        notices.forEach { assertEquals("a top card leaves the bottom notices alone", 12, (it.view.layoutParams as FrameLayout.LayoutParams).bottomMargin) }
        receive.invoke(bridge, message, config, 1L, session, null)
        notices.forEach { assertEquals(132, (it.view.layoutParams as FrameLayout.LayoutParams).bottomMargin) }
        bridge.openDocumentForCreate(config, 1) // Retiring the document restores notices even if JS never sends release.
        notices.forEach { assertEquals(12, (it.view.layoutParams as FrameLayout.LayoutParams).bottomMargin) }
        assertEquals(View.VISIBLE, notices[0].view.visibility)
    }

    private fun clearBottomActions(decor: View, band: IntRange?) {
        // Keep this regression runnable against the exact base: missing coordination behaves as before,
        // so the observable margin assertion (rather than a missing API or compile error) turns red.
        val companion = CompactNotice::class.java.fields.firstOrNull { it.name == "Companion" }?.get(null) ?: return
        companion.javaClass.getDeclaredMethod("clearBottomActions", View::class.java, IntRange::class.java)
            .invoke(companion, decor, band)
    }

    companion object {
        private val compactNoticeKey = runCatching { Class.forName("io.panelassistant.android.R\$id").getField("compact_notice").getInt(null) }.getOrDefault(-1)
    }

    private class NoticeRoot : FrameLayout(android.content.ContextWrapper(null)) {
        lateinit var tags: MutableMap<Int, Any?>
        lateinit var children: MutableList<View>
        override fun setTag(key: Int, value: Any?) { tags[key] = value }
        override fun getTag(key: Int): Any? = tags[key]
        override fun getChildCount(): Int = children.size
        override fun getChildAt(index: Int): View = children[index]
        override fun getLocationOnScreen(position: IntArray) { position[0] = 0; position[1] = 20 }
    }

    private class RecordingNoticeView : LinearLayout(null) {
        private var shownVisibility = View.GONE
        private var description: CharSequence? = null
        var host: NoticeRoot? = null
        var params: FrameLayout.LayoutParams? = null
        var notice: CompactNotice? = null
        var announcements = 0
        var next: Runnable? = null
        var posts = 0
        var delay = 0L
        override fun postDelayed(action: Runnable?, delayMillis: Long): Boolean {
            posts++
            next = action
            delay = delayMillis
            return true
        }
        override fun announceForAccessibility(text: CharSequence?) { announcements++ }
        override fun getLayoutParams(): ViewGroup.LayoutParams? = params
        override fun setLayoutParams(params: ViewGroup.LayoutParams?) { this.params = params as? FrameLayout.LayoutParams }
        override fun getRootView(): View? = host
        override fun getTag(key: Int): Any? = if (key == compactNoticeKey) notice else null
        override fun setVisibility(visibility: Int) { shownVisibility = visibility }
        override fun getVisibility(): Int = shownVisibility
        override fun setContentDescription(contentDescription: CharSequence?) { description = contentDescription }
        override fun getContentDescription(): CharSequence? = description
    }

    private class RecordingMark : ImageView(null) {
        lateinit var params: LinearLayout.LayoutParams
        override fun getLayoutParams(): ViewGroup.LayoutParams = params
    }
}
