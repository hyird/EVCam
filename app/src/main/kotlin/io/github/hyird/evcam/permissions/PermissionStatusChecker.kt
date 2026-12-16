package io.github.hyird.evcam.permissions

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService

internal object PermissionStatusChecker {
    private const val ACCESSIBILITY_BIND_GRACE_MS = 15_000L
    private const val ACCESSIBILITY_REBIND_COOLDOWN_MS = 5 * 60_000L
    private val processStartedAtMs = SystemClock.elapsedRealtime()
    @Volatile private var lastRebindAttemptAtMs = 0L

    fun missing(context: Context, includeUnboundAccessibility: Boolean = false): Set<AppPermission> = buildSet {
        if (!hasCameraPermission(context)) add(AppPermission.CAMERA)
        if (!hasNotificationPermission(context)) add(AppPermission.NOTIFICATIONS)
        if (!hasMediaPermissions(context)) add(AppPermission.MEDIA)
        if (!hasAllFilesAccess()) add(AppPermission.ALL_FILES)
        if (!canDrawOverlays(context)) add(AppPermission.OVERLAY)
        if (!hasUsageStatsPermission(context)) add(AppPermission.USAGE_STATS)
        if (!isIgnoringBatteryOptimizations(context)) add(AppPermission.BATTERY)
        if (!isAccessibilityEnabled(context) || (includeUnboundAccessibility && needsAccessibilityRebind(context))) {
            add(AppPermission.ACCESSIBILITY)
        }
    }

    fun markAccessibilityRebindAttempted(nowMs: Long = SystemClock.elapsedRealtime()) {
        lastRebindAttemptAtMs = nowMs
    }

    fun needsAccessibilityRebind(context: Context, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!isAccessibilityEnabled(context) || KeepAliveAccessibilityService.isConnected) return false
        if (nowMs - processStartedAtMs < ACCESSIBILITY_BIND_GRACE_MS) return false
        return lastRebindAttemptAtMs == 0L || nowMs - lastRebindAttemptAtMs >= ACCESSIBILITY_REBIND_COOLDOWN_MS
    }

    fun hasCameraPermission(context: Context): Boolean =
        hasPermission(context, Manifest.permission.CAMERA)

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)

    fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun hasMediaPermissions(context: Context): Boolean = when {
        hasAllFilesAccess() -> true
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> hasPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> hasPermission(context, Manifest.permission.READ_MEDIA_VIDEO) &&
            hasPermission(context, Manifest.permission.READ_MEDIA_IMAGES)
    }

    fun mediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    @Suppress("DEPRECATION")
    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        if (!enabled) return false
        val services = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return hasAccessibilityService(services, context.packageName, KeepAliveAccessibilityService::class.java.name)
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
