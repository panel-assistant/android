package io.panelassistant.android.testsupport

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewPropertyAnimator
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.reflect.Modifier
import java.util.ArrayList
import java.util.IdentityHashMap
import org.junit.runners.BlockJUnit4ClassRunner
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Lightweight JVM view harness that lets real Android View/ViewGroup/Activity/Application subclasses
 * run unchanged against selected Android SDK method stand-ins in an isolated class loader.
 */
internal object UiViews {
    private class Motion(val main: Handler) {
        var duration = 0L
        var atEnd: Runnable? = null
        var ending: Runnable? = null
    }

    data class Bounds(var left: Int = 0, var top: Int = 0, var right: Int = 0, var bottom: Int = 0)
    data class Padding(var left: Int = 0, var top: Int = 0, var right: Int = 0, var bottom: Int = 0)
    data class EventState(var action: Int, var x: Float, var y: Float, var rawX: Float = x, var rawY: Float = y)
    data class NodeState(
        var className: CharSequence? = null,
        var contentDescription: CharSequence? = null,
        var clickable: Boolean = false,
        var clickActionAdded: Boolean = false,
    )

    private lateinit var defaultContext: Context
    private val children = IdentityHashMap<ViewGroup, MutableList<View>>()
    private val parents = IdentityHashMap<View, ViewParent>()
    private val bounds = IdentityHashMap<View, Bounds>()
    private val paddings = IdentityHashMap<View, Padding>()
    private val visibilities = IdentityHashMap<View, Int>()
    private val enabledFlags = IdentityHashMap<View, Boolean>()
    private val clicks = IdentityHashMap<View, View.OnClickListener>()
    private val touches = IdentityHashMap<View, View.OnTouchListener>()
    private val delegates = IdentityHashMap<View, View.AccessibilityDelegate>()
    private val descriptions = IdentityHashMap<View, CharSequence>()
    private val importance = IdentityHashMap<View, Int>()
    private val animators = IdentityHashMap<View, ViewPropertyAnimator>()
    private val motions = IdentityHashMap<ViewPropertyAnimator, Motion>()
    private val events = IdentityHashMap<MotionEvent, EventState>()
    private val nodeStates = IdentityHashMap<AccessibilityNodeInfo, NodeState>()
    private val contentViews = IdentityHashMap<Activity, View>()
    private val lifecycleCallbacks = IdentityHashMap<Application, MutableList<Application.ActivityLifecycleCallbacks>>()
    private val disallowInterceptForwarded = IdentityHashMap<ViewGroup, Int>()
    private val touchDispatchers = IdentityHashMap<View, (MotionEvent) -> Boolean>()
    private val preDrawListeners = IdentityHashMap<ViewTreeObserver, MutableList<ViewTreeObserver.OnPreDrawListener>>()
    private val attachListeners = IdentityHashMap<View, MutableList<View.OnAttachStateChangeListener>>()
    private val viewObservers = IdentityHashMap<View, ViewTreeObserver>()
    private val postAnimations = IdentityHashMap<View, MutableList<Runnable>>()
    private val invalidated = IdentityHashMap<View, Int>()

    fun startWith(context: Context) {
        defaultContext = context
        children.clear()
        parents.clear()
        bounds.clear()
        paddings.clear()
        visibilities.clear()
        enabledFlags.clear()
        clicks.clear()
        touches.clear()
        delegates.clear()
        descriptions.clear()
        importance.clear()
        animators.clear()
        motions.clear()
        events.clear()
        nodeStates.clear()
        contentViews.clear()
        lifecycleCallbacks.clear()
        disallowInterceptForwarded.clear()
        touchDispatchers.clear()
        preDrawListeners.clear()
        attachListeners.clear()
        viewObservers.clear()
        postAnimations.clear()
        invalidated.clear()
    }

    fun setBounds(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        bounds[view] = Bounds(left, top, right, bottom)
    }

