package io.github.hyird.evcam.plugin

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import android.util.Log

internal class StatusBarUserActionDispatcher(private val tag: String) {
    fun sendBroadcast(context: Context, intent: Intent) {
        if (!dispatch(context, intent, "sendBroadcastAsUser")) context.sendBroadcast(intent)
    }

    fun startActivity(context: Context, intent: Intent) {
        if (!dispatch(context, intent, "startActivityAsUser")) context.startActivity(intent)
    }

    // SystemUI may serve multiple users. Resolve the current one on each click, never assume user 0.
    private fun dispatch(context: Context, intent: Intent, method: String): Boolean {
        try {
            val userId = ActivityManager::class.java.getMethod("getCurrentUser").invoke(null) as Int
            val user = UserHandle::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).newInstance(userId)
            Context::class.java.getMethod(method, Intent::class.java, UserHandle::class.java)
                .invoke(context, intent, user)
            return true
        } catch (error: ReflectiveOperationException) {
            Log.w(tag, "$method unavailable, using context user", error)
        } catch (error: SecurityException) {
            Log.w(tag, "$method denied, using context user", error)
        }
        return false
    }
}
