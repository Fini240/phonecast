package de.finn.phonecast

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.SecureRandom

/**
 * The file-system half of the WebDAV server ([WebDav]): path checks, PUT staging and MOVE/COPY.
 * Plain Kotlin on java.io (no android.*), so it is unit-tested on the computer (DavFsTest).
 *
 * Nothing here deletes or replaces a file before its replacement is complete: PUT writes into a hidden
 * temp file next to the target and renames it over the target only when the whole body arrived;
 * MOVE/COPY stage the result next to the destination, park an existing destination as a backup, swap,
 * and put the backup back if anything fails.
 */
class DavFs(root: File) {
    val root: File = root.canonicalFile

    companion object {
        /** Hidden helper files (PUT staging, MOVE/COPY staging and backups): never listed, never served. */
        const val INTERNAL_PREFIX = ".phonecast-"
        private val rnd = SecureRandom()

        fun isInternal(name: String) =
            name.startsWith(INTERNAL_PREFIX) && (name.startsWith(".phonecast-put-") || name.startsWith(".phonecast-tmp-") || name.startsWith(".phonecast-bak-"))

        /** Copies up to [n] bytes; returns how many were actually read (fewer when [i] ended early). */
        fun copyN(i: InputStream, o: OutputStream?, n: Long): Long {
            val buf = ByteArray(256 * 1024); var left = n
            while (left > 0) {
                val k = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (k < 0) break
                o?.write(buf, 0, k); left -= k
            }
            return n - maxOf(left, 0)
        }

        private fun token() = ByteArray(6).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        fun tempSibling(of: File, kind: String, ext: String = ""): File =
            File(of.parentFile, ".phonecast-$kind-${token()}$ext")
    }

    /** The file for a request path, never outside the storage root (symlinks resolved); null when outside. */
    fun resolve(path: String): File? {
        val f = File(root, path.trimStart('/')).canonicalFile
        return if (f.path == root.path || f.path.startsWith(root.path + "/")) f else null
    }

    /** The storage root and its top-level folders (DCIM, Download…): never deleted, moved away or overwritten. */
    fun isProtected(f: File): Boolean =
        same(f, root) || (f.parentFile?.let { same(it, root) } == true && f.isDirectory)

    /** The same file, also when only the letter case differs on a case-insensitive file system. */
    fun same(a: File, b: File): Boolean {
        if (a.path == b.path) return true
        if (!a.exists() || !b.exists()) return false
        return try { Files.isSameFile(a.toPath(), b.toPath()) } catch (_: IOException) { false }
    }

    /** Whether [child] lies somewhere below [ancestor] (not the same file). */
    fun isInside(child: File, ancestor: File): Boolean {
        var p = child.parentFile
        while (p != null) {
            if (same(p, ancestor)) return true
            p = p.parentFile
        }
        return false
    }

    // ---- PUT ----

    enum class Put(val code: Int) {
        CREATED(201), REPLACED(204),
        /** The body ended before Content-Length: nothing was changed, the connection must close. */
        SHORT_BODY(400),
        /** The target is a folder (or the root). The body was not read. */
        IS_DIRECTORY(405),
        /** The parent folder can't be made. The body was not read. */
        NO_PARENT(409),
        /** Writing or renaming failed; the body may be half read, the connection must close. */
        FAILED(500);
        /** Whether the connection can be reused (the whole body was consumed or not touched). */
        val bodyRead get() = this == CREATED || this == REPLACED
    }

    /**
     * Writes exactly [length] bytes from [input] to [target], replacing it only when all of them arrived.
     * [length] -1 = to the end of [input] (a [Chunked] body, which throws when it is cut off).
     */
    fun put(target: File, input: InputStream, length: Long): Put {
        if (target.isDirectory || same(target, root)) return Put.IS_DIRECTORY
        val parent = target.parentFile ?: return Put.NO_PARENT
        if (!parent.isDirectory && !parent.mkdirs()) return Put.NO_PARENT
        val existed = target.exists()
        val tmp = tempSibling(target, "put", ".part")
        try {
            val got = tmp.outputStream().buffered(256 * 1024).use { o -> if (length < 0) input.copyTo(o, 256 * 1024) else copyN(input, o, length) }
            if (length >= 0 && got != length) { tmp.delete(); return Put.SHORT_BODY }
            if (!tmp.renameTo(target)) { tmp.delete(); return Put.FAILED }
        } catch (_: IOException) {
            tmp.delete(); return Put.FAILED
        }
        return if (existed) Put.REPLACED else Put.CREATED
    }

    // ---- MOVE / COPY ----

