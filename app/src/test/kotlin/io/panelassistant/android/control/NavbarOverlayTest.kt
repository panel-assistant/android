package io.panelassistant.android.control

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Typeface
import android.media.ScriptedAudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.ViewPropertyAnimator
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import io.panelassistant.android.R
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.BlockJUnit4ClassRunner
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Observe the narrow bar and its sliders through the windows added to the dashboard, and the wide
 * bar through the brightness and volume labels it displays.
 */
@RunWith(WorkingViewsRunner::class)
class NavbarOverlayTest {
    private val windows = mutableListOf<View>()
    private val tempDir: File = scratchDirectory("navbar-swipe-slider").toFile()
    private var activity = 0L
    private lateinit var controller: NavbarController
    private var width = 480
    private var setting = 128
    private val brightness = BrightnessController(
        PanelContext(), FakeDaemon(), BacklightScale.IDENTITY,
        object : BrightnessSetting {
            override fun write(value: Int): Boolean { setting = value; return true }
            override fun read() = setting
        },
    )

    @Before fun dashboardInFront() {
        WorkingViews.startWith(PanelContext())
        Looper.beginMainLooperTest()
        SystemClock.beginSensorTest()
        activity = BuiltinDashboard.acquireActivityOwner()
        BuiltinDashboard.setActivityForeground(activity, true)
        controller = navbar()
        val outcome = controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS)
        assertEquals(NavbarModeApplyStatus.APPLIED, outcome.status)
        assertEquals("nothing covers the dashboard before the swipe", emptyList<String>(), showing())
    }

    @After fun reset() {
        controller.cleanup()
        BuiltinDashboard.releaseActivityOwner(activity)
        SystemClock.endSensorTest()
        Looper.endMainLooperTest()
    }

    @Test fun aBrightnessSliderRestartsTheWaitFromTheLastTouch() {
        swipeUp()
        tap(R.string.nav_brightness)
        assertEquals(listOf("bar", "slider"), showing())
        SystemClock.advanceSensorTest(2_000)
        val slider = WorkingViews.slider()
        slider.onTouchEvent(WorkingViews.release)
        SystemClock.advanceSensorTest(2_000)
        assertEquals("the last touch kept the slider open", listOf("bar", "slider"), showing())
        SystemClock.advanceSensorTest(2_000)
        assertEquals("the slider goes first", listOf("bar"), showing())
        SystemClock.advanceSensorTest(2_000)
        assertEquals("the bar goes five seconds after the touch", emptyList<String>(), showing())
    }

    @Test fun tappingVolumeShutRestartsTheWait() {
        swipeUp()
        tap(R.string.nav_volume)
        SystemClock.advanceSensorTest(2_000)
        tap(R.string.nav_volume)
        assertEquals(listOf("bar"), showing())
        SystemClock.advanceSensorTest(4_000)
        assertEquals(listOf("bar"), showing())
        SystemClock.advanceSensorTest(2_000)
        assertEquals(emptyList<String>(), showing())
    }

    @Test fun anAccessibilityStepRestartsTheWait() {
        swipeUp()
        tap(R.string.nav_volume)
        SystemClock.advanceSensorTest(2_000)
        assertEquals(true, WorkingViews.slider().performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        SystemClock.advanceSensorTest(4_000)
        assertEquals(listOf("bar"), showing())
        SystemClock.advanceSensorTest(2_000)
        assertEquals(emptyList<String>(), showing())
    }

    @Test fun aTapOutsideTheSliderRestartsTheWait() {
        swipeUp()
        tap(R.string.nav_brightness)
        SystemClock.advanceSensorTest(2_000)
        WorkingViews.tapOutside(windows.last())
        assertEquals(listOf("bar"), showing())
        SystemClock.advanceSensorTest(4_000)
        assertEquals(listOf("bar"), showing())
        SystemClock.advanceSensorTest(2_000)
        assertEquals(emptyList<String>(), showing())
    }

    @Test fun anAlwaysOnBarOutlastsItsSlider() {
        controller.applyAsync(NavbarController.MODE_ALWAYS).get(10, TimeUnit.SECONDS)
        tap(R.string.nav_brightness)
        assertEquals(listOf("bar", "slider"), showing())
        WorkingViews.slider().onTouchEvent(WorkingViews.release)
        SystemClock.advanceSensorTest(60_000)
        assertEquals(listOf("bar"), showing())
    }

    @Test fun aWideBarFollowsBrightnessChangesEvenForThePanelsOwnWrites() {
        width = 1280
        val observer = BrightnessSettingObserver(
            handler = null,
            initialLevel = brightness.getCommanded(),
            readSetting = { setting },
            levelFromSetting = brightness::levelFromSetting,
            consumeOwnedWrite = { brightness.consumeOwnedSettingChange(it) },
            observedDark = { false },
            noteExternal = { _, _ -> error("the panel wrote this level") },
            background = { it() },
            onLevel = controller::updateBrightLabel,
        )
        val outcome = controller.applyAsync(NavbarController.MODE_ALWAYS).get(10, TimeUnit.SECONDS)
        assertEquals(NavbarModeApplyStatus.APPLIED, outcome.status)
        assertEquals(setOf("50%", "0%"), WorkingViews.percentages())

        brightness.setBrightness(200)
        assertEquals(200, brightness.getCommanded())
        observer.onChange(false)
        assertEquals(setOf("78%", "0%"), WorkingViews.percentages())
    }

    /** What the dashboard's own edge detector calls on a swipe up from the bottom. */
    private fun swipeUp() {
        BuiltinDashboard.requestNavbarReveal()
        SystemClock.advanceSensorTest(1_000)
        assertEquals("the swipe shows the bar", listOf("bar"), showing())
    }

    private fun tap(button: Int) {
        WorkingViews.described("text $button").performClick()
        SystemClock.advanceSensorTest(0)
    }

    private fun showing() = windows.map { if (it is LinearLayout) "bar" else "slider" }

    private fun navbar() = NavbarController(
        context = PanelContext(),
        system = allocate(SystemController::class.java),
        volume = VolumeController(PanelContext()),
        brightness = brightness,
        launcherPkg = { "" },
        dashboardPkg = { "" },
        appCanSu = false,
        hasRecents = false,
        overlayHeld = { true },
        postModeToMain = { it.run(); true },
    )

    private inner class PanelContext : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.WINDOW_SERVICE) {
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
                    when (method.name) {
                        "addView" -> windows += args[0] as View
                        "removeView" -> windows -= args[0] as View
                    }
                    null
                }
            } else if (name == Context.AUDIO_SERVICE) ScriptedAudioManager() else null

        override fun getNoBackupFilesDir(): File = tempDir

        override fun getApplicationContext(): Context = this

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply { density = 1f; widthPixels = width; heightPixels = 480 }
        }

        override fun getPackageName(): String = "io.panelassistant.android"
    }
}