    fun boundsOf(view: View): Bounds = bounds[view] ?: Bounds()
    fun paddingOf(view: View): Padding = paddings[view] ?: Padding()
    fun childrenOf(group: ViewGroup): List<View> = children[group]?.toList().orEmpty()
    fun delegateOf(view: View): View.AccessibilityDelegate? = delegates[view]
    fun touchListenerOf(view: View): View.OnTouchListener? = touches[view]
    fun contentViewOf(activity: Activity): View? = contentViews[activity]
    fun lifecycleCallbacksOf(app: Application): List<Application.ActivityLifecycleCallbacks> =
        lifecycleCallbacks[app]?.toList().orEmpty()
    fun disallowInterceptCalls(group: ViewGroup): Int = disallowInterceptForwarded[group] ?: 0
    fun setTouchDispatcher(view: View, handler: (MotionEvent) -> Boolean) { touchDispatchers[view] = handler }
    fun invalidations(view: View): Int = invalidated[view] ?: 0
    fun preDrawListenersOf(view: View): List<ViewTreeObserver.OnPreDrawListener> =
        viewObservers[view]?.let { preDrawListeners[it]?.toList() }.orEmpty()
    fun attachListenersOf(view: View): List<View.OnAttachStateChangeListener> = attachListeners[view]?.toList().orEmpty()
    fun drainPostAnimations(view: View): Int {
        val list = postAnimations.remove(view) ?: return 0
        list.forEach { it.run() }
        return list.size
    }

    fun motionEvent(action: Int, x: Float, y: Float, rawX: Float = x, rawY: Float = y): MotionEvent =
        allocateInstance(MotionEvent::class.java).also { events[it] = EventState(action, x, y, rawX, rawY) }

    fun nodeInfo(): AccessibilityNodeInfo =
        allocateInstance(AccessibilityNodeInfo::class.java).also { nodeStates[it] = NodeState() }

    fun nodeState(info: AccessibilityNodeInfo): NodeState = nodeStates.getOrPut(info) { NodeState() }

    // --- Android View / ViewGroup stand-ins ---

    @JvmStatic fun getContext(view: View): Context = defaultContext
    @JvmStatic fun getResources(view: View): Resources = defaultContext.resources
    @JvmStatic fun getParent(view: View): ViewParent? = parents[view]
    @JvmStatic fun getLeft(view: View): Int = bounds[view]?.left ?: 0
    @JvmStatic fun getTop(view: View): Int = bounds[view]?.top ?: 0
    @JvmStatic fun getRight(view: View): Int = bounds[view]?.right ?: 0
    @JvmStatic fun getBottom(view: View): Int = bounds[view]?.bottom ?: 0
    @JvmStatic fun getWidth(view: View): Int = bounds[view]?.let { it.right - it.left } ?: 0
    @JvmStatic fun getHeight(view: View): Int = bounds[view]?.let { it.bottom - it.top } ?: 0

    @JvmStatic fun setPadding(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        paddings[view] = Padding(left, top, right, bottom)
    }
    @JvmStatic fun getPaddingLeft(view: View): Int = paddings[view]?.left ?: 0
    @JvmStatic fun getPaddingTop(view: View): Int = paddings[view]?.top ?: 0
    @JvmStatic fun getPaddingRight(view: View): Int = paddings[view]?.right ?: 0
    @JvmStatic fun getPaddingBottom(view: View): Int = paddings[view]?.bottom ?: 0

    @JvmStatic fun setVisibility(view: View, visibility: Int) { visibilities[view] = visibility }
    @JvmStatic fun getVisibility(view: View): Int = visibilities[view] ?: View.VISIBLE
    @JvmStatic fun setEnabled(view: View, enabled: Boolean) { enabledFlags[view] = enabled }
    @JvmStatic fun setEnabled(view: android.widget.TextView, enabled: Boolean) { enabledFlags[view] = enabled }
    @JvmStatic fun isEnabled(view: View): Boolean = enabledFlags[view] ?: true

    @JvmStatic fun setOnClickListener(view: View, listener: View.OnClickListener?) {
        if (listener == null) clicks -= view else clicks[view] = listener
    }
    @JvmStatic fun performClick(view: View): Boolean {
        val listener = clicks[view] ?: return false
        listener.onClick(view)
        return true
    }

    @JvmStatic fun setOnTouchListener(view: View, listener: View.OnTouchListener?) {
        if (listener == null) touches -= view else touches[view] = listener
    }

    @JvmStatic fun dispatchTouchEvent(view: View, event: MotionEvent): Boolean {
        touchDispatchers[view]?.let { return it(event) }
        touches[view]?.let { if (it.onTouch(view, event)) return true }
        return view.onTouchEvent(event)
    }

    @JvmStatic fun setContentDescription(view: View, text: CharSequence?) {
        if (text == null) descriptions -= view else descriptions[view] = text
    }
    @JvmStatic fun getContentDescription(view: View): CharSequence? = descriptions[view]

