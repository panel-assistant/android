package io.panelassistant.android

import android.graphics.Typeface
import android.os.Bundle
import io.panelassistant.android.DashboardRendererRig.Companion.allocate
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import javax.tools.ToolProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the panel's own settings screen does when its page asks a question, wants a file or hands one over.
 *
 * Runs the compiled [ConfigActivity.onCreate], unchanged, over a scripted Android: the activity base class, the
 * toolbar and the WebView are stand-ins loaded for this test alone. The WebView keeps what the screen gives it and
 * follows Android's rule for a page: with no WebChromeClient, `confirm()` answers no and `alert()` shows nothing;
 * with one, Android draws the dialog itself unless the client does. A file input needs a client that opens a
 * chooser, and a download needs a listener.
 */
class SettingsPagePromptsTest {
    @Test fun everythingThePageAsksForOnThePanelIsAnswered() = Screen().use { screen ->
        screen.open()

        assertEquals("the screen's page is wired as on a panel", "SettingsPageClient", screen.pageClient())
        assertEquals("nothing the page asks for is silently dropped", emptyList<String>(), screen.dropped())
    }

    /** Control: the same screen and the same assertion, once its page has the handlers. */
    @Test fun theSamePageWithItsHandlersDropsNothing() = Screen().use { screen ->
        screen.open()
        screen.giveHandlers()

        assertEquals("the screen's page is wired as on a panel", "SettingsPageClient", screen.pageClient())
        assertEquals("nothing the page asks for is silently dropped", emptyList<String>(), screen.dropped())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private class Screen : AutoCloseable {
        private val directory = scratchDirectory("settings-screen").toFile()
        private val parent = SettingsPagePromptsTest::class.java.classLoader
        private val loader: ClassLoader
        private val type: Class<*>
        private val activity: Any
        private val faces = PanelFont::class.java.getDeclaredField("faces").apply { isAccessible = true }
        private val facesBefore = faces.get(null)

        init {
            val files = ANDROID.map { (name, source) ->
                File(directory, name.replace('.', '/') + ".java").apply { parentFile.mkdirs(); writeText(source) }
            }
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "tests require a JDK" }
            compiler.getStandardFileManager(null, null, null).use { manager ->
                val classpath = listOf(android.content.Context::class.java, androidx.appcompat.app.ActionBar::class.java)
                    .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
                check(compiler.getTask(null, manager, null, listOf("-proc:none", "-classpath", classpath, "-d", directory.path), null,
                    manager.getJavaFileObjectsFromFiles(files)).call()) { "could not compile the scripted Android" }
            }
            loader = object : ClassLoader(parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    val isolated = name.startsWith("android.webkit.") || ISOLATED.any { name == it || name.startsWith("$it$") }
                    if (!isolated) return super.loadClass(name, resolve)
                    synchronized(this) {
                        val loaded = findLoadedClass(name) ?: run {
                            val path = name.replace('.', '/') + ".class"
                            val local = File(directory, path)
                            val bytes = if (local.exists()) local.readBytes() else
                                (parent.getResourceAsStream(path) ?: throw ClassNotFoundException(name)).use { it.readBytes() }
                            defineClass(name, bytes, 0, bytes.size)
                        }
                        if (resolve) resolveClass(loaded)
                        return loaded
                    }
                }
            }
            // The host has no fonts; the screen only passes these on.
            val face = allocate(Typeface::class.java)
            faces.set(null, faces.type.declaredConstructors.single { it.parameterCount == 3 }
                .apply { isAccessible = true }.newInstance(face, face, face))
            // The wait for the panel's own web server is posted here and never runs: no page is loaded.
            Dispatchers.setMain(StandardTestDispatcher())
            type = loader.loadClass("io.panelassistant.android.ConfigActivity")
            activity = type.getDeclaredConstructor().newInstance()
        }

        fun open() { lifecycle("onCreate", Bundle::class.java) }

        private val page: Any get() = type.getDeclaredField("web").apply { isAccessible = true }.get(activity)
        private fun ask(name: String): Any? = page.javaClass.getMethod(name).invoke(page)

        fun pageClient(): String? = ask("pageClient") as String?
        fun giveHandlers() { ask("giveHandlers") }
        fun dropped(): List<*> = ask("dropped") as List<*>

        private fun lifecycle(name: String, vararg parameters: Class<*>) {
            type.getDeclaredMethod(name, *parameters).apply { isAccessible = true }
                .invoke(activity, *arrayOfNulls<Any?>(parameters.size))
        }

