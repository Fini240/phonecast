package de.finn.phonecast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class FileXferTest {
    @Test fun simultaneousUploadsReserveDifferentFiles() {
        val dir = java.nio.file.Files.createTempDirectory("uploads").toFile()
        try {
            val original = dir.resolve("photo.jpg").apply { writeText("original") }
            val start = java.util.concurrent.CountDownLatch(1)
            val workers = (1..12).map { n -> thread {
                start.await()
                val part = java.io.File.createTempFile(".phonecast-put-", ".part", dir)
                part.writeText("$n")
                FileXfer.publish(part, original.name)
            } }
            start.countDown()
            workers.forEach { it.join() }
            assertEquals("original", original.readText())
            assertEquals((1..12).map { "$it" }.toSet(), dir.listFiles()!!.filter { it != original }.map { it.readText() }.toSet())
        } finally { dir.deleteRecursively() }
    }

    @Test fun unreadableSubfolderIsReportedButUnreadableRootFails() {
        val dir = java.nio.file.Files.createTempDirectory("skip").toFile()
        try {
            val blocked = object : java.io.File(dir, "blocked") {
                override fun listFiles(): Array<java.io.File>? = null
            }
            blocked.mkdir()
            val root = object : java.io.File(dir.path) {
                override fun listFiles() = arrayOf<java.io.File>(blocked)
            }
            val dest = dir.resolve("out.zip")
            assertFalse(FileXfer.zipFolder(root, dest))
            java.util.zip.ZipFile(dest).use {
                val note = it.getEntry("PhoneCast-skipped-folders.txt")
                assertTrue(it.getInputStream(note).bufferedReader().readText().contains("blocked"))
            }
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { FileXfer.zipFolder(blocked, dest) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun zipIncludesEmptyDirectoriesAndFailsOnMissingContents() {
        val dir = java.nio.file.Files.createTempDirectory("zipping").toFile()
        try {
            val src = dir.resolve("folder")
            src.resolve("empty").mkdirs()
            val dest = dir.resolve("out.zip")
            FileXfer.zipFolder(src, dest)
            java.util.zip.ZipFile(dest).use { assertNotNull(it.getEntry("folder/empty/")) }
            java.nio.file.Files.createSymbolicLink(src.resolve("gone").toPath(), dir.resolve("absent").toPath())
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { FileXfer.zipFolder(src, dest) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun receiveChecks() {
        assertNull(FileXfer.receiveError(size = 10, got = 10, closed = true))
        assertNull(FileXfer.receiveError(size = -1, got = 3, closed = true))       // unknown size: anything goes
        assertNotNull(FileXfer.receiveError(size = 10, got = 9, closed = true))    // short
        assertNotNull(FileXfer.receiveError(size = 10, got = 11, closed = true))   // too long
        assertNotNull(FileXfer.receiveError(size = 10, got = 10, closed = false))  // close failed
        assertNotNull(FileXfer.receiveError(size = 0, got = 1, closed = true))
        assertNull(FileXfer.receiveError(size = 0, got = 0, closed = true))
    }

    @Test fun sendChecks() {
        assertNull(FileXfer.sendError(size = 5, sent = 5))
        assertNull(FileXfer.sendError(size = -1, sent = 123))
        assertNotNull(FileXfer.sendError(size = 5, sent = 4))    // shrank
        assertNotNull(FileXfer.sendError(size = 5, sent = 6))    // grew
    }

    @Test fun percent() {
        assertEquals(-1, FileXfer.percent(5, -1))
        assertEquals(-1, FileXfer.percent(5, 0))
        assertEquals(50, FileXfer.percent(5, 10))
        assertEquals(100, FileXfer.percent(12, 10))
    }

    @Test fun idle() {
        assertFalse(FileXfer.idle(lastData = 1_000, now = 60_999))
        assertTrue(FileXfer.idle(lastData = 1_000, now = 61_000))
    }

    @Test fun resultJson() {
        assertEquals("""{"id":7,"ok":true,"got":1024}""", FileXfer.resultJson(7, true, 1024))
        assertEquals("""{"id":8,"ok":false,"got":3,"error":"disk \"full\"\n\\x"}""", FileXfer.resultJson(8, false, 3, "disk \"full\"\n\\x"))
        assertEquals("\"a\\u0001b\"", FileXfer.jsonString("a\u0001b"))
    }

    @Test fun outcome() {
        assertNull(FileXfer.outcome(fileAck = false, answer = null))                         // old computer: sent = done
        assertNotNull(FileXfer.outcome(fileAck = true, answer = null))                       // no answer in time
        assertNull(FileXfer.outcome(fileAck = true, answer = FileXfer.Result(true, 5, null)))
        assertEquals("disk full", FileXfer.outcome(true, FileXfer.Result(false, 5, "disk full")))
        assertNotNull(FileXfer.outcome(true, FileXfer.Result(false, 5, " ")))
    }

    @Test fun outgoingWaitsForTheAnswer() {
        val o = FileXfer.Outgoing(1)
        assertNull(o.await(10))                                    // nothing yet: times out
        thread { Thread.sleep(50); o.complete(FileXfer.Result(true, 9, null)) }
        assertEquals(FileXfer.Result(true, 9, null), o.await(5_000))
        o.complete(FileXfer.Result(false, 0, "late"))              // the first answer counts
        assertEquals(true, o.await(0)?.ok)
    }

    @Test fun aFailedResultStopsTheSend() {
        val o = FileXfer.Outgoing(4)
        o.complete(FileXfer.Result(false, 100, "disk full"))   // a peer that answers without FILE_STOP
        assertTrue(o.stopped)
        assertEquals("disk full", o.await(0)?.error)
        val ok = FileXfer.Outgoing(5)
        ok.complete(FileXfer.Result(true, 1, null))
        assertFalse(ok.stopped)
    }

    @Test fun outgoingStopAndLost() {
        val o = FileXfer.Outgoing(2)
        assertFalse(o.stopped)
        o.stop()
        assertTrue(o.stopped)
        val l = FileXfer.Outgoing(3)
        thread { Thread.sleep(50); l.lost() }
        val r = l.await(5_000)
        assertTrue(l.stopped)
        assertEquals(false, r?.ok)
    }
}