/**
 * The few Android view calls the bar relies on, which the SDK stubs answer with nothing: a tap reaches its
 * listener, an animation ends and runs its end action, a view knows its context, and a string resource has a text. Each function
 * stands in for the Android method of the same name, on the type of its first parameter.
 */
internal object WorkingViews {
    private class Motion(val main: Handler) { var duration = 0L; var atEnd: Runnable? = null; var ending: Runnable? = null }

    private lateinit var madeWith: Context
    private val clicks = IdentityHashMap<View, View.OnClickListener>()
    private val descriptions = IdentityHashMap<View, CharSequence>()
    private val animators = IdentityHashMap<View, ViewPropertyAnimator>()
    private val motions = IdentityHashMap<ViewPropertyAnimator, Motion>()

    /** The button a screen reader would call [text]. */
    fun described(text: String): View = descriptions.entries.single { it.value == text && it.key in clicks }.key

    /** Forget every view; [context] is the one all of them are made with. */
    fun startWith(context: Context) {
        madeWith = context
        track = null
        touches.clear()
        listOf(clicks, descriptions, animators, motions, labels).forEach { it.clear() }
    }

    private val labels = IdentityHashMap<TextView, String>()
    @JvmStatic fun setText(label: TextView, text: CharSequence?) { labels[label] = text.toString() }
    fun percentages() = labels.values.toSet()

