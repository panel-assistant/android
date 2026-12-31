package io.panelassistant.android

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.media.ScriptedAudioManager
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import io.panelassistant.android.control.BacklightScale
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.BrightnessSetting
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.control.NavbarModeApplyStatus
import io.panelassistant.android.control.OwnScreenForeground
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.VolumeController
import io.panelassistant.android.testsupport.UiViews
import io.panelassistant.android.testsupport.UiViewsRunner
import io.panelassistant.android.testsupport.allocateInstance
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.net.JarURLConnection
import java.util.ArrayList
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.w3c.dom.Element

/**
 * Every activity in the manifest that shows a screen suppresses the bottom overlay strip while in front
 * and detects the bottom-edge swipe (plus the accessible "Show navigation bar" button) inside its own
 * view hierarchy. Another app, dialog, or file picker taking the front brings the strip back.
 */
@RunWith(UiViewsRunner::class)
class NavbarOwnScreensTest {
    private val windows = mutableListOf<View>()
    private val tempDir: File = scratchDirectory("navbar-own-screens").toFile()
    private lateinit var controller: NavbarController
    private var dashboardOwner = 0L

    @Before fun setUp() {
        UiViews.startWith(PanelContext())
        Looper.beginMainLooperTest()
        SystemClock.beginSensorTest()
        OwnScreenForeground.reset()
        BuiltinDashboard.setNavbarRevealHandler(null)
        dashboardOwner = BuiltinDashboard.acquireActivityOwner()
        BuiltinDashboard.setActivityForeground(dashboardOwner, false)
        controller = newController()
    }

    @After fun tearDown() {
        controller.cleanup()
        BuiltinDashboard.releaseActivityOwner(dashboardOwner)
        OwnScreenForeground.reset()
        BuiltinDashboard.setNavbarRevealHandler(null)
        SystemClock.endSensorTest()
        Looper.endMainLooperTest()
    }

    /** Every screen-showing activity in the manifest suppresses the strip while resumed and restores it on pause. */
    @Test fun everyManifestActivityControlsStripSuppressionAcrossForegroundTransitions() {
        val manifestActivities = manifestActivityClasses()
        assertTrue("manifest declares app activities", manifestActivities.size >= 9)
        assertTrue(
            "headless exclusion must remain declared in the manifest",
            manifestActivities.contains(CompanionHomeReturnActivity::class.java),
        )

        val app = HaPaneldApp()
        app.onCreate()
        val callbacks = UiViews.lifecycleCallbacksOf(app)

        val applied = controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS)
        assertEquals(NavbarModeApplyStatus.APPLIED, applied.status)
        assertEquals("strip is present when no app activity is in front", 1, windows.size)

        // Headless trampoline leaves the strip untouched.
        val trampoline = allocateInstance(CompanionHomeReturnActivity::class.java)
        callbacks.forEach { it.onActivityResumed(trampoline) }
        drainMain()
        assertEquals("headless trampoline must not withdraw the strip", 1, windows.size)
        callbacks.forEach { it.onActivityPaused(trampoline) }
        drainMain()
        assertEquals(1, windows.size)

        // Every screen-showing activity in the manifest withdraws the strip when in front and restores it when paused
        // (another app, Android dialog, or file picker taking the front).
        val screenActivities = manifestActivities.filterNot { it in HEADLESS_ACTIVITIES }
        for (activityClass in screenActivities) {
            val activity = allocateInstance(activityClass)
            if (activityClass == DashboardActivity::class.java) {
                BuiltinDashboard.setActivityForeground(dashboardOwner, true)
                callbacks.forEach { it.onActivityResumed(activity) }
            } else {
                callbacks.forEach { it.onActivityResumed(activity) }
            }
            drainMain()
            assertEquals(
                "no strip window may cover ${activityClass.simpleName} while it is in front",
                0,
                windows.size,
            )
            if (activityClass != DashboardActivity::class.java) {
                assertFalse(
                    "${activityClass.simpleName} must not mark BuiltinDashboard.foreground (kiosk invariant)",
                    BuiltinDashboard.foreground,
                )
            }

            // Another app, Android dialog, or file picker takes the front.
            if (activityClass == DashboardActivity::class.java) {
                BuiltinDashboard.setActivityForeground(dashboardOwner, false)
                callbacks.forEach { it.onActivityPaused(activity) }
            } else {
                callbacks.forEach { it.onActivityPaused(activity) }
            }
            drainMain()
            assertEquals(
                "strip must return when ${activityClass.simpleName} pauses for another app, dialog, or picker",
                1,
                windows.size,
            )
        }

