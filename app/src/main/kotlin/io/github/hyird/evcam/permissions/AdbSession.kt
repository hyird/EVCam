package io.github.hyird.evcam.permissions

import android.content.Context
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One operation owns its client, including any reconnects. Patrol never uses the interactive handshake. */
internal class AdbSession private constructor(
    val client: AdbTcpClient,
    val log: (String) -> Unit,
) {
    val userId = Process.myUid() / ANDROID_PER_USER_UID_RANGE

    fun connect(): Boolean {
        client.resetSession()
        client.resetConnection(log)
        if (!client.connectWithCandidates(log)) return false
        if (client.performHandshake(log)) return true
        log("\n✗ ADB 连接握手失败")
        return false
    }

    companion object {
        private const val ANDROID_PER_USER_UID_RANGE = 100_000
        // A suspended transfer still owns the local connection. A dispatcher limit alone
        // would admit another session that can reset it before the transfer finishes.
        private val admission = Semaphore(1)

        suspend fun execute(
            context: Context,
            onLog: ((String) -> Unit)? = null,
            work: suspend AdbSession.() -> Boolean,
        ): Boolean = admission.withPermit {
            withContext(Dispatchers.IO) {
                supervisorScope {
                    val owner = coroutineContext.job
                    val client = AdbTcpClient(AdbKeyStore(context)) { !owner.isActive }
                    val worker = async {
                        val session = AdbSession(client) { message ->
                            if (onLog != null) launch(Dispatchers.Main) { onLog(message) }
                        }
                        try {
                            session.work()
                        } finally {
                            client.close()
                        }
                    }
                    try {
                        worker.await()
                    } finally {
                        // Only interrupt the socket here; the worker alone tears down its streams.
                        if (!worker.isCompleted) client.interrupt()
                    }
                }
            }
        }
    }
}
