package io.github.hyird.evcam.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
class VersionUpdateManagerTest {
    @get:Rule val dir = TemporaryFolder()
    private val coordinator = UpdateCoordinator()
    private val content = byteArrayOf(10, 20, 30)
    private val digest = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
    private val release = AppRelease.parse(
        """{"versionName":"1.0.1","versionCode":2,"size":${content.size},"sha256":"$digest"}""",
    )

    private inner class Downloads : UpdateOperations {
        override val versionName = "1.0.0"
        var progress: ((Int) -> Unit)? = null
        var downloading: CompletableDeferred<Unit>? = null
        var rejectSignature = false

        override suspend fun check() = release

        override suspend fun download(release: AppRelease, progress: (Int) -> Unit): File {
            this.progress = progress
            progress(40)
            downloading?.await()
            return File(dir.root, release.assetName).apply { writeBytes(content) }
        }

        override suspend fun verify(apk: File, release: AppRelease) {
            if (!UpdateClient(Job()).matches(apk, release)) throw UpdateClient.InvalidDigest()
            if (rejectSignature) throw InvalidApk()
        }
    }

    private inner class Session(scope: TestScope, owner: UpdateCoordinator = coordinator) {
        val downloads = Downloads()
        val lifetime = SupervisorJob(scope.backgroundScope.coroutineContext.job)
        val returned = CompletableDeferred<Unit>()
        val pauseFinished = CompletableDeferred<Unit>()
        var finishFailed = false
        var activeLeases = 0
        var resumes = 0
        var failInstall = false
        val launched = mutableListOf<InstallMethod>()
        val updates = VersionUpdateManager(
            operations = downloads,
            coordinator = owner,
            scope = scope.backgroundScope + lifetime,
            acquireRecording = {
                // Simulate recording finishing concurrently with destruction of the activity.
                withContext(NonCancellable) { pauseFinished.await() }
                if (finishFailed) null else {
                    activeLeases++
                    AutoCloseable { activeLeases--; resumes++ }
                }
            },
            installByAdb = { _, _, log ->
                log("传输中")
                waitForInstaller(InstallMethod.ADB)
                !failInstall
            },
            installManually = {
                waitForInstaller(InstallMethod.MANUAL)
                if (failInstall) throw SecurityException()
            },
        )
        val state get() = updates.state.value

        private suspend fun waitForInstaller(method: InstallMethod) {
            assertEquals(1, activeLeases)
            launched.add(method)
            returned.await()
        }
    }

    private fun TestScope.offer(session: Session): UpdateState.Available {
        session.updates.checkUpdate()
        runCurrent()
        return session.state as UpdateState.Available
    }

    private fun TestScope.download(session: Session): UpdateState.Ready {
        session.updates.download(offer(session))
        runCurrent()
        return session.state as UpdateState.Ready
    }

    @Test fun cancelledDownloadCannotOverwriteANewOfferOrPauseRecording() = runTest {
        val session = Session(this)
        session.pauseFinished.complete(Unit)
        session.downloads.downloading = CompletableDeferred()
        val offer = offer(session)
        session.updates.download(offer)
        runCurrent()
        assertEquals(40, (session.state as UpdateState.Downloading).percent)
        val lateProgress = requireNotNull(session.downloads.progress)
        session.updates.cancelDownload(offer)
        session.downloads.downloading = null
        val replacement = download(session)
        lateProgress(99)
        session.updates.cancelDownload(offer)
        session.updates.download(offer)
        runCurrent()
        assertSame(replacement, session.state)
        assertEquals(0, session.activeLeases)
        assertEquals(0, session.resumes)
    }

    @Test fun changedFileOrRejectedSignatureDoesNotPauseOrReachEitherInstaller() = runTest {
        for (method in InstallMethod.entries) {
            val session = Session(this)
            session.pauseFinished.complete(Unit)
            val ready = download(session)
            ready.apk.writeBytes(content.reversedArray())
            session.updates.install(ready, method)
            runCurrent()
            val digestFailure = session.state as UpdateState.Notice
            assertTrue(digestFailure.message.contains("校验失败"))
            session.updates.dismiss(digestFailure)
            session.downloads.rejectSignature = true
            session.updates.install(download(session), method)
            runCurrent()
            assertTrue((session.state as UpdateState.Notice).message.contains("签名"))
            assertTrue(session.launched.isEmpty())
            assertEquals(0, session.resumes)
        }
    }

    @Test fun bothInstallersWaitForFinalizationAndReportFailureWithoutLaunching() = runTest {
        for (method in InstallMethod.entries) {
            val session = Session(this)
            session.finishFailed = true
            session.updates.install(download(session), method)
            runCurrent()
            assertSame(UpdateState.Preparing, session.state)
            assertTrue(session.launched.isEmpty())
            session.pauseFinished.complete(Unit)
            runCurrent()
            assertTrue((session.state as UpdateState.Notice).message.contains("录像收尾失败"))
            assertTrue(session.launched.isEmpty())
        }
    }