    /**
     * MOVE ([move] = true) or COPY [src] to [dest]; returns the HTTP status.
     * 201 created, 204 replaced, 403 forbidden (same file, protected folder), 404 no source,
     * 409 one inside the other / no parent, 412 exists without Overwrite, 500 failed (nothing lost).
     */
    fun transfer(src: File, dest: File, move: Boolean, overwrite: Boolean): Int {
        if (!src.exists()) return 404
        if (move && isProtected(src)) return 403
        if (same(src, dest)) {
            // a case-only rename ("Foo.txt" -> "foo.txt") on a case-insensitive file system: just rename
            if (move && src.path != dest.path && src.name.equals(dest.name, ignoreCase = true)) {
                val tmp = tempSibling(src, "tmp")
                return if (src.renameTo(tmp) && (tmp.renameTo(dest) || run { tmp.renameTo(src); false })) 201 else 500
            }
            return 403
        }
        if (isInside(dest, src)) return 409          // into itself
        if (isInside(src, dest)) return 409          // over a folder that holds the source
        val existed = dest.exists()
        if (existed && !overwrite) return 412
        if (existed && isProtected(dest)) return 403
        val parent = dest.parentFile ?: return 409
        if (!parent.isDirectory && !parent.mkdirs()) return 409

        // fast path: a move onto a free name is one atomic rename
        if (move && !existed && src.renameTo(dest)) return 201

        // 1. the result into a hidden temp next to the destination (a move tries a rename first)
        val tmp = tempSibling(dest, "tmp")
        val renamed = move && src.renameTo(tmp)
        if (!renamed) {
            val copied = try { src.copyRecursively(tmp, overwrite = false) } catch (_: Exception) { false }
            if (!copied) { tmp.deleteRecursively(); return 500 }
        }
        fun undoStage() { if (renamed) tmp.renameTo(src) else tmp.deleteRecursively() }
        // 2. an existing destination aside
        var bak: File? = null
        if (existed) {
            val b = tempSibling(dest, "bak")
            if (!dest.renameTo(b)) { undoStage(); return 500 }
            bak = b
        }
        // 3. swap in; put the old one back if that fails
        if (!tmp.renameTo(dest)) {
            bak?.renameTo(dest)
            undoStage()
            return 500
        }
        bak?.deleteRecursively()
        // 4. a copied move: the source goes only now that the copy is in place
        if (move && !renamed) {
            src.deleteRecursively()
            if (src.exists()) return 500
        }
        return if (existed) 204 else 201
    }

    /** DELETE: 204 (also when it was already gone, as before), 403 for the protected folders, 500. */
    fun delete(f: File): Int = when {
        isProtected(f) -> 403
        !f.exists() -> 204
        f.deleteRecursively() -> 204
        else -> 500
    }
}

/**
 * A "Transfer-Encoding: chunked" request body (macOS's WebDAV client uploads this way, with
 * X-Expected-Entity-Length instead of Content-Length). Ends after the last chunk and its trailer;
 * throws [java.io.EOFException] when the connection ends before that, so a cut-off upload never counts.
 */
class Chunked(private val input: InputStream) : InputStream() {
    private var left = 0L
    private var done = false

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw java.io.EOFException("chunked body cut off")
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 4096) throw IOException("chunk header too long")
        }
    }

    private fun next(): Boolean {
        if (done) return false
        if (left > 0) return true
        val size = line().substringBefore(';').trim().toLongOrNull(16)
        if (size == null || size < 0) throw IOException("bad chunk size")
        if (size == 0L) { while (line().isNotEmpty()) {}; done = true; return false }   // trailer, then the blank line
        left = size
        return true
    }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!next()) return -1
        val k = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (k < 0) throw java.io.EOFException("chunked body cut off")
        left -= k
        if (left == 0L) { if (line().isNotEmpty()) throw IOException("missing chunk end") }
        return k
    }
}

/** How a request body is framed, decided from its headers (so a body is never read as the next request). */
enum class Framing {
    /** Content-Length (or no body at all). */
    LENGTH,
    /** Transfer-Encoding: chunked on a PUT: decoded with [Chunked]. */
    CHUNKED,
    /** Some other transfer coding / chunked on another method: 411, close. */
    REFUSE_411,
    /** A Content-Length that isn't a number >= 0: 400, close. */
    REFUSE_400;

    companion object {
        fun of(method: String, contentLength: String?, transferEncoding: String?): Framing = when {
            contentLength != null -> if ((contentLength.trim().toLongOrNull() ?: -1) >= 0) LENGTH else REFUSE_400
            transferEncoding == null || transferEncoding.trim().equals("identity", true) -> LENGTH
            transferEncoding.contains("chunked", true) && method == "PUT" -> CHUNKED
            else -> REFUSE_411
        }
    }
}