    @JvmStatic fun setAccessibilityDelegate(view: View, delegate: View.AccessibilityDelegate?) {
        if (delegate == null) delegates -= view else delegates[view] = delegate
    }
    @JvmStatic fun setImportantForAccessibility(view: View, mode: Int) { importance[view] = mode }
    @JvmStatic fun getImportantForAccessibility(view: View): Int = importance[view] ?: View.IMPORTANT_FOR_ACCESSIBILITY_AUTO

    @JvmStatic fun invalidate(view: View) { invalidated[view] = (invalidated[view] ?: 0) + 1 }
    @JvmStatic fun postOnAnimation(view: View, action: Runnable) {
        postAnimations.getOrPut(view) { mutableListOf() }.add(action)
    }
    @JvmStatic fun getViewTreeObserver(view: View): ViewTreeObserver =
        viewObservers.getOrPut(view) { allocateInstance(ViewTreeObserver::class.java) }
    @JvmStatic fun isAlive(observer: ViewTreeObserver): Boolean = true
    @JvmStatic fun addOnPreDrawListener(observer: ViewTreeObserver, listener: ViewTreeObserver.OnPreDrawListener) {
        preDrawListeners.getOrPut(observer) { mutableListOf() }.add(listener)
    }
    @JvmStatic fun removeOnPreDrawListener(observer: ViewTreeObserver, listener: ViewTreeObserver.OnPreDrawListener) {
        preDrawListeners[observer]?.remove(listener)
    }
    @JvmStatic fun addOnAttachStateChangeListener(view: View, listener: View.OnAttachStateChangeListener) {
        attachListeners.getOrPut(view) { mutableListOf() }.add(listener)
    }
    @JvmStatic fun removeOnAttachStateChangeListener(view: View, listener: View.OnAttachStateChangeListener) {
        attachListeners[view]?.remove(listener)
    }

    @JvmStatic fun addView(group: ViewGroup, child: View) {
        children.getOrPut(group) { mutableListOf() }.add(child)
        parents[child] = group
    }
    @JvmStatic fun addView(group: ViewGroup, child: View, params: ViewGroup.LayoutParams) {
        children.getOrPut(group) { mutableListOf() }.add(child)
        parents[child] = group
    }
    @JvmStatic fun addView(group: ViewGroup, child: View, index: Int) {
        val list = children.getOrPut(group) { mutableListOf() }
        list.add(if (index < 0 || index > list.size) list.size else index, child)
        parents[child] = group
    }
    @JvmStatic fun addView(group: ViewGroup, child: View, index: Int, params: ViewGroup.LayoutParams) {
        addView(group, child, index)
    }
    @JvmStatic fun removeView(group: ViewGroup, child: View) {
        children[group]?.remove(child)
        if (parents[child] === group) parents -= child
    }
    @JvmStatic fun getChildCount(group: ViewGroup): Int = children[group]?.size ?: 0
    @JvmStatic fun getChildAt(group: ViewGroup, index: Int): View? = children[group]?.getOrNull(index)
    @JvmStatic fun addChildrenForAccessibility(group: ViewGroup, outChildren: ArrayList<View>) {
        children[group]?.let { outChildren.addAll(it) }
    }
    @JvmStatic fun requestDisallowInterceptTouchEvent(group: ViewGroup, disallow: Boolean) {
        if (disallow) disallowInterceptForwarded[group] = (disallowInterceptForwarded[group] ?: 0) + 1
    }

    // --- MotionEvent stand-ins ---

    @JvmStatic fun getActionMasked(event: MotionEvent): Int = events[event]?.action ?: MotionEvent.ACTION_UP
    @JvmStatic fun getX(event: MotionEvent): Float = events[event]?.x ?: 0f
    @JvmStatic fun getY(event: MotionEvent): Float = events[event]?.y ?: 0f
    @JvmStatic fun getRawX(event: MotionEvent): Float = events[event]?.rawX ?: 0f
    @JvmStatic fun getRawY(event: MotionEvent): Float = events[event]?.rawY ?: 0f
    @JvmStatic fun offsetLocation(event: MotionEvent, dx: Float, dy: Float) {
        events[event]?.let { it.x += dx; it.y += dy }
    }

    // --- AccessibilityNodeInfo stand-ins ---

