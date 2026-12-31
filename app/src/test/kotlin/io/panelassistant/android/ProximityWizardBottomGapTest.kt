package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import io.panelassistant.android.testsupport.UiViews
import io.panelassistant.android.testsupport.UiViewsRunner
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * In the proximity wizard, the 20 dp visual gap below Cancel and the primary button must remain visually
 * identical while forwarding presses in that gap to the visible enabled button directly above the touch.
 */
@RunWith(UiViewsRunner::class)
class ProximityWizardBottomGapTest {
    private lateinit var root: LinearLayout
    private lateinit var actions: LinearLayout
    private lateinit var cancel: Button
    private lateinit var primary: Button
    private var cancelClicks = 0
    private var primaryClicks = 0
    private var cancelPressed = false
    private var primaryPressed = false

    // Geometry mirrors the 480x480 density=1.0 panel measurements (buttons y 400..460, gap 460..480).
    private val screenWidth = 480
    private val screenHeight = 480
    private val buttonHeight = 60

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        UiViews.startWith(PanelContext())
        Looper.beginMainLooperTest()
        SystemClock.beginSensorTest()
        cancelClicks = 0
        primaryClicks = 0
        cancelPressed = false
        primaryPressed = false

        val wizard = ProximityWizardActivity()
        val specField = ProximityWizardActivity::class.java.getDeclaredField("layoutSpec").apply { isAccessible = true }
        specField.set(wizard, proximityWizardLayoutSpec(screenWidth, screenHeight))
        val buildUi = ProximityWizardActivity::class.java.getDeclaredMethod("buildUi").apply { isAccessible = true }
        buildUi.invoke(wizard)

        val content = requireNotNull(UiViews.contentViewOf(wizard)) as NavbarSwipeFrame
        root = UiViews.childrenOf(content).filterIsInstance<LinearLayout>().single()
        actions = UiViews.childrenOf(root).last() as LinearLayout
        val buttons = UiViews.childrenOf(actions).filterIsInstance<Button>()
        assertEquals("actions row holds Cancel and primary buttons", 2, buttons.size)
        cancel = buttons[0]
        primary = buttons[1]

        cancel.setOnClickListener { cancelClicks++ }
        primary.setOnClickListener { primaryClicks++ }
        installButtonTouchModel(cancel) { cancelPressed = it }
        installButtonTouchModel(primary) { primaryPressed = it }