        override fun close() {
            try {
                lifecycle("onDestroy")
            } finally {
                Dispatchers.resetMain()
                faces.set(null, facesBefore)
                directory.deleteRecursively()
            }
        }
    }

    private companion object {
        val ANDROID = listOf(
            "androidx.appcompat.app.AppCompatActivity" to """
                package androidx.appcompat.app;
                public class AppCompatActivity extends android.app.Activity {
                    private final android.content.res.Configuration configuration = new android.content.res.Configuration();
                    public ActionBar getSupportActionBar() { return null; }
                    @Override public String getString(int id) { return "text"; }
                    @Override public android.content.pm.ApplicationInfo getApplicationInfo() {
                        return new android.content.pm.ApplicationInfo();
                    }
                    @Override public android.content.res.Resources getResources() {
                        return new android.content.res.Resources(null, null, null) {
                            @Override public android.content.res.Configuration getConfiguration() { return configuration; }
                        };
                    }
                }
            """.trimIndent(),
            "androidx.appcompat.content.res.AppCompatResources" to """
                package androidx.appcompat.content.res;
                public class AppCompatResources {
                    public static android.graphics.drawable.Drawable getDrawable(android.content.Context context, int id) { return null; }
                }
            """.trimIndent(),
            "androidx.appcompat.widget.Toolbar" to """
                package androidx.appcompat.widget;
                import android.view.Menu;
                import android.view.MenuItem;
                import java.lang.reflect.Proxy;
                public class Toolbar extends android.widget.FrameLayout {
                    private static final MenuItem ITEM = (MenuItem) Proxy.newProxyInstance(MenuItem.class.getClassLoader(),
                        new Class<?>[]{MenuItem.class}, (p, m, a) -> m.getReturnType() == MenuItem.class ? p : null);
                    private static final Menu MENU = (Menu) Proxy.newProxyInstance(Menu.class.getClassLoader(),
                        new Class<?>[]{Menu.class}, (p, m, a) -> m.getReturnType() == MenuItem.class ? ITEM : null);
                    public Toolbar(android.content.Context context) { super(context); }
                    public void setTitle(CharSequence title) {}
                    public CharSequence getTitle() { return null; }
                    public void setSubtitle(CharSequence subtitle) {}
                    public void setNavigationIcon(android.graphics.drawable.Drawable icon) {}
                    public void setNavigationContentDescription(CharSequence description) {}
                    public void setNavigationOnClickListener(android.view.View.OnClickListener listener) {}
                    public Menu getMenu() { return MENU; }
                }
            """.trimIndent(),
            "android.webkit.WebSettings" to """
                package android.webkit;
                public class WebSettings {
                    public String getUserAgentString() { return "Android"; }
                    public void setUserAgentString(String value) {}
                    public void setJavaScriptEnabled(boolean on) {}
                    public void setDomStorageEnabled(boolean on) {}
                    public void setAllowContentAccess(boolean on) {}
                    public void setAllowFileAccess(boolean on) {}
                }
            """.trimIndent(),
            "android.webkit.WebView" to """
                package android.webkit;
                import java.util.ArrayList;
                import java.util.List;
                public class WebView extends android.widget.FrameLayout {
                    private final WebSettings settings = new WebSettings();
                    private WebViewClient client;
                    private WebChromeClient chrome;
                    private DownloadListener downloads;
                    public WebView(android.content.Context context) { super(context); }
                    public WebSettings getSettings() { return settings; }
                    public void setWebViewClient(WebViewClient client) { this.client = client; }
                    public void setWebChromeClient(WebChromeClient chrome) { this.chrome = chrome; }
                    public void setDownloadListener(DownloadListener downloads) { this.downloads = downloads; }
                    public void destroy() {}

                    public String pageClient() { return client == null ? null : client.getClass().getSimpleName(); }

                    /** What a page can ask for that this WebView would drop without a word. */
                    public List<String> dropped() throws Exception {
                        List<String> dropped = new ArrayList<>();
                        if (chrome == null) { dropped.add("confirm()"); dropped.add("alert()"); }
                        if (chrome == null || !opensFileChooser()) dropped.add("file chooser");
                        if (downloads == null) dropped.add("download");
                        return dropped;
                    }

                    /** Android's own client opens no chooser. */
                    private boolean opensFileChooser() throws Exception {
                        return chrome.getClass().getMethod("onShowFileChooser", WebView.class, ValueCallback.class,
                            WebChromeClient.FileChooserParams.class).getDeclaringClass() != WebChromeClient.class;
                    }

                    public void giveHandlers() {
                        setWebChromeClient(new Chooser());
                        setDownloadListener((url, agent, disposition, type, length) -> {});
                    }

                    public static class Chooser extends WebChromeClient {
                        @Override public boolean onShowFileChooser(WebView view, ValueCallback<android.net.Uri[]> file,
                            FileChooserParams wanted) { return true; }
                    }
                }
            """.trimIndent(),
        )
        val ISOLATED = ANDROID.map { it.first } +
            listOf("io.panelassistant.android.ConfigActivity", "io.panelassistant.android.SettingsPageClient")
    }
}
