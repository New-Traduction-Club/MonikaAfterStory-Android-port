package org.renpy.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MaicaAndroidBridgeTest {

    @Test
    fun `calculateFitDimensions shrinks landscape image proportionally`() {
        val (w, h) = MaicaAndroidBridge.calculateFitDimensions(1200, 600, 600, 300)
        assertEquals(600, w)
        assertEquals(300, h)
    }

    @Test
    fun `calculateFitDimensions shrinks portrait image to maxHeight`() {
        val (w, h) = MaicaAndroidBridge.calculateFitDimensions(400, 1200, 600, 300)
        assertEquals(100, w)
        assertEquals(300, h)
    }

    @Test
    fun `calculateFitDimensions never upscales images smaller than bounds`() {
        val (w, h) = MaicaAndroidBridge.calculateFitDimensions(200, 150, 600, 300)
        assertEquals(200, w)
        assertEquals(150, h)
    }

    @Test
    fun `calculateFitDimensions clamps extreme aspect ratios to at least 1px`() {
        val (w, h) = MaicaAndroidBridge.calculateFitDimensions(4000, 5, 600, 300)
        assertEquals(600, w)
        assertTrue(h in 1..300)
    }

    @Test
    fun `calculateInSampleSize picks largest power of two keeping target coverage`() {
        assertEquals(4, MaicaAndroidBridge.calculateInSampleSize(4000, 3000, 600, 300))
        assertEquals(1, MaicaAndroidBridge.calculateInSampleSize(500, 200, 600, 300))
        assertEquals(2, MaicaAndroidBridge.calculateInSampleSize(1600, 900, 600, 300))
    }

    @Test
    fun `openImagePicker with null activity completes immediately without path`() {
        val reqId = MaicaAndroidBridge.openImagePicker(null)
        assertTrue(reqId > 0)
        assertTrue(MaicaAndroidBridge.isImagePickDone(reqId))
        assertEquals("", MaicaAndroidBridge.getPickedImagePath(reqId))
    }

    @Test
    fun `generateThumbnail returns false on missing source or invalid dimensions`() {
        assertFalse(MaicaAndroidBridge.generateThumbnail(null, "/tmp/out.png", 600, 300))
        assertFalse(MaicaAndroidBridge.generateThumbnail("/nonexistent/img.png", "/tmp/out.png", 600, 300))
        assertFalse(MaicaAndroidBridge.generateThumbnail("/nonexistent/img.png", "/tmp/out.png", 0, 300))
    }

    @Test
    fun `buildBootstrapScript contains all three MAICA compatibility hooks`() {
        val script = MaicaAndroidBridge.buildBootstrapScript(File("/data/user/0/app/files/monikaafterstory-masl-edition"))

        assertTrue(script.contains("init -1000 python:"))
        assertTrue(script.contains("ANDROID_MASBASE"))
        assertTrue(script.contains("build.time = ${MaicaAndroidBridge.MIN_COMPATIBLE_BUILD_TIMESTAMP}"))
        assertTrue(script.contains("class select_image(object):"))
        assertTrue(script.contains("self.is_selecting = True"))
        assertTrue(script.contains("self.image_path = None"))
        assertTrue(script.contains("autoclass(str(\"org.renpy.android.PythonSDLActivity\"))"))
        assertTrue(script.contains("activity_cls.openImagePicker()"))
        assertTrue(script.contains("renpy.restart_interaction()"))
        assertTrue(script.contains("init 10 python:"))
        assertTrue(script.contains("MAICAVistaFilesManager"))
        assertTrue(script.contains("autoclass(str(\"org.renpy.android.MaicaAndroidBridge\"))"))
        assertTrue(script.contains("bridge_cls.generateThumbnail("))
    }
}
