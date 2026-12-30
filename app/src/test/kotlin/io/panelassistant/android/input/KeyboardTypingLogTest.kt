package io.panelassistant.android.input

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.http.PaneldServerHttpFixture
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import javax.tools.ToolProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the App log shows after keys reach the real accessibility service. Android delivers each key to
 * `onKeyEvent`; what the service logs is served by the real log capture and panel socket, which the Logs
 * page and a panel report both read. Only Android's key event, input device and log are replaced.
 */
class KeyboardTypingLogTest {
    @Test fun `a password typed on a connected keyboard cannot be read from the App log`() {
        val log = Panel().use { panel ->
            panel.type("hunter2")
            panel.appLog()
        }
        assertEquals("typed characters readable in the App log:\n" + log.joinToString("\n"), "", readableKeys(log))
        // Nothing else in the log may tell one typed password from another, such as its scan codes.
        val other = Panel().use { panel ->
            panel.type("letmein")
            panel.appLog()
        }
        assertEquals("the App log depends on what was typed", other, log)
    }

    @Test fun `control - a declared panel button is named in the App log and no typed character is`() {
        val log = Panel().use { panel ->
            panel.press("sunxi-keyboard", 59, 131, "KEYCODE_F1")
            panel.appLog()
        }
        assertTrue(log.toString(), log.any { "KEYCODE_F1" in it })
        assertEquals("", readableKeys(log))
    }

    @Test fun typingNeverReachesTheTransportThatLogsRejectedButtonEvents() {
        Panel(letterButton = false).use { panel ->
            panel.type("hunter2")
            panel.press("USB keyboard", 33, 34, "KEYCODE_F")
            panel.press("USB keyboard", 87, 141, "KEYCODE_F11")
            assertEquals(listOf("KEYCODE_F11"), panel.buttons)
        }
    }

    @Test fun onlyTheDeclaredDeviceCanLogALetterButton() {
        val log = Panel().use { panel ->
            panel.press("USB keyboard", 33, 34, "KEYCODE_F")
            panel.press("USB keyboard", 52, 56, "KEYCODE_PERIOD")
            panel.press("USB keyboard", 79, 145, "KEYCODE_NUMPAD_1")
            panel.press("USB keyboard", 87, 141, "KEYCODE_F11")
            panel.press("USB keyboard", 164, 85, "KEYCODE_MEDIA_PLAY_PAUSE")
            panel.press("USB keyboard", 256, 0, "KEYCODE_UNKNOWN")
            panel.press("panel", 33, 34, "KEYCODE_F")
            assertEquals(listOf("KEYCODE_F11", "KEYCODE_MEDIA_PLAY_PAUSE", "KEYCODE_UNKNOWN", "KEYCODE_F"), panel.buttons)
            panel.appLog()
        }
        assertEquals(listOf("KEYCODE_F11", "KEYCODE_MEDIA_PLAY_PAUSE", "KEYCODE_UNKNOWN", "KEYCODE_F"),
            log.filter { "action=0" in it }.map { it.substringAfter("key: ").substringBefore(" ") })
        assertFalse(log.any { "USB keyboard" in it && ("scan=33 " in it || "scan=52 " in it || "scan=79 " in it) })
    }

    /** The characters a reader can take from the log, one for each logged press or release of a letter or digit key. */
    private fun readableKeys(log: List<String>): String =
        log.mapNotNull { Regex("""KEYCODE_([A-Z0-9])\b""").find(it)?.groupValues?.get(1) }.joinToString("")

    /**
     * The service and its input package in a loader of their own, so that their log calls reach a log that
     * keeps its lines and their key events answer as Android's do; the SDK stubs answer null and zero.
     */
    private class Panel(letterButton: Boolean = true) : AutoCloseable {
        val buttons = mutableListOf<String>()
        private val directory = scratchDirectory("keyboard-typing-log").toFile()
        private val parent = requireNotNull(KeyboardTypingLogTest::class.java.classLoader)
        private val loader: ClassLoader
        private val service: Any

