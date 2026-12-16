package de.finn.phonecast

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * Opt-in offline file queue. Files shared (or queued from Home) while the phone has no connection are
 * copied into the app's private storage for ONE chosen QR-paired computer ([Auth.pairs] id) and sent
 * only when that same computer reconnects with its QR proof. Never broadcast, no secrets stored here
 * (just the pair id), bounded, expires after [TTL_MS], cancellable. Meta + data live in filesDir/outbox.
 */
object Outbox {
    const val TTL_MS = 24L * 3600_000
    const val MAX_ITEMS = 8
    const val MAX_FILE = 100L * 1024 * 1024
    const val MAX_TOTAL = 200L * 1024 * 1024
    private const val MAX_ATTEMPTS = 3

    class Item(val id: String, val pair: String, val name: String, val size: Long, val expires: Long, val attempts: Int)

    private val busy = HashSet<String>()   // ids being sent right now (guarded by this)

    private fun dir(c: Context) = File(c.filesDir, "outbox").apply { mkdirs() }
    private fun meta(c: Context, id: String) = File(dir(c), "$id.json")
    private fun data(c: Context, id: String) = File(dir(c), "$id.bin")

    private fun drop(c: Context, id: String) { meta(c, id).delete(); data(c, id).delete() }

    private fun read(c: Context, f: File): Item? = try {
        val o = JSONObject(f.readText())
        Item(o.getString("id"), o.getString("pair"), o.getString("name"), o.getLong("size"), o.getLong("exp"), o.optInt("att"))
    } catch (_: Exception) { null }

    private fun write(c: Context, i: Item) {
        val tmp = File(dir(c), "${i.id}.json.tmp")
        tmp.writeText(JSONObject().put("id", i.id).put("pair", i.pair).put("name", i.name).put("size", i.size)
            .put("exp", i.expires).put("att", i.attempts).toString())
        tmp.renameTo(meta(c, i.id))
    }

    /** Queued items (optionally of one computer). Also removes expired ones, those of removed pairs and stray files. */
    @Synchronized fun items(c: Context, pair: String? = null): List<Item> {
        val pairs = Auth.pairs(c)
        val now = System.currentTimeMillis()
        val out = ArrayList<Item>()
        val known = HashSet<String>()
        dir(c).listFiles()?.forEach { f ->
            if (!f.name.endsWith(".json")) return@forEach
            val i = read(c, f)
            if (i == null) { f.delete(); return@forEach }
            if (i.id in busy) { known.add(i.id); out.add(i); return@forEach }
            if (i.expires <= now || i.pair !in pairs || !data(c, i.id).isFile) drop(c, i.id) else { known.add(i.id); out.add(i) }
        }
        dir(c).listFiles()?.forEach { f ->   // orphans and leftovers (a copy that is still running keeps its .part for an hour)
            if (f.name.substringBefore('.') !in known && !(f.name.endsWith(".part") && now - f.lastModified() < 3600_000)) f.delete()
        }
        return out.filter { pair == null || it.pair == pair }.sortedBy { it.expires }
    }

    /**
     * Copy [uris] for computer [pair] into the queue. BLOCKS (file copy): call from a background thread, while
     * the read grant for the URIs is still valid. Returns (queued, rejected).
     */
    fun stage(c: Context, pair: String, uris: List<Uri>): kotlin.Pair<Int, Int> {
        if (pair !in Auth.pairs(c)) return 0 to uris.size
        var ok = 0; var no = 0
        for (u in uris) { if (stageOne(c, pair, u)) ok++ else no++ }
        return ok to no
    }

    /** Use the same display name for immediate and queued shares. */
    fun shareInfo(c: Context, u: Uri): Pair<String, Long> {
        var name = ""; var declared = -1L
        try {
            c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    cur.getString(0)?.let { name = it }
                    if (!cur.isNull(1)) declared = cur.getLong(1)
                }
            }
        } catch (_: Exception) {}
        if (name.isBlank() && u.scheme == "file") {
            name = u.lastPathSegment.orEmpty()
        }
        if (name.isBlank()) {
            val ext = runCatching { c.contentResolver.getType(u) }.getOrNull()?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            name = "file" + (ext?.let { ".$it" } ?: "")
        }
        name = name.substringAfterLast('/').substringAfterLast('\\').trim().take(240).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
        return name to declared
    }

    private fun stageOne(c: Context, pair: String, u: Uri): Boolean {
        val (displayName, declared) = shareInfo(c, u)
        val name = displayName.take(120)
        if (declared > MAX_FILE) return false
        val cur = items(c)
        if (cur.size >= MAX_ITEMS || cur.sumOf { it.size } + maxOf(declared, 0) > MAX_TOTAL) return false
        val id = ByteArray(8).also { SecureRandom().nextBytes(it) }.let { Auth.hex(it) }
        val part = File(dir(c), "$id.part")
        try {
            var n = 0L
            val room = minOf(MAX_FILE, MAX_TOTAL - cur.sumOf { it.size })
            (c.contentResolver.openInputStream(u) ?: return false).use { ins ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = ins.read(buf); if (r < 0) break
                        n += r; if (n > room) throw IOException("too big")
                        out.write(buf, 0, r)
                    }
                }
            }
            synchronized(this) {
                val now = items(c)
                if (now.size >= MAX_ITEMS || now.sumOf { it.size } + n > MAX_TOTAL) { part.delete(); return false }
                if (!part.renameTo(data(c, id))) { part.delete(); return false }
                write(c, Item(id, pair, name, n, System.currentTimeMillis() + TTL_MS, 0))
            }
            return true
        } catch (_: Exception) { part.delete(); return false }
    }

    /** Cancel one queued file; false when it doesn't exist or is being sent right now. */
    @Synchronized fun cancel(c: Context, id: String): Boolean {
        if (id in busy || !meta(c, id).isFile) return false
        drop(c, id); return true
    }

    /** Cancel everything queued for [pair] (except what is being sent). Returns how many. */
    @Synchronized fun cancelPair(c: Context, pair: String): Int = items(c, pair).count { cancel(c, it.id) }

    fun count(c: Context, pair: String? = null) = items(c, pair).size

    /** For the drain: take the next item of [pair] and mark it as being sent; null when none is left. */
    @Synchronized fun claim(c: Context, pair: String): Item? {
        val i = items(c, pair).firstOrNull { it.id !in busy } ?: return null
        busy.add(i.id); return i
    }

    fun open(c: Context, i: Item): java.io.InputStream = data(c, i.id).inputStream()

    /** Sent and confirmed: remove it. */
    @Synchronized fun done(c: Context, i: Item) { busy.remove(i.id); drop(c, i.id) }

    /** Sending failed: keep it for the next reconnect (up to [MAX_ATTEMPTS] tries when the computer was reachable). */
    @Synchronized fun release(c: Context, i: Item, countAttempt: Boolean) {
        busy.remove(i.id)
        if (!countAttempt) return
        if (i.attempts + 1 >= MAX_ATTEMPTS) drop(c, i.id)
        else write(c, Item(i.id, i.pair, i.name, i.size, i.expires, i.attempts + 1))
    }
}