    @Test fun installerHoldsLeaseUntilReturnAndRejectsStaleAndRepeatedClicks() = runTest {
        for (method in InstallMethod.entries) {
            val session = Session(this)
            val stale = download(session)
            session.updates.dismiss(stale)
            val ready = download(session)
            session.updates.install(stale, method)
            assertSame(ready, session.state)
            session.updates.install(ready, method)
            session.updates.install(ready, InstallMethod.MANUAL)
            session.pauseFinished.complete(Unit)
            runCurrent()
            session.updates.install(ready, InstallMethod.ADB)
            session.updates.checkUpdate()
            session.updates.dismiss(session.state)
            runCurrent()
            assertEquals(1, session.activeLeases)
            assertEquals(listOf(method), session.launched)
            if (method == InstallMethod.MANUAL) assertSame(UpdateState.ManualInstall, session.state)
            else assertEquals("传输中\n", (session.state as UpdateState.AdbInstall).log)
            session.returned.complete(Unit)
            runCurrent()
            assertEquals(0, session.activeLeases)
            assertEquals(1, session.resumes)
            if (method == InstallMethod.MANUAL) assertSame(UpdateState.Idle, session.state)
            else assertEquals(true, (session.state as UpdateState.AdbInstall).success)
        }
    }

    @Test fun adbFailureAndDeniedManualLaunchReleaseBeforeDisplayingFailure() = runTest {
        for (method in InstallMethod.entries) {
            val session = Session(this)
            session.failInstall = true
            session.pauseFinished.complete(Unit)
            session.returned.complete(Unit)
            session.updates.install(download(session), method)
            runCurrent()
            assertEquals(1, session.resumes)
            assertEquals(0, session.activeLeases)
            if (method == InstallMethod.MANUAL) assertTrue((session.state as UpdateState.Notice).message.contains("允许"))
            else assertEquals(false, (session.state as UpdateState.AdbInstall).success)
        }
    }

    @Test fun exceptionalAdbCompletionReleasesAndAllowsAnotherActivityToRetry() = runTest {
        val session = Session(this)
        val other = Session(this)
        session.pauseFinished.complete(Unit)
        session.updates.install(download(session), InstallMethod.ADB)
        runCurrent()
        other.pauseFinished.complete(Unit)
        other.updates.install(download(other), InstallMethod.MANUAL)
        runCurrent()
        val notice = other.state as UpdateState.Notice
        assertTrue(notice.message.contains("正在安装"))
        assertTrue(other.launched.isEmpty())
        session.returned.completeExceptionally(IOException("transfer failed"))
        runCurrent()
        assertTrue(session.state is UpdateState.Notice)
        assertEquals(1, session.resumes)
        other.updates.dismiss(notice)
        other.updates.install(download(other), InstallMethod.MANUAL)
        runCurrent()
        assertEquals(listOf(InstallMethod.MANUAL), other.launched)
        other.returned.complete(Unit)
        runCurrent()
        assertEquals(1, other.resumes)
    }

    @Test fun cancellationKeepsOtherPagesOutUntilTheOldRecordingLeaseIsReleased() = runTest {
        val old = Session(this)
        val replacement = Session(this)
        val independent = Session(this, UpdateCoordinator())
        old.updates.install(download(old), InstallMethod.ADB)
        runCurrent()
        old.lifetime.cancel()
        replacement.pauseFinished.complete(Unit)
        replacement.updates.install(download(replacement), InstallMethod.MANUAL)
        runCurrent()
        val busy = replacement.state as UpdateState.Notice
        assertTrue(busy.message.contains("正在安装"))
        assertTrue(replacement.launched.isEmpty())
        assertEquals(0, replacement.activeLeases)

        independent.pauseFinished.complete(Unit)
        independent.updates.install(download(independent), InstallMethod.ADB)
        runCurrent()
        assertEquals(listOf(InstallMethod.ADB), independent.launched)

        old.pauseFinished.complete(Unit)
        runCurrent()
        assertTrue(old.launched.isEmpty())
        assertEquals(1, old.resumes)
        replacement.updates.dismiss(busy)
        replacement.updates.install(download(replacement), InstallMethod.MANUAL)
        runCurrent()
        assertEquals(listOf(InstallMethod.MANUAL), replacement.launched)
        independent.returned.complete(Unit)
        replacement.returned.complete(Unit)
        runCurrent()
        assertEquals(1, independent.resumes)
        assertEquals(1, replacement.resumes)
    }

    @Test fun destructionWhileAcquiringOrWaitingForEitherInstallerReleasesExactlyOnce() = runTest {
        for (method in InstallMethod.entries) {
            for (duringAcquisition in listOf(true, false)) {
                val session = Session(this)
                if (!duringAcquisition) session.pauseFinished.complete(Unit)
                session.updates.install(download(session), method)
                runCurrent()
                assertEquals(!duringAcquisition, session.launched.isNotEmpty())
                session.lifetime.cancel()
                session.pauseFinished.complete(Unit)
                runCurrent()
                assertEquals(0, session.activeLeases)
                assertEquals(1, session.resumes)
                assertSame(UpdateState.Idle, session.state)
                if (duringAcquisition) assertTrue(session.launched.isEmpty())
                session.returned.complete(Unit)
                runCurrent()
                assertFalse(session.lifetime.isActive)
                assertEquals(1, session.resumes)
            }
        }
    }
}
