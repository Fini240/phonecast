package de.finn.phonecast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class DavFsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var fs: DavFs

    @Before fun setUp() {
        root = tmp.newFolder("storage")
        fs = DavFs(root)
    }

    private fun file(rel: String, text: String? = null): File =
        File(fs.root, rel).also { f -> if (text != null) { f.parentFile.mkdirs(); f.writeText(text) } }
    private fun dir(rel: String): File = File(fs.root, rel).also { it.mkdirs() }
    private fun leftovers(d: File) = d.walkTopDown().filter { DavFs.isInternal(it.name) }.toList()

    // ---- paths ----

    @Test fun resolveStaysInsideRoot() {
        assertEquals(fs.root, fs.resolve("/"))
        assertEquals(File(fs.root, "DCIM/a.jpg"), fs.resolve("/DCIM/a.jpg"))
        assertNull(fs.resolve("/../outside"))
        assertNull(fs.resolve("/DCIM/../../outside"))
    }

    @Test fun protectedFolders() {
        val dcim = dir("DCIM")
        assertTrue(fs.isProtected(fs.root))
        assertTrue(fs.isProtected(dcim))
        assertFalse(fs.isProtected(file("top.txt", "x")))
        assertFalse(fs.isProtected(dir("DCIM/Camera")))
    }

    @Test fun internalNames() {
        assertTrue(DavFs.isInternal(".phonecast-put-0a1b.part"))
        assertTrue(DavFs.isInternal(".phonecast-tmp-0a1b"))
        assertTrue(DavFs.isInternal(".phonecast-bak-0a1b"))
        assertFalse(DavFs.isInternal(".phonecast-notes.txt"))
        assertFalse(DavFs.isInternal("photo.jpg"))
    }

    // ---- copyN ----

    @Test fun copyNReturnsBytesRead() {
        val out = ByteArrayOutputStream()
        assertEquals(5L, DavFs.copyN(ByteArrayInputStream(ByteArray(5)), out, 10))
        assertEquals(5, out.size())
        assertEquals(3L, DavFs.copyN(ByteArrayInputStream(ByteArray(5)), null, 3))
        assertEquals(0L, DavFs.copyN(ByteArrayInputStream(ByteArray(5)), null, 0))
    }

    // ---- PUT ----

    @Test fun putCreatesAndReplaces() {
        val f = file("Download/new.txt")
        assertEquals(DavFs.Put.CREATED, fs.put(f, ByteArrayInputStream("hello".toByteArray()), 5))
        assertEquals("hello", f.readText())
        assertEquals(DavFs.Put.REPLACED, fs.put(f, ByteArrayInputStream("bye".toByteArray()), 3))
        assertEquals("bye", f.readText())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun putShortBodyKeepsOldFileAndLeavesNoTemp() {
        val f = file("Download/doc.txt", "original")
        val r = fs.put(f, ByteArrayInputStream("half".toByteArray()), 100)
        assertEquals(DavFs.Put.SHORT_BODY, r)
        assertFalse(r.bodyRead)
        assertEquals("original", f.readText())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun putShortBodyOnNewFileCreatesNothing() {
        val f = file("Download/new.bin")
        assertEquals(DavFs.Put.SHORT_BODY, fs.put(f, ByteArrayInputStream(ByteArray(10)), 11))
        assertFalse(f.exists())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun putReadsNoMoreThanContentLength() {
        val f = file("a.txt")
        val input = ByteArrayInputStream("abcNEXT REQUEST".toByteArray())
        assertEquals(DavFs.Put.CREATED, fs.put(f, input, 3))
        assertEquals("abc", f.readText())
        assertEquals("NEXT REQUEST", input.readBytes().decodeToString())
    }

    @Test fun putOntoDirectoryIsRefused() {
        val d = dir("Download/folder")
        file("Download/folder/inside.txt", "keep")
        assertEquals(DavFs.Put.IS_DIRECTORY, fs.put(d, ByteArrayInputStream("x".toByteArray()), 1))
        assertEquals(DavFs.Put.IS_DIRECTORY, fs.put(fs.root, ByteArrayInputStream("x".toByteArray()), 1))
        assertEquals("keep", File(d, "inside.txt").readText())
    }

    @Test fun putReadErrorLeavesNoTemp() {
        val f = file("Download/doc.txt", "original")
        val broken = object : InputStream() {
            var n = 0
            override fun read(): Int = if (n++ < 3) 1 else throw IOException("reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (n++ < 1) { b[off] = 1; return 1 }; throw IOException("reset") }
        }
        assertEquals(DavFs.Put.FAILED, fs.put(f, broken, 10))
        assertEquals("original", f.readText())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    // ---- MOVE / COPY ----

    @Test fun moveOntoOwnParentIsRefusedAndKeepsSource() {
        // the old code ran dest.deleteRecursively() first: MOVE /a/b -> /a wiped both
        file("a/b/photo.jpg", "precious")
        assertEquals(409, fs.transfer(file("a/b"), file("a"), move = true, overwrite = true))
        assertEquals("precious", file("a/b/photo.jpg").readText())
    }

    @Test fun copyOntoOwnAncestorIsRefused() {
        file("a/b/c/photo.jpg", "precious")
        assertEquals(409, fs.transfer(file("a/b/c"), file("a"), move = false, overwrite = true))
        assertEquals("precious", file("a/b/c/photo.jpg").readText())
    }

    @Test fun moveIntoItselfIsRefused() {
        file("top/a/x.txt", "x")
        assertEquals(409, fs.transfer(file("top/a"), file("top/a/sub/a"), move = true, overwrite = true))
        assertEquals(409, fs.transfer(file("top/a"), file("top/a/sub/a"), move = false, overwrite = true))
        assertEquals("x", file("top/a/x.txt").readText())
        assertFalse(file("top/a/sub").exists())
    }

    @Test fun samePathIsRefused() {
        file("a.txt", "x")
        assertEquals(403, fs.transfer(file("a.txt"), file("a.txt"), move = true, overwrite = true))
        assertEquals(403, fs.transfer(file("a.txt"), file("a.txt"), move = false, overwrite = true))
        assertEquals("x", file("a.txt").readText())
    }

    @Test fun protectedSourceAndDestination() {
        dir("DCIM"); file("DCIM/Camera/a.jpg", "a"); file("x.txt", "x"); dir("Music")
        assertEquals(403, fs.transfer(file("DCIM"), file("Pictures/DCIM"), move = true, overwrite = true))
        assertTrue(file("DCIM/Camera/a.jpg").exists())
        // copying a top-level folder somewhere else is fine
        assertEquals(201, fs.transfer(file("DCIM"), file("Backup/DCIM"), move = false, overwrite = true))
        assertEquals("a", file("Backup/DCIM/Camera/a.jpg").readText())
        // never overwrite a top-level folder
        assertEquals(403, fs.transfer(file("x.txt"), file("Music"), move = true, overwrite = true))
        assertTrue(file("Music").isDirectory)
        assertEquals("x", file("x.txt").readText())
    }

    @Test fun moveRenamesAndCopies() {
        file("Download/a.txt", "A")
        assertEquals(201, fs.transfer(file("Download/a.txt"), file("Documents/b.txt"), move = true, overwrite = true))
        assertFalse(file("Download/a.txt").exists())
        assertEquals("A", file("Documents/b.txt").readText())
        assertEquals(201, fs.transfer(file("Documents/b.txt"), file("Documents/c.txt"), move = false, overwrite = true))
        assertEquals("A", file("Documents/b.txt").readText())
        assertEquals("A", file("Documents/c.txt").readText())
    }

    @Test fun overwriteRules() {
        file("d/a.txt", "A"); file("d/b.txt", "B")
        assertEquals(412, fs.transfer(file("d/a.txt"), file("d/b.txt"), move = true, overwrite = false))
        assertEquals("B", file("d/b.txt").readText())
        assertEquals(204, fs.transfer(file("d/a.txt"), file("d/b.txt"), move = true, overwrite = true))
        assertEquals("A", file("d/b.txt").readText())
        assertFalse(file("d/a.txt").exists())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun overwriteFolderWithFolder() {
        file("top/src/new.txt", "new"); file("top/dst/old.txt", "old")
        assertEquals(204, fs.transfer(file("top/src"), file("top/dst"), move = false, overwrite = true))
        assertEquals("new", file("top/dst/new.txt").readText())
        assertFalse(file("top/dst/old.txt").exists())
        assertEquals("new", file("top/src/new.txt").readText())
        // and as a move (the source folder goes)
        file("top/src2/n.txt", "n")
        assertEquals(204, fs.transfer(file("top/src2"), file("top/dst"), move = true, overwrite = true))
        assertEquals("n", file("top/dst/n.txt").readText())
        assertFalse(file("top/dst/new.txt").exists())
        assertFalse(file("top/src2").exists())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun failedSwapRestoresDestination() {
        // a destination that can't be renamed aside (its folder is read-only) stays as it was, and so does the source
        file("src.txt", "new")
        val ro = dir("ro"); file("ro/dst.txt", "old")
        ro.setWritable(false)
        try {
            assertEquals(500, fs.transfer(file("src.txt"), file("ro/dst.txt"), move = true, overwrite = true))
        } finally { ro.setWritable(true) }
        assertEquals("old", file("ro/dst.txt").readText())
        assertEquals("new", file("src.txt").readText())
        assertTrue(leftovers(fs.root).isEmpty())
    }

    @Test fun missingSource() {
        assertEquals(404, fs.transfer(file("nope"), file("x"), move = true, overwrite = true))
    }

    @Test fun caseOnlyRename() {
        file("Docs/Foo.txt", "data")
        val caseInsensitive = file("Docs/foo.txt").exists()
        val r = fs.transfer(file("Docs/Foo.txt"), file("Docs/foo.txt"), move = true, overwrite = true)
        // case-insensitive (Mac APFS, Android shared storage): a plain rename; case-sensitive: an ordinary move
        assertEquals(201, r)
        assertEquals("data", file("Docs/foo.txt").readText())
        assertEquals(listOf("foo.txt"), file("Docs").list()!!.toList())
        if (caseInsensitive) assertEquals(403, fs.transfer(file("Docs/foo.txt"), file("Docs/FOO.txt"), move = false, overwrite = true))
        assertEquals("data", file("Docs/foo.txt").readText())
    }

    @Test fun deleteRules() {
        dir("DCIM"); file("DCIM/a.jpg", "a")
        assertEquals(403, fs.delete(fs.root))
        assertEquals(403, fs.delete(file("DCIM")))
        assertEquals(204, fs.delete(file("DCIM/a.jpg")))
        assertFalse(file("DCIM/a.jpg").exists())
        assertEquals(204, fs.delete(file("gone.txt")))
    }
}

class ChunkedTest {
    private fun body(s: String) = Chunked(java.io.ByteArrayInputStream(s.toByteArray()))

    @Test fun decodesAndStopsAtTheEnd() {
        val raw = java.io.ByteArrayInputStream("5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\nX-Trailer: 1\r\n\r\nNEXT".toByteArray())
        assertEquals("hello world", Chunked(raw).readBytes().decodeToString())
        assertEquals("NEXT", raw.readBytes().decodeToString())
    }

    @Test(expected = java.io.EOFException::class) fun cutOffThrows() { body("5\r\nhel").readBytes() }

    @Test(expected = java.io.EOFException::class) fun missingLastChunkThrows() { body("5\r\nhello\r\n").readBytes() }

    @Test(expected = IOException::class) fun badSizeThrows() { body("zz\r\nhello\r\n0\r\n\r\n").readBytes() }

    @Test fun chunkedPutNeverReplacesWithACutOffBody() {
        val root = java.nio.file.Files.createTempDirectory("dav").toFile()
        try {
            val fs = DavFs(root)
            val f = File(fs.root, "Download/a.txt").also { it.parentFile.mkdirs(); it.writeText("original") }
            assertEquals(DavFs.Put.FAILED, fs.put(f, body("5\r\nhel"), -1))
            assertEquals("original", f.readText())
            assertEquals(DavFs.Put.REPLACED, fs.put(f, body("3\r\nnew\r\n0\r\n\r\n"), -1))
            assertEquals("new", f.readText())
            assertTrue(f.parentFile.list()!!.none { DavFs.isInternal(it) })
        } finally { root.deleteRecursively() }
    }
}

class FramingTest {
    @Test fun decidesHowToReadTheBody() {
        assertEquals(Framing.LENGTH, Framing.of("PUT", "10", null))
        assertEquals(Framing.LENGTH, Framing.of("PROPFIND", null, null))
        assertEquals(Framing.LENGTH, Framing.of("PUT", "5", "chunked"))           // Content-Length wins
        assertEquals(Framing.LENGTH, Framing.of("GET", null, "identity"))
        assertEquals(Framing.CHUNKED, Framing.of("PUT", null, "chunked"))
        assertEquals(Framing.REFUSE_411, Framing.of("PROPFIND", null, "chunked"))  // would be read as the next request
        assertEquals(Framing.REFUSE_411, Framing.of("PUT", null, "gzip"))
        assertEquals(Framing.REFUSE_400, Framing.of("PUT", "-1", null))
        assertEquals(Framing.REFUSE_400, Framing.of("PUT", "abc", null))
    }

    @Test fun connectionCapRejectsTheSeventeenth() {
        // the same pool WebDav.start builds: 16 at once, the next one is refused (-> 503) instead of a new thread
        val pool = java.util.concurrent.ThreadPoolExecutor(16, 16, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue())
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            repeat(16) { pool.execute { release.await() } }
            var rejected = false
            try { pool.execute { } } catch (_: java.util.concurrent.RejectedExecutionException) { rejected = true }
            assertTrue(rejected)
        } finally { release.countDown(); pool.shutdown() }
    }
}
