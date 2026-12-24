package io.panelassistant.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Android 11 keeps the replaced app file on disk after an update when it draws a window for a starting home screen. */
class HomeScreenThemeTest {
    // Source-text reason: Android reads a start window from the manifest and the theme, before any app code runs.
    private fun elements(path: String, tag: String): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(path)).getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.named(tag: String, name: String): Element? {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }.firstOrNull { it.anyName() == name }
    }

    private fun Element.anyName() = getAttribute("name").ifEmpty { getAttribute("android:name") }

    @Test fun noScreenThatCanBeTheHomeScreenShowsAnEmptyWindowWhileItStarts() {
        val styles = File("src/main/res/values").listFiles().orEmpty().filter { it.extension == "xml" }
            .flatMap { elements(it.path, "style") }.associateBy { it.anyName() }
        fun startWindowOff(style: String): Boolean {
            val theme = styles[style] ?: return false
            return theme.named("item", "android:windowDisablePreview")?.textContent?.trim()?.toBoolean()
                ?: startWindowOff(theme.getAttribute("parent"))
        }
        val home = elements("src/main/AndroidManifest.xml", "activity")
            .filter { it.named("category", "android.intent.category.HOME") != null }
        assertTrue("the app has home screens", home.isNotEmpty())
        assertEquals(
            emptyList<String>(),
            home.filterNot { startWindowOff(it.getAttribute("android:theme").removePrefix("@style/")) }.map { it.anyName() },
        )
    }
}
