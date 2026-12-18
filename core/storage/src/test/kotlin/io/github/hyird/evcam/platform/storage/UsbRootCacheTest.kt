package io.github.hyird.evcam.platform.storage

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsbRootCacheTest {
    @get:Rule val disks = TemporaryFolder()
    private var now = 0L
    private val roots = UsbRootCache { now }
    private val usb = SettingsSnapshot.Storage(location = "USB")
    private val remembered = mutableListOf<String?>()

    private fun resolve(storage: SettingsSnapshot.Storage, system: File? = null, mount: File? = null): File? =
        roots.resolve(storage, { system }, { mount }) { remembered.add(it) }

    @Test fun queuedSnapshotsNeverBorrowAnotherCustomPathOrNegativeResult() {
        val one = disks.newFolder("USB")
        val two = disks.newFolder("USB2")
        val first = usb.copy(customUsbPath = one.path)
        val second = usb.copy(customUsbPath = two.path)
        assertNull(resolve(usb))
        assertEquals(one, resolve(first, system = two))
        assertEquals(two, resolve(second, system = one))
        assertEquals(one, resolve(first))
        assertNull(resolve(usb))
        assertTrue(remembered.isEmpty())
    }

    @Test fun detectionHintIsSnapshotScopedAndCannotOverrideSystemOrCustomSelection() {
        val system = disks.newFolder("external")
        val manual = disks.newFolder("manual")
        val hint = disks.newFolder("hint")
        val hinted = usb.copy(detectedUsbPath = hint.path)
        assertEquals(hint, resolve(hinted, mount = manual))
        assertEquals(manual, resolve(hinted.copy(detectedUsbPath = manual.path)))
        assertEquals(system, resolve(hinted, system = system))
        assertEquals(manual, resolve(hinted.copy(customUsbPath = manual.path), system = system))
        assertEquals(listOf(system.path), remembered)
    }

    @Test fun onlyAbsoluteMountDirectoriesMayOverrideDetection() {
        val disk = disks.newFolder("data")
        val child = disks.newFolder("data", "child")
        val file = disks.newFile("not-a-mount")
        for (path in listOf(".", "/", "\u0000", file.path, "${child.path}/..", "${disk.path}/missing")) {
            assertEquals(child, resolve(usb.copy(customUsbPath = path), system = child))
        }
        assertEquals(disk, resolve(usb.copy(customUsbPath = "${disk.path}/"), system = child))
        assertEquals(StorageLocation.INTERNAL, StoragePathHelper.preferredLocation(usb.copy(location = "missing")))
        assertEquals(StorageLocation.PUBLIC_DCIM, StoragePathHelper.preferredLocation(usb.copy(location = "PUBLIC_DCIM")))
    }

    @Test fun ejectDuringQueryCannotPublishOrCacheOldDrive() {
        val removed = disks.newFolder("old")
        val replacement = disks.newFolder("new")
        val result = roots.resolve(usb, external = {
            roots.clear()
            resolve(usb, system = replacement)
            removed
        }, mounts = { null }, remember = { remembered.add(it) })
        assertNull(result)
        assertEquals(replacement, resolve(usb))
        assertEquals(listOf(replacement.path), remembered)
    }

    @Test fun negativeExpiryAndDisappearingDirectoriesDoNotPinFallback() {
        val drive = disks.newFolder("mounted")
        val replacement = disks.newFolder("replacement")
        assertNull(resolve(usb))
        now = 4_999L
        assertNull(resolve(usb.copy(reservedGb = 0), system = drive))
        now++
        assertEquals(drive, resolve(usb, system = drive))
        assertTrue(drive.delete())
        assertEquals(replacement, resolve(usb, mount = replacement))
    }
}
