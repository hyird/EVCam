package io.github.hyird.evcam.media

import android.graphics.Color
import android.graphics.PixelFormat
import android.media.ImageReader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.media.jni.ControlSubscription
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.MetricLayout
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeDiagnosticsTest {
    @Test fun firstImageAndExpiryWakeTheControlOwnerWithoutPolling() = runBlocking {
        val handle = GlesNative.create()
        check(handle != 0L) { GlesNative.getLastError() }
        try {
            val wakes = Channel<Unit>(Channel.CONFLATED)
            val snapshot = NativeMetricsSnapshot()
            checkNotNull(ControlSubscription.open(handle) { wakes.trySend(Unit) }).use {
                val surface = checkNotNull(GlesNative.createInputSurface(handle, 0, 160, 120))
                try {
                    val canvas = surface.lockCanvas(null)
                    canvas.drawColor(Color.GREEN)
                    surface.unlockCanvasAndPost(canvas)
                    withTimeout(5_000) { wakes.receive() }
                    snapshot.read(handle)
                    assertTrue(snapshot.online(0))
                    assertEquals(1L, snapshot.latched(0))
                    // The deadline belongs to the native looper, even with no subsequent frame.
                    withTimeout(6_000) { wakes.receive() }
                    snapshot.read(handle)
                    assertFalse(snapshot.online(0))
                    assertEquals(1L, snapshot.latched(0))
                } finally {
                    surface.release()
                }
            }
        } finally {
            GlesNative.release(handle)
        }
    }

    @Test fun recreatedInputsAndPreviewSurfacesOnlyBecomeReadyAfterPresentation() = runBlocking {
        val handle = GlesNative.create()
        check(handle != 0L) { GlesNative.getLastError() }
        try {
            val wakes = Channel<Unit>(Channel.CONFLATED)
            val snapshot = NativeMetricsSnapshot()
            suspend fun awaitEdge(ready: () -> Boolean) = withTimeout(5_000) {
                do {
                    wakes.receive()
                    snapshot.read(handle)
                } while (!ready())
            }
            checkNotNull(ControlSubscription.open(handle) { wakes.trySend(Unit) }).use {
                repeat(8) { cycle ->
                    val input = checkNotNull(GlesNative.createInputSurface(handle, 0, 160, 120))
                    try {
                        val canvas = input.lockCanvas(null)
                        canvas.drawColor(if (cycle % 2 == 0) Color.GREEN else Color.BLUE)
                        input.unlockCanvasAndPost(canvas)
                        awaitEdge { snapshot.online(0) }
                        assertEquals(cycle + 1L, snapshot.latched(0))
                        ImageReader.newInstance(320, 240, PixelFormat.RGBA_8888, 3).use { output ->
                            check(GlesNative.setComposite(handle, output.surface))
                            try {
                                awaitEdge { snapshot.readyOutputs and 1L != 0L }
                                assertTrue(snapshot.compositeFrames > 0)
                            } finally {
                                check(GlesNative.setComposite(handle, null))
                            }
                            awaitEdge { snapshot.boundOutputs == 0L }
                            assertEquals(0L, snapshot.readyOutputs)
                        }
                    } finally {
                        input.release()
                        GlesNative.destroyInput(handle, 0)
                    }
                    awaitEdge { !snapshot.online(0) }
                }
            }
        } finally {
            GlesNative.release(handle)
        }
    }

    @Test fun incompatibleMetricsLeaveLastSnapshotUntouched() {
        val handle = GlesNative.create()
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val words = MetricLayout.HEADER_SIZE + CAMERA_SLOT_COUNT * MetricLayout.STRIDE
            val snapshot = LongArray(words) { -42L }
            assertFalse(GlesNative.readMetrics(handle, MetricLayout.VERSION + 1, snapshot))
            assertTrue(snapshot.all { it == -42L })
            for (length in listOf(words - 1, words + 1)) {
                val invalid = LongArray(length) { -42L }
                assertFalse(GlesNative.readMetrics(handle, MetricLayout.VERSION, invalid))
                assertTrue(invalid.all { it == -42L })
            }
            assertTrue(GlesNative.readMetrics(handle, MetricLayout.VERSION, snapshot))
            assertEquals(0L, snapshot[MetricLayout.ONLINE_MASK])
            assertEquals(0L, snapshot[MetricLayout.ACTIVE])
        } finally {
            if (handle != 0L) GlesNative.release(handle)
        }
    }

    @Test fun failedPublicationIsInPrivateSessionAndUploadWithoutLogcat() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        AppLog.init(app)
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "publication").toFile()
        try {
            assertTrue(GlesNative.isLoaded)
            assertTrue(GlesNative.probePublication(dir.absolutePath))
            assertTrue(dir.listFiles()!!.isEmpty())
            val notDir = File(dir, "不是目录").apply { writeText("keep") }
            assertFalse(GlesNative.probePublication(notDir.absolutePath))
            val error = GlesNative.getLastError()
            assertTrue(error.contains(notDir.name))
            val upload = AppLog.collectCurrentLogs(app).takeWhile { !it.startsWith("=== Process Logcat") }
            val line = upload.single { it.endsWith("E/EVCamMedia: $error") }
            assertTrue(File(app.filesDir, "logs/current_session.log").readLines().contains(line))
            assertEquals("keep", notDir.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
