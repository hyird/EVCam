package io.github.hyird.evcam.platform.log

import android.content.Context
import android.os.Environment
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object AppLog {
    private const val MAX_BUFFER_LINES = 10_000
    private const val LOGCAT_TAIL_LINES = 4_000
    private const val CURRENT_SESSION_LOG = "current_session.log"
    private const val PREVIOUS_SESSION_LOG = "previous_session.log"
    private val lock = Any()
    private val buffer = SessionLog(MAX_BUFFER_LINES)
    @Volatile private var nativeLog: NativeLogInput? = null
    private val logIo = Dispatchers.IO.limitedParallelism(1)
    private val appScope = CoroutineScope(SupervisorJob() + logIo)
    private val saves = Channel<Unit>(Channel.CONFLATED)
    private val fileLock = Any()
    private var sessionFile: File? = null
    @Volatile private var initialized = false
    @Volatile var debugLoggingEnabled: Boolean = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val app = context.applicationContext
            installCrashHandler(app)
            appScope.launch {
                // Rotation is not a conflated save: it must run even with no pending writes.
                val file = synchronized(fileLock) { currentSession(app) }
                if (file != null) i("AppLog", "log initialized, dir=${file.parent}")
                while (true) {
                    saves.receive()
                    persistNow(app)
                }
            }
            initialized = true
        }
    }

    fun d(tag: String, message: String, throwable: Throwable? = null) = log(Log.DEBUG, tag, message, throwable)
    fun i(tag: String, message: String, throwable: Throwable? = null) = log(Log.INFO, tag, message, throwable)
    fun w(tag: String, message: String, throwable: Throwable? = null) = log(Log.WARN, tag, message, throwable)
    fun e(tag: String, message: String, throwable: Throwable? = null) = log(Log.ERROR, tag, message, throwable)
    fun perf(tag: String, operation: String, elapsedMs: Long, details: String = "") {
        val suffix = if (details.isBlank()) "" else " $details"
        i(tag, "perf $operation=${elapsedMs}ms$suffix")
    }

    // Called once when the media library loads. No frame thread calls Java.
    fun attachNativeLog(fd: Int) {
        val input = NativeLogInput(fd) {
            appScope.launch {
                delay(100) // Coalesce startup and four-camera bursts.
                synchronized(fileLock) { nativeLog?.drain(buffer::append) }
                nativeLog?.listen()
                saveToPersistentLog()
            }
        }
        nativeLog = input
        input.listen()
    }

    fun saveToPersistentLog() {
        saves.trySend(Unit)
    }

    private fun persistNow(context: Context) = synchronized(fileLock) {
        // Include packets that arrived before a manual export or crash but whose
        // readiness callback has not run yet.
        nativeLog?.drain(buffer::append)
        val file = currentSession(context) ?: return@synchronized
        runCatching { buffer.persist(file) }.onFailure {
            Log.w("AppLog", "write log failed: ${file.absolutePath}", it)
        }
        Unit
    }

    suspend fun collectCurrentLogs(context: Context): List<String> = withContext(logIo) {
        persistNow(context)
        val snapshot = buffer.snapshot()
        val nativeLogcat = captureProcessLogcat()
        if (snapshot.isEmpty() && nativeLogcat.isEmpty()) return@withContext emptyList()
        ensureActive()
        if (nativeLogcat.isEmpty()) {
            snapshot
        } else {
            ArrayList<String>(snapshot.size + nativeLogcat.size + 2).apply {
                addAll(snapshot)
                add("")
                add("=== Process Logcat (pid=${Process.myPid()}) ===")
                addAll(nativeLogcat)
            }
        }
    }

    suspend fun exportCurrentLogs(context: Context): File? = withContext(logIo) {
        val lines = collectCurrentLogs(context)
        if (lines.isEmpty()) return@withContext null
        ensureActive()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val downloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@withContext null
        ensureActive()
        val dir = File(downloads, "EVCam_Log")
        val file = File(dir, "evcam_log_$timestamp.txt")
        if (writeLines(file, lines)) file else null
    }

    private fun captureProcessLogcat(): List<String> = runCatching {
        val pid = Process.myPid().toString()
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "--pid=$pid", "-t", LOGCAT_TAIL_LINES.toString()
        ).redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            reader.readLines()
        }
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroy()
            emptyList()
        } else if (process.exitValue() != 0) {
            emptyList()
        } else {
            // Native diagnostics already have their own session copy.
            lines.filterNot { it.contains(" EVCamMedia:") || it.contains("Logcat needs root privileges") }
        }
    }.getOrElse { error ->
        Log.w("AppLog", "capture process logcat failed", error)
        emptyList()
    }

    private fun log(level: Int, tag: String, message: String, throwable: Throwable?) {
        if (level == Log.DEBUG && !isDebugLoggingEnabled()) return
        val fullMessage = if (throwable == null) message else message + "\n" + Log.getStackTraceString(throwable)
        Log.println(level, tag, fullMessage)
        addToBuffer(level, tag, fullMessage, level != Log.DEBUG || isDebugLoggingEnabled())
        if (level == Log.ERROR && initialized) saveToPersistentLog()
    }

    private fun addToBuffer(level: Int, tag: String, message: String, shouldBuffer: Boolean) {
        if (!shouldBuffer) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$timestamp ${levelLabel(level)}/$tag: $message"
        buffer.append(line)
    }

    // Guarded by fileLock: the crash handler can run before the first dispatch to logIo.
    private fun currentSession(context: Context): File? {
        sessionFile?.let { return it }
        val dir = File(context.filesDir, "logs")
        val current = File(dir, CURRENT_SESSION_LOG)
        if (current.length() > 0L && !current.renameTo(File(dir, PREVIOUS_SESSION_LOG))) {
            // Never truncate the previous run if rotation failed.
            Log.w("AppLog", "could not rotate session log: ${current.absolutePath}")
            return null
        }
        sessionFile = current
        return current
    }

    private fun installCrashHandler(context: Context) {
        val defaultCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                e("Crash", "uncaught exception on ${thread.name}", throwable)
                persistNow(context)
            } finally {
                defaultCrashHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun writeLines(file: File, lines: List<String>): Boolean = runCatching {
        file.parentFile?.mkdirs()
        OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8).use { writer ->
            lines.forEach { line ->
                writer.write(line)
                writer.write('\n'.code)
            }
        }
        true
    }.getOrElse { error ->
        Log.w("AppLog", "write log failed: ${file.absolutePath}", error)
        false
    }

    private fun levelLabel(level: Int): String = when (level) {
        Log.ERROR -> "E"
        Log.WARN -> "W"
        Log.INFO -> "I"
        Log.DEBUG -> "D"
        else -> level.toString()
    }

    private fun isDebugLoggingEnabled(): Boolean = debugLoggingEnabled ||
        runCatching { System.getProperty("evcam.debug_logs") == "true" }.getOrDefault(false)
}
