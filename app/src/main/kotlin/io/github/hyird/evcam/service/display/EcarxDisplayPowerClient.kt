package io.github.hyird.evcam.service.display

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.ecarx.venus.displaypower.IDisplayPowerService
import com.ecarx.venus.displaypower.IDisplayPowerServiceListener
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/** One registration. Binding, subscription and all vendor RPCs run on the serial IO dispatcher. */
internal class EcarxDisplayPowerClient(
    context: Context,
    scope: CoroutineScope,
    queries: CoroutineDispatcher,
    initiallyOn: Boolean,
    onChange: (Boolean, String) -> Unit,
) {
    private val app = context.applicationContext
    private val events = EcarxPowerEvents(scope, queries, initiallyOn, ::readState, onChange)
    private var subscription: Subscription? = null
    private var retryDelay = INITIAL_RETRY_MS

    fun broadcast(on: Boolean) = events.broadcast(on)
    fun close() = events.close()

    suspend fun listen() {
        val intent = Intent(ACTION_START_SERVICE).apply { component = ComponentName(PACKAGE_NAME, SERVICE_NAME) }
        while (currentCoroutineContext().isActive) {
            if (!listenOnce(intent)) return
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private suspend fun listenOnce(intent: Intent): Boolean {
        val binding = Binding()
        try {
            val accepted = try {
                app.bindService(intent, binding, Context.BIND_AUTO_CREATE)
            } catch (error: RuntimeException) {
                AppLog.e(TAG, "bind failed", error)
                false
            }
            if (!accepted) return true
            for (next in binding.updates) {
                unsubscribe()
                currentCoroutineContext().ensureActive()
                if (next == null) continue
                val listener = next.listener
                if (!events.owns(listener)) continue
                retryDelay = INITIAL_RETRY_MS
                subscription = listener
                val subscribed = rpc(listener, "subscribe") { listener.remote.subscribe(listener) }
                if (subscribed == false) AppLog.w(TAG, "display power subscription rejected")
                currentCoroutineContext().ensureActive()
                events.query(next.ticket)
            }
            return binding.retry
        } finally {
            // No suspension here: cancellation must still release the binding on the IO lane.
            binding.dispose()
            unsubscribe()
            try {
                // Android can retain the local dispatcher even when bindService returned false.
                app.unbindService(binding)
            } catch (error: IllegalArgumentException) {
                AppLog.w(TAG, "display power binding already removed", error)
            }
        }
    }

    private class Connected(val listener: Subscription, val ticket: Long)

    /** Framework callbacks are on main. Invalidate stale reads before handing work to IO. */
    private inner class Binding : ServiceConnection {
        val updates = Channel<Connected?>(Channel.CONFLATED)
        @Volatile private var active = true
        private var binder: IBinder? = null
        var retry = true
            private set

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!active || binder === service) return
            binder = service
            val listener = Subscription(service)
            val ticket = events.connect(listener) ?: return
            updates.trySend(Connected(listener, ticket))
        }

        // Android keeps the binding and reconnects it automatically.
        override fun onServiceDisconnected(name: ComponentName) = disconnect()

        private fun disconnect() {
            if (!active) return
            binder = null
            events.connect(null)
            updates.trySend(null)
        }

        override fun onBindingDied(name: ComponentName) = finish(rebind = true)
        override fun onNullBinding(name: ComponentName) = finish(rebind = false)

        private fun finish(rebind: Boolean) {
            if (!active) return
            retry = rebind
            disconnect()
            active = false
            updates.close()
        }

        fun dispose() {
            active = false
            events.connect(null)
            updates.cancel()
        }
    }

    private inner class Subscription(binder: IBinder) : IDisplayPowerServiceListener.Stub() {
        val remote: IDisplayPowerService by lazy(LazyThreadSafetyMode.NONE) { IDisplayPowerService.Stub.asInterface(binder) }

        override fun notifyDisplayPowerStateChanged(displayId: Int, newStatus: Int) {
            if (displayId == DISPLAY_ID_CSD) events.callback(this, newStatus)
        }
    }

    private fun unsubscribe() {
        val listener = subscription ?: return
        subscription = null
        rpc(listener, "unsubscribe") { listener.remote.unsubscribe(listener) }
    }

    private fun readState(): Int? {
        val listener = subscription ?: return null
        return rpc(listener, "read CSD power") { listener.remote.getDisplayPowerState(DISPLAY_ID_CSD) }
    }

    private inline fun <T> rpc(listener: Subscription, operation: String, call: () -> T): T? = try {
        call()
    } catch (error: RemoteException) {
        if (error is DeadObjectException) events.disconnect(listener)
        AppLog.e(TAG, "$operation failed", error)
        null
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "$operation failed", error)
        null
    }

    private companion object {
        const val TAG = "DisplayPowerClient"
        const val DISPLAY_ID_CSD = 0
        const val PACKAGE_NAME = "com.ecarx.venus.displaypower.service"
        const val SERVICE_NAME = "com.ecarx.venus.displaypower.service.DisplayPowerService"
        const val ACTION_START_SERVICE = "ecarx.venus.intent.action.START_DISPLAYPOWER_SERVICE"
        const val INITIAL_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 60_000L
    }
}
