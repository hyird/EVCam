package io.github.hyird.evcam.plugin

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

internal class StatusBarContextResolver(
    private val appPackage: String,
    private val tag: String,
) {
    fun resourceContext(pluginContext: Context?, hostContext: Context?): Context? {
        if (pluginContext?.packageName == appPackage || hostContext == null) return pluginContext
        return try {
            hostContext.createPackageContext(appPackage, 0)
        } catch (error: PackageManager.NameNotFoundException) {
            Log.w(tag, "createPackageContext failed", error)
            pluginContext
        }
    }

    fun hostContextOrNull(sysuiContext: Context?): Context? = sysuiContext ?: initialApplication()

    private fun initialApplication(): Context? = try {
        val appGlobals = Class.forName("android.app.AppGlobals")
        appGlobals.getMethod("getInitialApplication").invoke(null) as? Context
    } catch (error: ReflectiveOperationException) {
        Log.w(tag, "getInitialApplication failed", error)
        null
    }
}
