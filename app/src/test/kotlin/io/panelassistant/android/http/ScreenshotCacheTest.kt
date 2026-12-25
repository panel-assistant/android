package io.panelassistant.android.http

import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenshotCacheTest {
    @Test fun aPictureAPowerCutDamagedIsNotServedAndTheNextCaptureReplacesIt() {
        val directory = scratchDirectory("screenshots").toFile()
        val png = ByteArray(127) { it.toByte() }
        for (damaged in listOf(ByteArray(0), png.copyOf(63), ByteArray(127))) {
            val id = ScreenshotCache(directory).store(png)!!
            File(directory, "panel-screenshots/$id.png").writeBytes(damaged)
            assertNull(ScreenshotCache(directory).read(id))
            ScreenshotCache(directory).store(png)
            assertArrayEquals(png, ScreenshotCache(directory).read(id))
        }
    }
}