        init {
            val sources = ANDROID.map { (name, source) ->
                File(directory, name.replace('.', '/') + ".java").apply { parentFile!!.mkdirs(); writeText(source) }
            }
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "tests require a JDK" }
            compiler.getStandardFileManager(null, null, null).use { manager ->
                check(compiler.getTask(null, manager, null, listOf("-proc:none", "-d", directory.path), null,
                    manager.getJavaFileObjectsFromFiles(sources)).call()) { "could not compile the Android fakes" }
            }
            loader = object : ClassLoader(parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    val isolated = name in ANDROID || name.startsWith("android.accessibilityservice.") ||
                        name.startsWith("io.panelassistant.android.input.")
                    if (!isolated) return super.loadClass(name, resolve)
                    synchronized(this) {
                        val type = findLoadedClass(name) ?: run {
                            val path = name.replace('.', '/') + ".class"
                            val bytes = File(directory, path).takeIf { it.exists() }?.readBytes()
                                ?: (parent.getResourceAsStream(path) ?: throw ClassNotFoundException(name)).use { it.readBytes() }
                            defineClass(name, bytes, 0, bytes.size)
                        }
                        if (resolve) resolveClass(type)
                        return type
                    }
                }
            }
            // As PaneldService does at start, for a panel whose rotary knob is a declared button.
            val router = loader.loadClass("io.panelassistant.android.input.AccessibilityKeyRouter")
            router.getMethod("configure", DeviceProfile::class.java).invoke(
                router.getField("INSTANCE").get(null),
                fakeProfile(evdevButtons = buildList {
                    add(EvdevButton(node = "", code = 59, grab = false, eventType = "KEYCODE_F1", deviceName = "sunxi-keyboard"))
                    if (letterButton) add(EvdevButton(node = "", code = 33, grab = false, eventType = "KEYCODE_F", deviceName = "panel"))
                }),
            )
            val bus = loader.loadClass("io.panelassistant.android.input.ButtonBus")
            val collect: (String) -> Unit = { buttons.add(it) }
            bus.getMethod("subscribe", Function1::class.java).invoke(bus.getField("INSTANCE").get(null), collect)
            service = loader.loadClass("io.panelassistant.android.input.PanelAccessibilityService")
                .getDeclaredConstructor().newInstance()
        }

        fun type(text: String) = text.forEach { character ->
            val (scanCode, keyCode) = KEYS.getValue(character)
            press("USB keyboard", scanCode, keyCode, "KEYCODE_${character.uppercase()}")
        }

        /** Android's own callback for a hardware key, down then up; the key must still reach the app in front. */
        fun press(device: String, scanCode: Int, keyCode: Int, name: String) {
            val event = loader.loadClass("android.view.KeyEvent")
            val create = event.getConstructor(
                Int::class.java, Int::class.java, Int::class.java, String::class.java, String::class.java,
            )
            val onKeyEvent = service.javaClass.getDeclaredMethod("onKeyEvent", event).apply { isAccessible = true }
            for (action in listOf(0, 1)) {
                assertFalse(onKeyEvent.invoke(service, create.newInstance(action, keyCode, scanCode, device, name)) as Boolean)
            }
        }

        /** The App source of the panel's `logs` family, up to a line logged after the keys. */
        fun appLog(): List<String> {
            @Suppress("UNCHECKED_CAST")
            val logged = loader.loadClass("android.util.Log").getField("lines").get(null) as List<String>
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val shown = mutableListOf<String>()
            val logcat = (logged + "I test: $END").map { "12-29 09:00:00.000  4321  4321 $it" }
            try {
                PaneldServerHttpFixture(
                    logApp = LogCapture(
                        scope, streamCmd = emptyList(), dumpCmd = { emptyList() },
                        lineStream = { emit -> logcat.forEach(emit); awaitCancellation() },
                    ),
                ).use { fixture ->
                    testApplication {
                        application { fixture.mount(this) }
                        createClient { install(WebSockets) }.webSocket("/ui") {
                            send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "logs").put("op", "subscribe")
                                .put("args", JSONObject().put("family", "logs").put("source", "app")).toString()))
                            withTimeout(10_000) {
                                while (shown.none { END in it }) {
                                    val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                                    if (frame.optString("subscription") != "logs") continue
                                    val lines = frame.getJSONArray("observations").getJSONObject(0).getJSONArray("value")
                                    (0 until lines.length()).mapTo(shown) { lines.getString(it) }
                                }
                            }
                        }
                    }
                }
            } finally {
                scope.cancel()
            }
            return shown
        }

        override fun close() {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val END = "end of the test's log"

        /** Linux scan code and Android key code of each typed key. */
        val KEYS = mapOf(
            'h' to (35 to 36), 'u' to (22 to 49), 'n' to (49 to 42), 't' to (20 to 48), 'e' to (18 to 33),
            'r' to (19 to 46), '2' to (3 to 9), 'l' to (38 to 40), 'm' to (50 to 41), 'i' to (23 to 37),
        )

        val ANDROID = mapOf(
            "android.util.Log" to """
                package android.util;
                import java.util.*;
                public final class Log {
                    public static final List<String> lines = Collections.synchronizedList(new ArrayList<>());
                    public static int println(int priority, String tag, String message) {
                        lines.add("VDIWEF".charAt(priority - 2) + " " + tag + ": " + message);
                        return 1;
                    }
                    public static int v(String tag, String message) { return println(2, tag, message); }
                    public static int v(String tag, String message, Throwable error) { return println(2, tag, message + " " + error); }
                    public static int d(String tag, String message) { return println(3, tag, message); }
                    public static int d(String tag, String message, Throwable error) { return println(3, tag, message + " " + error); }
                    public static int i(String tag, String message) { return println(4, tag, message); }
                    public static int i(String tag, String message, Throwable error) { return println(4, tag, message + " " + error); }
                    public static int w(String tag, String message) { return println(5, tag, message); }
                    public static int w(String tag, String message, Throwable error) { return println(5, tag, message + " " + error); }
                    public static int w(String tag, Throwable error) { return println(5, tag, String.valueOf(error)); }
                    public static int e(String tag, String message) { return println(6, tag, message); }
                    public static int e(String tag, String message, Throwable error) { return println(6, tag, message + " " + error); }
                }
            """.trimIndent(),
            "android.view.InputDevice" to """
                package android.view;
                public final class InputDevice {
                    private final String name;
                    InputDevice(String name) { this.name = name; }
                    public String getName() { return name; }
                }
            """.trimIndent(),
            "android.view.InputEvent" to """
                package android.view;
                public abstract class InputEvent {
                    private final InputDevice device;
                    InputEvent(InputDevice device) { this.device = device; }
                    public final InputDevice getDevice() { return device; }
                }
            """.trimIndent(),
            "android.view.KeyEvent" to """
                package android.view;
                import java.util.*;
                public class KeyEvent extends InputEvent {
                    private static final Map<Integer, String> names = new HashMap<>();
                    private final int action, keyCode, scanCode;
                    public KeyEvent(int action, int keyCode, int scanCode, String device, String name) {
                        super(new InputDevice(device));
                        this.action = action; this.keyCode = keyCode; this.scanCode = scanCode;
                        names.put(keyCode, name);
                    }
                    public final int getAction() { return action; }
                    public final int getKeyCode() { return keyCode; }
                    public final int getScanCode() { return scanCode; }
                    public final int getRepeatCount() { return 0; }
                    public static String keyCodeToString(int keyCode) { return names.get(keyCode); }
                }
            """.trimIndent(),
        )
    }
}