    @JvmStatic fun create(unused: Typeface?, family: String?, style: Int): Typeface = allocate(Typeface::class.java)

    val release: MotionEvent = allocate(MotionEvent::class.java)
    private val outside: MotionEvent = allocate(MotionEvent::class.java)
    private val touches = IdentityHashMap<View, View.OnTouchListener>()
    @JvmStatic fun setOnTouchListener(view: View, listener: View.OnTouchListener?) {
        if (listener == null) touches -= view else touches[view] = listener
    }
    fun tapOutside(view: View) = touches.getValue(view).onTouch(view, outside)
    @JvmStatic fun getActionMasked(event: MotionEvent) =
        if (event === outside) MotionEvent.ACTION_OUTSIDE else MotionEvent.ACTION_UP
    private var track: View? = null
    @JvmStatic fun addView(group: ViewGroup, child: View, params: ViewGroup.LayoutParams) { track = child }
    fun slider() = requireNotNull(track)

    @JvmStatic fun get(unused: ViewConfiguration?, context: Context): ViewConfiguration = allocate(ViewConfiguration::class.java)
    @JvmStatic fun getContext(view: View): Context = madeWith

    @JvmStatic fun getString(context: Context, id: Int): String = "text $id"

    @JvmStatic fun setContentDescription(view: View, text: CharSequence?) {
        if (text == null) descriptions -= view else descriptions[view] = text
    }

    @JvmStatic fun setOnClickListener(view: View, listener: View.OnClickListener?) {
        if (listener == null) clicks -= view else clicks[view] = listener
    }

    @JvmStatic fun performClick(view: View): Boolean {
        val listener = clicks[view] ?: return false
        listener.onClick(view)
        return true
    }

    private val observer = allocate(ViewTreeObserver::class.java)
    private val pending = mutableListOf<ViewTreeObserver.OnPreDrawListener>()
    @JvmStatic fun getParent(view: View): ViewParent? = view.rootView as? ViewParent
    @JvmStatic fun getViewTreeObserver(view: View): ViewTreeObserver = observer
    @JvmStatic fun addOnPreDrawListener(tree: ViewTreeObserver, listener: ViewTreeObserver.OnPreDrawListener) { pending += listener }
    @JvmStatic fun removeOnPreDrawListener(tree: ViewTreeObserver, listener: ViewTreeObserver.OnPreDrawListener) { pending -= listener }
    fun draw() = pending.toList().forEach { it.onPreDraw() }

    @JvmStatic fun translationX(animator: ViewPropertyAnimator, value: Float): ViewPropertyAnimator = animator
    @JvmStatic fun scaleX(animator: ViewPropertyAnimator, value: Float): ViewPropertyAnimator = animator
    @JvmStatic fun scaleY(animator: ViewPropertyAnimator, value: Float): ViewPropertyAnimator = animator
    @JvmStatic fun alpha(animator: ViewPropertyAnimator, value: Float): ViewPropertyAnimator = animator

    @JvmStatic fun animate(view: View): ViewPropertyAnimator = animators.getOrPut(view) {
        allocate(ViewPropertyAnimator::class.java).also { motions[it] = Motion(Handler(Looper.getMainLooper())) }
    }

    @JvmStatic fun translationY(animator: ViewPropertyAnimator, value: Float): ViewPropertyAnimator = animator

    @JvmStatic fun setDuration(animator: ViewPropertyAnimator, millis: Long): ViewPropertyAnimator =
        animator.also { motions.getValue(it).duration = millis }

