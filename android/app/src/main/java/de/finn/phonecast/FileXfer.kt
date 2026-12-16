package de.finn.phonecast

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The pure rules of hub file transfers (Hub.kt), no android.* or org.json, so they are unit-tested
 * (FileXferTest). Protocol (all four platforms):
 *  - FILE_BEGIN json {id,name,size,...}, FILE_DATA u32 id + bytes, FILE_END u32 id, FILE_CANCEL u32 id (sender -> receiver)
 *  - FILE_STOP u32 id (receiver -> sender: stop sending, the sender answers with FILE_CANCEL)
 *  - FILE_RESULT json {id, ok, got, error?} (receiver -> sender, after FILE_END or a receiver-side failure)
 *  - only to a peer that said "fileAck": true (computers in HELLO, the phone in HELLO_OK)
 */
object FileXfer {
    /** A sender waits this long for FILE_RESULT after FILE_END; a receiver drops a file with no data for this long. */
    const val ACK_TIMEOUT_MS = 60_000L
    const val IDLE_MS = 60_000L

    /** Reserve the name before opening, even when two linked computers upload at once. */
    fun reserve(dir: java.io.File, name: String): java.io.File {
        val safe = name.replace('/', '_')
        require(safe.isNotEmpty() && safe != "." && safe != "..")
        val dot = safe.lastIndexOf('.').takeIf { it > 0 } ?: safe.length
        var file = java.io.File(dir, safe)
        var n = 2
        while (!file.createNewFile()) {
            file = java.io.File(dir, safe.take(dot) + " " + n++ + safe.substring(dot))
        }
        return file
    }

    /** Publish only after close and size validation. Concurrent uploads reserve distinct destinations. */
    fun publish(part: java.io.File, name: String): java.io.File {
        val file = reserve(part.parentFile!!, name)
        if (!part.renameTo(file)) {
            file.delete()
            throw java.io.IOException("Couldn't save the file")
        }
        return file
    }

    /** Android can deny listing subfolders such as Android/data. Mark incomplete archives clearly.
     * An unreadable root or file still fails the request. */
    fun zipFolder(folder: java.io.File, dest: java.io.File): Boolean {
        require(folder.isDirectory) { "Folder unavailable" }
        val skipped = mutableListOf<String>()
        java.util.zip.ZipOutputStream(dest.outputStream().buffered()).use { zip ->
            folder.walkTopDown().onFail { dir, error ->
                if (dir == folder) throw error
                skipped.add(dir.relativeTo(folder).invariantSeparatorsPath)
            }.forEach { file ->
                if (DavFs.isInternal(file.name)) return@forEach
                val path = folder.name + "/" + file.relativeTo(folder).invariantSeparatorsPath
                if (file.isDirectory) {
                    zip.putNextEntry(java.util.zip.ZipEntry(path.trimEnd('/') + "/"))
                } else {
                    zip.putNextEntry(java.util.zip.ZipEntry(path))
                    file.inputStream().use { it.copyTo(zip) }
                }
                zip.closeEntry()
            }
            if (skipped.isNotEmpty()) {
                zip.putNextEntry(java.util.zip.ZipEntry("PhoneCast-skipped-folders.txt"))
                zip.write(skipped.joinToString("\n", prefix = "Could not read these folders:\n").toByteArray())
                zip.closeEntry()
            }
        }
        return skipped.isEmpty()
    }

    /** Why a received file can't be kept, or null when it is complete ([size] -1 = unknown). */
    fun receiveError(size: Long, got: Long, closed: Boolean): String? = when {
        !closed -> "couldn't save the file"
        size >= 0 && got != size -> "incomplete: got $got of $size bytes"
        else -> null
    }

    /** A sent file that doesn't match the size announced in FILE_BEGIN (it changed while sending). */
    fun sendError(size: Long, sent: Long): String? =
        if (size >= 0 && sent != size) "the file changed while sending ($sent of $size bytes)" else null

    /** Whole percent, or -1 when the size is unknown. */
    fun percent(done: Long, size: Long): Int = if (size > 0) (done.coerceAtMost(size) * 100 / size).toInt() else -1

    fun idle(lastData: Long, now: Long, limit: Long = IDLE_MS) = now - lastData >= limit

    /** The FILE_RESULT payload. */
    fun resultJson(id: Int, ok: Boolean, got: Long, error: String? = null): String {
        val sb = StringBuilder("{\"id\":").append(id).append(",\"ok\":").append(ok).append(",\"got\":").append(got)
        if (error != null) sb.append(",\"error\":").append(jsonString(error))
        return sb.append('}').toString()
    }

    fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    /** What the receiver said about a file. */
    data class Result(val ok: Boolean, val got: Long, val error: String?)

    /**
     * One file this side is sending: the receiver may ask it to stop (FILE_STOP) and, with fileAck,
     * says at the end whether it kept it (FILE_RESULT). A lost connection fails it at once.
     */
    class Outgoing(val id: Int) {
        @Volatile var stopped = false
            private set
        @Volatile private var result: Result? = null
        private val done = CountDownLatch(1)

        fun stop() { stopped = true }
        /** The receiver's FILE_RESULT; a failure also stops a send still in progress (a peer may skip FILE_STOP). */
        fun complete(r: Result) { if (!r.ok) stopped = true; if (result == null) { result = r; done.countDown() } }
        fun lost() { stopped = true; complete(Result(false, 0, "the connection ended")) }

        /** The receiver's answer, or null after [ms] without one. */
        fun await(ms: Long): Result? = if (done.await(ms, TimeUnit.MILLISECONDS)) result else null
    }

    /**
     * How a send ended, for the one place that decides what to report:
     * the receiver confirmed it ([fileAck]) or, for an older peer, everything went out.
     */
    fun outcome(fileAck: Boolean, answer: Result?): String? = when {
        !fileAck -> null
        answer == null -> "the computer didn't confirm the file"
        !answer.ok -> answer.error?.takeIf { it.isNotBlank() } ?: "the computer couldn't save the file"
        else -> null
    }
}
