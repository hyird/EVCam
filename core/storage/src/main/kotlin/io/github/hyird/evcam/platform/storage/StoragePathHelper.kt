package io.github.hyird.evcam.platform.storage

import android.content.Context
import android.os.Environment
import java.io.File

object StoragePathHelper {
    enum class StorageLocation { INTERNAL, USB, PUBLIC_DCIM }

    private const val OUTPUT_DIR_NAME = "EVCam_Video"
    private const val RECORDINGS_DIR = "recordings"
    private const val PHOTO_DIR_NAME = "EVCam_Photo"

    fun preferredLocation(context: Context): StorageLocation =
        StorageLocationSettings.selectedLocation(context)

    fun clearCache() = UsbStorageDetector.clearCache()

    fun availableUsbMount(context: Context): File? =
        UsbStorageDetector.availableUsbVideoDir(context, OUTPUT_DIR_NAME)

    fun availableUsbPhotoMount(context: Context): File? =
        UsbStorageDetector.availableUsbPhotoDir(context, PHOTO_DIR_NAME)

    fun storageDebugInfo(context: Context): List<String> =
        UsbStorageDetector.debugInfo(context, OUTPUT_DIR_NAME)

    data class RecordingTarget(val location: StorageLocation, val directory: File)

    fun recordingTarget(context: Context, location: StorageLocation = preferredLocation(context)): RecordingTarget {
        val root = when (location) {
            StorageLocation.USB -> availableUsbMount(context) ?: return recordingTarget(context, StorageLocation.INTERNAL)
            StorageLocation.INTERNAL -> internalDir(context)
            StorageLocation.PUBLIC_DCIM -> publicDcimDir()
        }
        // Rolling cleanup is scoped to the new recording directory, never the old library.
        return RecordingTarget(location, File(root, RECORDINGS_DIR).apply { mkdirs() })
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
