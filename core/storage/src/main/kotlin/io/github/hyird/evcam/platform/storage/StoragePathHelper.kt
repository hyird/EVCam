package io.github.hyird.evcam.platform.storage

import android.content.Context
import android.os.Environment
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.settings.settingsStore
import java.io.File

object StoragePathHelper {
    enum class StorageLocation { INTERNAL, USB, PUBLIC_DCIM }

    private const val OUTPUT_DIR_NAME = "EVCam_Video"
    private const val RECORDINGS_DIR = "recordings"
    private const val PHOTO_DIR_NAME = "EVCam_Photo"

    fun preferredLocation(storage: SettingsSnapshot.Storage): StorageLocation =
        StorageLocation.entries.firstOrNull { it.name == storage.location } ?: StorageLocation.INTERNAL

    fun clearCache() = UsbStorageDetector.clearCache()

    fun availableUsbMount(context: Context): File? =
        UsbStorageDetector.availableUsbVideoDir(context, context.settingsStore.current.storage, OUTPUT_DIR_NAME)

    fun availableUsbPhotoMount(context: Context): File? =
        UsbStorageDetector.availableUsbPhotoDir(context, context.settingsStore.current.storage, PHOTO_DIR_NAME)

    fun storageDebugInfo(context: Context): List<String> =
        UsbStorageDetector.debugInfo(context, context.settingsStore.current.storage, OUTPUT_DIR_NAME)

    data class RecordingTarget(val location: StorageLocation, val directory: File)

    fun recordingTarget(
        context: Context,
        storage: SettingsSnapshot.Storage,
        location: StorageLocation = preferredLocation(storage),
    ): RecordingTarget {
        val root = when (location) {
            StorageLocation.USB -> UsbStorageDetector.availableUsbVideoDir(context, storage, OUTPUT_DIR_NAME)
            StorageLocation.INTERNAL -> internalDir(context)
            StorageLocation.PUBLIC_DCIM -> publicDcimDir()
        }
        // Rolling cleanup is scoped to the new recording directory, never the old library.
        val directory = File(root ?: internalDir(context), RECORDINGS_DIR).apply { mkdirs() }
        return RecordingTarget(if (root == null) StorageLocation.INTERNAL else location, directory)
    }

    fun playbackScanDirs(context: Context): List<File> {
        val dirs = mutableListOf(internalDir(context), publicDcimDir())
        availableUsbMount(context)?.let { dirs += it }
        return dirs
            .distinctBy { it.toPath().toAbsolutePath().normalize().toString() }
            .map { File(it, RECORDINGS_DIR) }
            .filter { it.isDirectory && it.canRead() }
    }

    fun photoDir(context: Context): File = File(
        context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: File(context.filesDir, Environment.DIRECTORY_PICTURES),
        PHOTO_DIR_NAME
    ).apply { mkdirs() }

    fun photoScanDirs(context: Context): List<File> {
        val dirs = mutableListOf(photoDir(context), publicDcimPhotoDir())
        availableUsbPhotoMount(context)?.let { dirs += it }
        return dirs
            .distinctBy { it.toPath().toAbsolutePath().normalize().toString() }
            .filter { it.isDirectory && it.canRead() }
    }

    fun saveLocation(context: Context, location: StorageLocation) {
        StorageLocationSettings.setSelectedLocation(context, location)
    }

    private fun internalDir(context: Context): File = File(
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, Environment.DIRECTORY_MOVIES),
        OUTPUT_DIR_NAME
    )

    private fun publicDcimDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
        OUTPUT_DIR_NAME
    )

    private fun publicDcimPhotoDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
        PHOTO_DIR_NAME
    )

}