        layoutWizard(cancelVisible = true, primaryVisible = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After fun tearDown() {
        SystemClock.endSensorTest()
        Looper.endMainLooperTest()
        Dispatchers.resetMain()
    }

    /** Visual layout invariants: buttons sit at the exact same vertical position with a 20 dp bottom gap. */
    @Test fun visualGeometryAndGapBelowButtonsAreUnchanged() {
        val rootPad = UiViews.paddingOf(root)
        val actionsPad = UiViews.paddingOf(actions)
        assertEquals("left inset stays 24 dp", 24, rootPad.left)
        assertEquals("right inset stays 24 dp", 24, rootPad.right)
        assertEquals("top gap above buttons stays 16 dp", 16, actionsPad.top)
        assertEquals("total gap below buttons stays 20 dp", 20, rootPad.bottom + actionsPad.bottom)
        assertEquals("buttons stay at screen y 400..460", 400, screenTopOf(primary))
        assertEquals("buttons end 20 dp above bottom edge", 460, screenBottomOf(primary))
    }

    /** A press in the 20 dp gap under primary or cancel presses the button directly above it. */
    @Test fun pressInGapUnderButtonsPressesTheButtonAboveIt() {
        // Touch landing 8 dp below the button bottom (y = 468 on a 480 px screen).
        tapScreen(x = 300f, y = 468f)
        assertEquals("press in bottom gap under primary presses primary", 1, primaryClicks)
        assertEquals("cancel is not pressed", 0, cancelClicks)

        // Very bottom edge (y = 479) under cancel presses cancel.
        tapScreen(x = 90f, y = 479f)
        assertEquals("press in bottom gap under cancel presses cancel", 1, cancelClicks)
        assertEquals("primary is not pressed again", 1, primaryClicks)

        // Press in the 12 dp horizontal gap between cancel (24..174) and primary (186..456) presses neither.
        tapScreen(x = 180f, y = 468f)
        assertEquals("horizontal gap between buttons must not press cancel", 1, cancelClicks)
        assertEquals("horizontal gap between buttons must not press primary", 1, primaryClicks)

        // Press in the 16 dp gap above the buttons (y = 392) presses neither.
        tapScreen(x = 300f, y = 392f)
        assertEquals("gap above buttons must not press primary", 1, primaryClicks)
        assertEquals("gap above buttons must not press cancel", 1, cancelClicks)
    }

    /** Hidden (GONE) or disabled buttons do not receive presses from the gap below them. */
    @Test fun hiddenAndDisabledButtonsIgnoreGapPresses() {
        // Terminal Done stage: cancel is GONE, only primary (Done) is visible.
        cancel.visibility = View.GONE
        layoutWizard(cancelVisible = false, primaryVisible = true)

        tapScreen(x = 300f, y = 468f)
        assertEquals("Done button answers from the gap below it", 1, primaryClicks)
        assertEquals("hidden cancel button must not answer", 0, cancelClicks)

        // Disabled primary (e.g. awaiting reading or saving) ignores gap presses.
        primary.isEnabled = false
        tapScreen(x = 300f, y = 468f)
        assertEquals("disabled button must not answer from the gap", 1, primaryClicks)
    }

    /** Swipe-up cancellation (ACTION_CANCEL) and dragging off the button do not trigger a click. */
    @Test fun cancelledOrDraggedOffGapPressDoesNotClick() {
        // Swipe up starting in the gap: NavbarSwipeFrame steals and delivers ACTION_CANCEL.
        assertTrue(dispatchScreenEvent(MotionEvent.ACTION_DOWN, 300f, 468f))
        assertTrue("button shows pressed feedback on touch-down in the gap", primaryPressed)
        dispatchScreenEvent(MotionEvent.ACTION_CANCEL, 300f, 440f)
        assertFalse("ACTION_CANCEL clears pressed state", primaryPressed)
        assertEquals("stolen swipe must not click the button", 0, primaryClicks)

        // Press in gap under primary, then slide sideways off primary into cancel's column before lifting.
        assertTrue(dispatchScreenEvent(MotionEvent.ACTION_DOWN, 300f, 468f))
        dispatchScreenEvent(MotionEvent.ACTION_MOVE, 90f, 468f)
        dispatchScreenEvent(MotionEvent.ACTION_UP, 90f, 468f)
        assertEquals("sliding sideways off button must cancel click", 0, primaryClicks)
        assertEquals("cancel must not click either", 0, cancelClicks)

        // Press in gap under primary, then slide above the button before lifting.
        assertTrue(dispatchScreenEvent(MotionEvent.ACTION_DOWN, 300f, 468f))
        dispatchScreenEvent(MotionEvent.ACTION_MOVE, 300f, 385f)
        dispatchScreenEvent(MotionEvent.ACTION_UP, 300f, 385f)
        assertEquals("sliding above button must cancel click", 0, primaryClicks)

        // Press in gap under primary, then slide up onto the button itself and lift: clicks primary.
        assertTrue(dispatchScreenEvent(MotionEvent.ACTION_DOWN, 300f, 468f))
        dispatchScreenEvent(MotionEvent.ACTION_MOVE, 300f, 430f)
        dispatchScreenEvent(MotionEvent.ACTION_UP, 300f, 430f)
        assertEquals("sliding from gap onto button and lifting clicks button", 1, primaryClicks)
    }

    // --- helpers ---

    private fun layoutWizard(cancelVisible: Boolean, primaryVisible: Boolean) {
        val rootPad = UiViews.paddingOf(root)
        val actionsPad = UiViews.paddingOf(actions)
        val actionsLeft = rootPad.left
        val actionsRight = screenWidth - rootPad.right
        val actionsWidth = actionsRight - actionsLeft
        val actionsHeight = actionsPad.top + buttonHeight + actionsPad.bottom
        val actionsBottom = screenHeight - rootPad.bottom
        val actionsTop = actionsBottom - actionsHeight

        UiViews.setBounds(root, 0, 0, screenWidth, screenHeight)
        UiViews.setBounds(actions, actionsLeft, actionsTop, actionsRight, actionsBottom)

        val buttonTop = actionsPad.top
        val buttonBottom = buttonTop + buttonHeight
        if (cancelVisible && primaryVisible) {
            // weight 1.0 vs 1.8 with 12 dp leftMargin on primary inside 432 dp width -> 150 + 12 + 270
            UiViews.setBounds(cancel, 0, buttonTop, 150, buttonBottom)
            UiViews.setBounds(primary, 162, buttonTop, actionsWidth, buttonBottom)
        } else if (primaryVisible) {
            UiViews.setBounds(cancel, 0, 0, 0, 0)
            UiViews.setBounds(primary, 12, buttonTop, actionsWidth, buttonBottom)
        } else {
            UiViews.setBounds(cancel, 0, buttonTop, actionsWidth, buttonBottom)
            UiViews.setBounds(primary, 0, 0, 0, 0)
        }
    }

    private fun screenTopOf(button: View): Int = UiViews.boundsOf(actions).top + UiViews.boundsOf(button).top
    private fun screenBottomOf(button: View): Int = UiViews.boundsOf(actions).top + UiViews.boundsOf(button).bottom

    private fun tapScreen(x: Float, y: Float) {
        val handled = dispatchScreenEvent(MotionEvent.ACTION_DOWN, x, y)
        if (handled) dispatchScreenEvent(MotionEvent.ACTION_UP, x, y)
    }

    /** Deliver a screen-space event to the actions row only if the point lands inside actions' real bounds. */
    private fun dispatchScreenEvent(action: Int, screenX: Float, screenY: Float): Boolean {
        val b = UiViews.boundsOf(actions)
        if (action == MotionEvent.ACTION_DOWN) {
            if (screenX < b.left || screenX >= b.right || screenY < b.top || screenY >= b.bottom) return false
        }
        val localX = screenX - b.left
        val localY = screenY - b.top
        // If DOWN lands directly inside a visible child button, Android delivers to that button; otherwise actions.onTouchEvent.
        if (action == MotionEvent.ACTION_DOWN) {
            for (child in UiViews.childrenOf(actions)) {
                val cb = UiViews.boundsOf(child)
                if (child.visibility == View.VISIBLE &&
                    localX >= cb.left && localX < cb.right && localY >= cb.top && localY < cb.bottom
                ) {
                    return child.dispatchTouchEvent(UiViews.motionEvent(action, localX - cb.left, localY - cb.top, screenX, screenY))
                }
            }
        }
        return actions.onTouchEvent(UiViews.motionEvent(action, localX, localY, screenX, screenY))
    }

    /** Realistic Android Button touch state machine: clicks only when DOWN and UP both stay inside button bounds. */
    private fun installButtonTouchModel(button: Button, onPressed: (Boolean) -> Unit) {
        var held = false
        UiViews.setTouchDispatcher(button) { ev ->
            if (!button.isEnabled) return@setTouchDispatcher true
            val inside = ev.x >= 0f && ev.x < button.width && ev.y >= 0f && ev.y < button.height
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    held = inside
                    onPressed(held)
                    held
                }
                MotionEvent.ACTION_MOVE -> {
                    if (held && !inside) {
                        held = false
                        onPressed(false)
                    }
                    held
                }
                MotionEvent.ACTION_UP -> {
                    val fire = held && inside
                    held = false
                    onPressed(false)
                    if (fire) button.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    held = false
                    onPressed(false)
                    true
                }
                else -> held
            }
        }
    }

    private class PanelContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "io.panelassistant.android"

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply {
                density = 1f
                widthPixels = 480
                heightPixels = 480
            }

            override fun getConfiguration() = Configuration().apply {
                screenWidthDp = 480
                screenHeightDp = 480
                fontScale = 1f
                locale = Locale.ENGLISH
            }
        }
    }
}