    @JvmStatic fun withEndAction(animator: ViewPropertyAnimator, action: Runnable?): ViewPropertyAnimator =
        animator.also { motions.getValue(it).atEnd = action }

    @JvmStatic fun start(animator: ViewPropertyAnimator) {
        val motion = motions.getValue(animator)
        val action = motion.atEnd
        motion.atEnd = null
        motion.ending?.let(motion.main::removeCallbacks)
        motion.ending = Runnable { action?.run() }.also { motion.main.postDelayed(it, motion.duration) }
    }

    @JvmStatic fun cancel(animator: ViewPropertyAnimator) {
        val motion = motions.getValue(animator)
        motion.atEnd = null
        motion.ending?.let(motion.main::removeCallbacks)
    }
}

/**
 * Runs a test class in a class loader of its own, where Android's stubs call [WorkingViews]. Every other
 * test keeps the plain stubs, and the app's own classes run exactly as compiled.
 */
class WorkingViewsRunner(type: Class<*>) :
    BlockJUnit4ClassRunner(WorkingViewsLoader(type.classLoader!!).loadClass(type.name))

private class WorkingViewsLoader(parent: ClassLoader) : ClassLoader(parent) {
    /** "owner name descriptor" of each Android method [WorkingViews] stands in for, to its own descriptor. */
    private val replaced = WorkingViews::class.java.declaredMethods
        .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) && !it.isSynthetic }
        .associate { method ->
            val arguments = Type.getArgumentTypes(method)
            val android = Type.getMethodDescriptor(Type.getReturnType(method), *arguments.drop(1).toTypedArray())
            "${arguments[0].internalName} ${method.name} $android" to Type.getMethodDescriptor(method)
        }

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (OWN.none(name::startsWith)) return super.loadClass(name, resolve)
        synchronized(this) {
            return findLoadedClass(name) ?: run {
                val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
                    ?: throw ClassNotFoundException(name)
                val code = if (name.startsWith("android.")) withWorkingViews(bytes) else bytes
                defineClass(name, code, 0, code.size)
            }
        }
    }

    private fun withWorkingViews(bytes: ByteArray): ByteArray {
        val reader = ClassReader(bytes)
        if (replaced.keys.none { it.startsWith("${reader.className} ") }) return bytes
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor? {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                // The SDK stub leaves the default system face null.
                if (reader.className == "android/graphics/Typeface" && name == "<clinit>") {
                    method.visitCode()
                    method.visitTypeInsn(Opcodes.NEW, reader.className)
                    method.visitInsn(Opcodes.DUP)
                    method.visitMethodInsn(Opcodes.INVOKESPECIAL, reader.className, "<init>", "()V", false)
                    method.visitFieldInsn(Opcodes.PUTSTATIC, reader.className, "DEFAULT", "L${reader.className};")
                    method.visitInsn(Opcodes.RETURN)
                    method.visitMaxs(0, 0)
                    method.visitEnd()
                    return null
                }
                val target = replaced["${reader.className} $name $descriptor"] ?: return method
                method.visitCode()
                // Static SDK methods have no receiver.
                if (Modifier.isStatic(access)) method.visitInsn(Opcodes.ACONST_NULL)
                var slot = 0
                Type.getArgumentTypes(target).drop(if (Modifier.isStatic(access)) 1 else 0).forEach {
                    method.visitVarInsn(it.getOpcode(Opcodes.ILOAD), slot)
                    slot += it.size
                }
                method.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(WorkingViews::class.java), name, target, false)
                method.visitInsn(Type.getReturnType(target).getOpcode(Opcodes.IRETURN))
                method.visitMaxs(0, 0)
                method.visitEnd()
                return null
            }
        }, 0)
        return writer.toByteArray()
    }

    private companion object {
        val OWN = listOf("android.", "androidx.", "io.panelassistant.")
    }
}

@Suppress("UNCHECKED_CAST")
private fun <T> allocate(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
}