    @JvmStatic fun setClassName(info: AccessibilityNodeInfo, name: CharSequence?) { nodeState(info).className = name }
    @JvmStatic fun getClassName(info: AccessibilityNodeInfo): CharSequence? = nodeState(info).className
    @JvmStatic fun setContentDescription(info: AccessibilityNodeInfo, desc: CharSequence?) { nodeState(info).contentDescription = desc }
    @JvmStatic fun getContentDescription(info: AccessibilityNodeInfo): CharSequence? = nodeState(info).contentDescription
    @JvmStatic fun setClickable(info: AccessibilityNodeInfo, clickable: Boolean) { nodeState(info).clickable = clickable }
    @JvmStatic fun isClickable(info: AccessibilityNodeInfo): Boolean = nodeState(info).clickable
    @JvmStatic fun addAction(info: AccessibilityNodeInfo, action: AccessibilityNodeInfo.AccessibilityAction?) {
        nodeState(info).clickActionAdded = true
    }

    // --- Animator / Context / Activity / Application stand-ins ---

    @JvmStatic fun animate(view: View): ViewPropertyAnimator = animators.getOrPut(view) {
        allocateInstance(ViewPropertyAnimator::class.java).also { motions[it] = Motion(Handler(Looper.getMainLooper())) }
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

    @JvmStatic fun getString(context: Context, id: Int): String = "text $id"
    @JvmStatic fun get(unused: ViewConfiguration?, context: Context): ViewConfiguration =
        allocateInstance(ViewConfiguration::class.java)
    @JvmStatic fun create(unused: Typeface?, family: String?, style: Int): Typeface =
        allocateInstance(Typeface::class.java)
    @JvmStatic fun parseColor(unused: Color?, colorString: String): Int = 0
    @JvmStatic fun setContentView(activity: Activity, view: View) { contentViews[activity] = view }
    @JvmStatic fun setContentView(activity: androidx.appcompat.app.AppCompatActivity, view: View) {
        contentViews[activity] = view
    }
    @JvmStatic fun getResources(context: android.view.ContextThemeWrapper): Resources = defaultContext.resources
    @JvmStatic fun registerActivityLifecycleCallbacks(
        app: Application,
        callback: Application.ActivityLifecycleCallbacks,
    ) {
        lifecycleCallbacks.getOrPut(app) { mutableListOf() }.add(callback)
    }
    @JvmStatic fun getNoBackupFilesDir(context: android.content.ContextWrapper): java.io.File =
        defaultContext.noBackupFilesDir
    @JvmStatic fun getPackageName(context: android.content.ContextWrapper): String =
        defaultContext.packageName
    @JvmStatic fun getResources(context: android.content.ContextWrapper): Resources =
        defaultContext.resources
    @JvmStatic fun getApplicationContext(context: android.content.ContextWrapper): Context =
        defaultContext
    @JvmStatic fun getSystem(unused: Resources?): Resources = defaultContext.resources
    @JvmStatic fun getSystemService(context: android.content.ContextWrapper, name: String): Any? =
        defaultContext.getSystemService(name)
}

class UiViewsRunner(type: Class<*>) :
    BlockJUnit4ClassRunner(UiViewsLoader(type.classLoader!!).loadClass(type.name))

private class UiViewsLoader(parent: ClassLoader) : ClassLoader(parent) {
    private val replaced = UiViews::class.java.declaredMethods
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
                val code = if (name.startsWith("android.") || name == "androidx.appcompat.app.AppCompatActivity") {
                    withUiViews(bytes)
                } else {
                    bytes
                }
                defineClass(name, code, 0, code.size)
            }
        }
    }

    private fun withUiViews(bytes: ByteArray): ByteArray {
        val reader = ClassReader(bytes)
        val isTypeface = reader.className == "android/graphics/Typeface"
        if (!isTypeface && replaced.keys.none { it.startsWith("${reader.className} ") }) return bytes
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (isTypeface && name == "<clinit>") {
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
                if (Modifier.isStatic(access)) method.visitInsn(Opcodes.ACONST_NULL)
                var slot = 0
                Type.getArgumentTypes(target).drop(if (Modifier.isStatic(access)) 1 else 0).forEach {
                    method.visitVarInsn(it.getOpcode(Opcodes.ILOAD), slot)
                    slot += it.size
                }
                method.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(UiViews::class.java), name, target, false)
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
internal fun <T> allocateInstance(type: Class<T>): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
}
