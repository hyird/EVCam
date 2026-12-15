package io.github.hyird.evcam.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeDiagnosticsTest {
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