        // Overlapping intra-app handoff (e.g. Dashboard -> ConfigActivity, Config -> ApprovalPrompt): strip stays absent.
        val config = allocateInstance(ConfigActivity::class.java)
        val approval = allocateInstance(ApprovalPromptActivity::class.java)
        BuiltinDashboard.setActivityForeground(dashboardOwner, true)
        drainMain()
        assertEquals(0, windows.size)
        callbacks.forEach { it.onActivityResumed(config) }
        BuiltinDashboard.setActivityForeground(dashboardOwner, false)
        drainMain()
        assertEquals("strip stays absent across Dashboard -> ConfigActivity handoff", 0, windows.size)
        callbacks.forEach { it.onActivityResumed(approval) }
        callbacks.forEach { it.onActivityPaused(config) }
        drainMain()
        assertEquals("strip stays absent across ConfigActivity -> ApprovalPromptActivity handoff", 0, windows.size)
        callbacks.forEach { it.onActivityPaused(approval) }
        drainMain()
        assertEquals("strip returns once the last app activity pauses", 1, windows.size)

        // Off, Always on, and Native modes remain unaffected by own-activity resume/pause.
        for (mode in listOf(NavbarController.MODE_OFF, NavbarController.MODE_NATIVE)) {
            assertEquals(NavbarModeApplyStatus.APPLIED, controller.applyAsync(mode).get(10, TimeUnit.SECONDS).status)
            assertEquals("$mode shows no windows", 0, windows.size)
            callbacks.forEach { it.onActivityResumed(config) }
            drainMain()
            assertEquals("$mode keeps no windows when activity resumes", 0, windows.size)
            callbacks.forEach { it.onActivityPaused(config) }
            drainMain()
            assertEquals("$mode adds no strip when activity pauses", 0, windows.size)
        }
        assertEquals(
            NavbarModeApplyStatus.APPLIED,
            controller.applyAsync(NavbarController.MODE_ALWAYS).get(10, TimeUnit.SECONDS).status,
        )
        assertEquals("Always on shows the persistent bar", 1, windows.size)
        assertTrue(windows.single() is LinearLayout)
        callbacks.forEach { it.onActivityResumed(config) }
        drainMain()
        assertEquals("Always on keeps its persistent bar on own screens", 1, windows.size)
        callbacks.forEach { it.onActivityPaused(config) }
        drainMain()
        assertEquals("Always on keeps its persistent bar on other apps", 1, windows.size)
    }

    /**
     * Every activity declared in AndroidManifest.xml is audited at bytecode level so a newly added screen
     * activity cannot forget the shared swipe frame.
     */
    @Test fun everyManifestActivityUsesTheSharedSwipeFrameAndHasNoRawSetContentView() {
        val manifestActivities = manifestActivityClasses()
        val rawSetContentViewCalls = mutableListOf<String>()
        val missingSwipeContentView = mutableListOf<String>()
        val missingTopResumed = mutableListOf<String>()
        val headlessCalls = mutableListOf<String>()

        for (activityClass in manifestActivities) {
            val classes = activityAndNestedClasses(activityClass) +
                if (activityClass == DashboardActivity::class.java) listOf(DashboardStatusScreens::class.java) else emptyList()
            val rawCalls = mutableListOf<String>()
            var usesSwipeContentView = false
            for (clazz in classes) {
                scanContentViewCalls(clazz) { owner, name, caller ->
                    if (name == "setContentView" && isActivityType(owner)) {
                        rawCalls += "$caller -> $owner.$name"
                    }
                    if (name == "setSwipeContentView") {
                        usesSwipeContentView = true
                    }
                }
            }
            if (activityClass in HEADLESS_ACTIVITIES) {
                if (rawCalls.isNotEmpty() || usesSwipeContentView) {
                    headlessCalls += "${activityClass.simpleName}: raw=$rawCalls swipe=$usesSwipeContentView"
                }
            } else {
                rawSetContentViewCalls += rawCalls
                if (!usesSwipeContentView) missingSwipeContentView += activityClass.simpleName
                val overridesTopResumed = runCatching {
                    activityClass.getDeclaredMethod("onTopResumedActivityChanged", Boolean::class.javaPrimitiveType)
                }.isSuccess
                if (!overridesTopResumed) missingTopResumed += activityClass.simpleName
            }
        }

        assertEquals("headless activities must never install a content view", emptyList<String>(), headlessCalls)
        assertEquals(
            "every screen activity must install its content view via setSwipeContentView, never raw setContentView",
            emptyList<String>(),
            rawSetContentViewCalls,
        )
        assertEquals(
            "every screen activity in AndroidManifest.xml must install the shared swipe frame",
            emptyList<String>(),
            missingSwipeContentView,
        )
        assertEquals(
            "every screen activity in AndroidManifest.xml must override onTopResumedActivityChanged for API 29+ Overview/dialogs",
            emptyList<String>(),
            missingTopResumed,
        )
    }

    /** The shared swipe frame offers the "show navigation bar" button to switches/screen readers when Swipe reveal is active. */
    @Test fun sharedSwipeFrameOffersShowNavigationBarAccessibilityButton() {
        val applied = controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS)
        assertEquals(NavbarModeApplyStatus.APPLIED, applied.status)
        BuiltinDashboard.setActivityForeground(dashboardOwner, true)
        drainMain()
        assertEquals(0, windows.size)

        val surface = StatusSurface(TestActivity(), dark = true)
        val root = surface.root
        UiViews.setBounds(root, 0, 0, 480, 480)

        val accessibleChildren = ArrayList<View>()
        root.addChildrenForAccessibility(accessibleChildren)
        val showBar = accessibleChildren.firstOrNull { child ->
            val delegate = UiViews.delegateOf(child) ?: return@firstOrNull false
            val info = UiViews.nodeInfo()
            delegate.onInitializeAccessibilityNodeInfo(child, info)
            UiViews.nodeState(info).contentDescription == "text ${R.string.nav_show}"
        }
        assertNotNull("shared swipe frame must expose a 'show navigation bar' accessibility button", showBar)

        val delegate = requireNotNull(UiViews.delegateOf(showBar!!))
        val info = UiViews.nodeInfo()
        delegate.onInitializeAccessibilityNodeInfo(showBar, info)
        val state = UiViews.nodeState(info)
        assertEquals(Button::class.java.name, state.className)
        assertTrue(state.clickable)
        assertTrue(state.clickActionAdded)

        assertTrue(delegate.performAccessibilityAction(showBar, AccessibilityNodeInfo.ACTION_CLICK, null))
        drainMain()
        assertEquals("accessibility click must reveal the navigation bar", 1, windows.size)
        assertTrue(windows.single() is LinearLayout)
        // Accessible reveal keeps the bar up for 30s (ACCESSIBLE_HIDE_MS), not 5s.
        SystemClock.advanceSensorTest(10_000)
        assertEquals("bar stays open past normal 5s hide after accessible click", 1, windows.size)
        SystemClock.advanceSensorTest(21_000)
        assertEquals("bar hides after accessible 30s timeout", 0, windows.size)

        // Nested inside DashboardGestureFrame (e.g. DashboardWebCover): must not duplicate the button.
        val dashboardFrame = DashboardGestureFrame(
            PanelContext(),
            enabled = { BuiltinDashboard.navbarSwipeEnabled },
            onSwipeUp = { BuiltinDashboard.requestNavbarReveal() },
            onShowBar = { BuiltinDashboard.requestNavbarReveal(accessible = true) },
            gesturesEnabled = { true },
            action = { "" },
            onGesture = { _, _ -> },
        )
        dashboardFrame.addView(root)
        val nestedChildren = ArrayList<View>()
        root.addChildrenForAccessibility(nestedChildren)
        assertFalse("nested swipe frame must not duplicate the show-bar button", nestedChildren.contains(showBar))
        dashboardFrame.removeView(root)

        // Off / Always on / Native hide the accessibility button.
        for (mode in listOf(NavbarController.MODE_OFF, NavbarController.MODE_ALWAYS, NavbarController.MODE_NATIVE)) {
            assertEquals(NavbarModeApplyStatus.APPLIED, controller.applyAsync(mode).get(10, TimeUnit.SECONDS).status)
            val offChildren = ArrayList<View>()
            root.addChildrenForAccessibility(offChildren)
            assertFalse("$mode must hide the show-bar accessibility button", offChildren.contains(showBar))
        }
    }

    /** Press, long press, horizontal/downward drags, and pinch pass through untouched; only upward swipe is taken. */
    @Test fun sharedSwipeFramePassesNonSwipeTouchesUnchangedAndTakesOnlyUpwardSwipe() {
        val applied = controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS)
        assertEquals(NavbarModeApplyStatus.APPLIED, applied.status)
        BuiltinDashboard.setActivityForeground(dashboardOwner, true)
        drainMain()

        val root = StatusSurface(TestActivity(), dark = true).root
        UiViews.setBounds(root, 0, 0, 480, 480)

        // 1. Plain press in the bottom 48dp band (y = 460) reaches child unchanged.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        drainMain()
        assertEquals("press must not open the bar", 0, windows.size)

        // 2. Long press (small jitter) in the bottom band reaches child unchanged.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 242f, 456f)))
        SystemClock.advanceSensorTest(600)
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 241f, 457f)))
        drainMain()
        assertEquals("long press must not open the bar", 0, windows.size)

        // 3. Horizontal drag starting in the bottom band reaches child unchanged.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 100f, 460f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 220f, 445f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 260f, 445f)))
        drainMain()
        assertEquals("horizontal drag must not open the bar", 0, windows.size)

        // 4. Downward drag starting in the bottom band reaches child unchanged.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 435f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 240f, 475f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 475f)))
        drainMain()
        assertEquals("downward drag must not open the bar", 0, windows.size)

        // 5. Two-finger pinch aborts tracking.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_POINTER_DOWN, 240f, 460f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 240f, 420f)))
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 420f)))
        drainMain()
        assertEquals("two-finger gesture must not open the bar", 0, windows.size)

        // 6. Upward swipe starting in the bottom band (even when child requests disallowIntercept) steals and opens bar.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        val disallowBefore = UiViews.disallowInterceptCalls(root)
        root.requestDisallowInterceptTouchEvent(true)
        assertEquals("child disallowIntercept is ignored while tracking edge swipe", disallowBefore, UiViews.disallowInterceptCalls(root))
        assertTrue(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 240f, 435f)))
        assertTrue(root.onTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 430f)))
        drainMain()
        assertEquals("upward swipe must open the bar", 1, windows.size)
        SystemClock.advanceSensorTest(6_000)
        assertEquals(0, windows.size)

        // 7. Upward swipe starting in empty space (no child consumes ACTION_DOWN) still opens the bar via onTouchEvent.
        assertFalse(root.onInterceptTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 468f)))
        assertTrue(
            "when no child consumes DOWN in the bottom band, swipe frame must retain the gesture for an upward swipe",
            root.onTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 468f)),
        )
        assertTrue(root.onTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_MOVE, 240f, 440f)))
        assertTrue(root.onTouchEvent(UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 435f)))
        drainMain()
        assertEquals("empty-space upward swipe must open the bar", 1, windows.size)
    }

    /** setSwipeContentView wraps plain views in NavbarSwipeFrame and preserves NavbarSwipeFrame and DashboardGestureFrame. */
    @Test fun setSwipeContentViewWrapsPlainViewsAndPreservesExistingSwipeAndDashboardFrames() {
        val activity = TestActivity()

        val plain = LinearLayout(PanelContext())
        activity.setSwipeContentView(plain)
        val wrapped = UiViews.contentViewOf(activity)
        assertTrue("plain content view must be wrapped in NavbarSwipeFrame", wrapped is NavbarSwipeFrame)
        assertTrue("plain content view is added inside NavbarSwipeFrame", UiViews.childrenOf(wrapped as NavbarSwipeFrame).contains(plain))

        val swipe = NavbarSwipeFrame(PanelContext())
        activity.setSwipeContentView(swipe)
        assertTrue("existing NavbarSwipeFrame is not double-wrapped", UiViews.contentViewOf(activity) === swipe)

        val dashboard = DashboardGestureFrame(
            PanelContext(),
            enabled = { BuiltinDashboard.navbarSwipeEnabled },
            onSwipeUp = { BuiltinDashboard.requestNavbarReveal() },
            onShowBar = { BuiltinDashboard.requestNavbarReveal(accessible = true) },
            gesturesEnabled = { true },
            action = { "" },
            onGesture = { _, _ -> },
        )
        activity.setSwipeContentView(dashboard)
        assertTrue("DashboardGestureFrame is kept as the dashboard's own frame", UiViews.contentViewOf(activity) === dashboard)
    }

    // --- helpers ---

    private fun drainMain() {
        SystemClock.advanceSensorTest(0)
    }

    private fun newController() = NavbarController(
        context = PanelContext(),
        system = allocateInstance(SystemController::class.java),
        volume = VolumeController(PanelContext()),
        brightness = BrightnessController(
            PanelContext(),
            FakeDaemon(),
            BacklightScale.IDENTITY,
            object : BrightnessSetting {
                private var value = 128
                override fun write(value: Int): Boolean { this.value = value; return true }
                override fun read() = value
            },
        ),
        launcherPkg = { "" },
        dashboardPkg = { "" },
        appCanSu = false,
        hasRecents = false,
        overlayHeld = { true },
        postModeToMain = { it.run(); true },
    )

    // Source-text reason: Android's manifest lists every activity this app ships, so a newly declared screen cannot be missed.
    private fun manifestActivityClasses(): List<Class<out Activity>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val pkg = doc.documentElement.getAttribute("package").ifBlank { "io.panelassistant.android" }
        val nodes = doc.getElementsByTagName("activity")
        return (0 until nodes.length).map { i ->
            val raw = (nodes.item(i) as Element).getAttribute("android:name")
            val fqcn = when {
                raw.startsWith(".") -> "$pkg$raw"
                raw.contains(".") -> raw
                else -> "$pkg.$raw"
            }
            @Suppress("UNCHECKED_CAST")
            Class.forName(fqcn, false, javaClass.classLoader) as Class<out Activity>
        }
    }

    private fun activityAndNestedClasses(activityClass: Class<*>): List<Class<*>> {
        val resource = activityClass.name.replace('.', '/') + ".class"
        val url = requireNotNull(activityClass.classLoader?.getResource(resource)) { "missing bytecode for ${activityClass.name}" }
        val internalPrefix = activityClass.name.replace('.', '/') + "$"
        val nested = when (url.protocol) {
            "jar" -> {
                val jar = (url.openConnection() as JarURLConnection).jarFile
                jar.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith(internalPrefix) && it.endsWith(".class") }
                    .map { entry ->
                        val fqcn = entry.removeSuffix(".class").replace('/', '.')
                        Class.forName(fqcn, false, activityClass.classLoader)
                    }
                    .toList()
            }
            else -> {
                val classFile = File(url.toURI())
                val dir = classFile.parentFile ?: return listOf(activityClass)
                val prefix = "${activityClass.simpleName}$"
                val pkg = activityClass.`package`?.name.orEmpty()
                dir.listFiles().orEmpty()
                    .filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".class") }
                    .map { file ->
                        val simple = file.name.removeSuffix(".class")
                        val fqcn = if (pkg.isEmpty()) simple else "$pkg.$simple"
                        Class.forName(fqcn, false, activityClass.classLoader)
                    }
            }
        }
        return listOf(activityClass) + nested
    }

    private fun scanContentViewCalls(clazz: Class<*>, onCall: (owner: String, name: String, caller: String) -> Unit) {
        val bytes = clazz.classLoader!!.getResourceAsStream(clazz.name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                methodName: String,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    name: String,
                    descriptor: String,
                    isInterface: Boolean,
                ) {
                    if (name == "setContentView" || name == "setSwipeContentView") {
                        onCall(owner, name, "${clazz.simpleName}.$methodName")
                    }
                }
            }
        }, 0)
    }

    private fun isActivityType(internalName: String): Boolean {
        val cls = runCatching { Class.forName(internalName.replace('/', '.'), false, javaClass.classLoader) }.getOrNull()
            ?: return false
        return Activity::class.java.isAssignableFrom(cls)
    }

    private inner class TestActivity : Activity() {
        private val ctx = PanelContext()
        override fun getResources(): Resources = ctx.resources
        override fun createConfigurationContext(overrideConfiguration: Configuration): Context = ctx
        override fun getApplicationContext(): Context = ctx
        override fun getPackageName(): String = ctx.packageName
    }

    private inner class PanelContext : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = when (name) {
            Context.WINDOW_SERVICE -> Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
                when (method.name) {
                    "addView" -> windows += args[0] as View
                    "removeView" -> windows -= args[0] as View
                }
                null
            }
            Context.AUDIO_SERVICE -> ScriptedAudioManager()
            else -> null
        }

        override fun getNoBackupFilesDir(): File = tempDir
        override fun getApplicationContext(): Context = this
        override fun createConfigurationContext(overrideConfiguration: Configuration): Context = this

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply {
                density = 1f
                widthPixels = 480
                heightPixels = 480
            }

            override fun getConfiguration() = Configuration().apply {
                @Suppress("DEPRECATION")
                locale = java.util.Locale.ENGLISH
            }
        }

        override fun getPackageName(): String = "io.panelassistant.android"
    }

    companion object {
        private val HEADLESS_ACTIVITIES: Set<Class<out Activity>> = setOf(
            CompanionHomeReturnActivity::class.java,
        )
    }
}
