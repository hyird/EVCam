package io.github.hyird.evcam.platform.log

import java.io.File
import java.io.FileOutputStream

/** Producers only touch the in-memory tail. A single file owner flushes batches. */
internal class SessionLog(private val capacity: Int) {
    private val lines = ArrayDeque<String>()
    private var pending = 0
    private var onDisk = 0

    fun append(line: String) = synchronized(lines) {
        if (lines.size == capacity) lines.removeFirst()
        lines.addLast(line)
        pending = (pending + 1).coerceAtMost(capacity)
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    // Compact in batches, not on every native event once the tail fills up.
    fun persist(file: File) {
        val append: Boolean
        val batch = synchronized(lines) {
            if (pending == 0) return
            append = onDisk != 0 && onDisk + pending <= capacity * 2 && pending < capacity
            val batch = if (append) lines.takeLast(pending) else lines.toList()
            pending = 0
            batch
        }
        // On a partial write the next save reconstructs the complete tail.
        var written = false
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(file, append).bufferedWriter().use { out ->
                for (line in batch) {
                    out.write(line)
                    out.newLine()
                }
            }
            onDisk = if (append) onDisk + batch.size else batch.size
            written = true
        } finally {
            if (!written) {
                onDisk = 0
                synchronized(lines) { pending = lines.size }
            }
        }
    }
}
