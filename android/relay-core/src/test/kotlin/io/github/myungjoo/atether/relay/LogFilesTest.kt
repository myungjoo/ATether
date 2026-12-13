package io.github.myungjoo.atether.relay

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun LogFiles.lines() =
        ByteArrayOutputStream().also(::copyTo).toString("UTF-8").split("\n").filter { it.isNotEmpty() }

    @Test
    fun staysWithinItsLimitAndKeepsTheNewestLines() {
        val random = java.util.Random(1) // digits that compress badly, so old segments must go
        val log = LogFiles(tmp.root, "log", maxBytes = 20_000, segmentBytes = 4_000)
        val all = (0 until 5_000).map { "$it ${random.nextLong()}" }
        all.forEach(log::append)
        val used = tmp.root.listFiles()!!.sumOf { it.length() }
        assertTrue("$used bytes", used in 10_000..20_000)
        val kept = log.lines()
        assertTrue(kept.size > 300)
        assertEquals(all.takeLast(kept.size), kept)
    }

    @Test
    fun continuesAfterARestart() {
        LogFiles(tmp.root, "log", 100_000, 50).use { l -> repeat(10) { l.append("before $it") } }
        val log = LogFiles(tmp.root, "log", 100_000, 50)
        repeat(10) { log.append("after $it") }
        assertEquals((0 until 10).map { "before $it" } + (0 until 10).map { "after $it" }, log.lines())
        log.clear()
        assertEquals(emptyList<String>(), log.lines())
    }

    @Test
    fun diskErrorsDoNotReachTheCaller() {
        val file = File(tmp.root, "file").apply { writeText("x") }
        LogFiles(file, "log", 1000).append("lost")
    }

    @Test
    fun countsRepeatedMessages() {
        val f = RepeatFilter()
        val out = (1..100).flatMap { f.filter("stream $it failed", 1_000L + it) }
        assertEquals((1..5).map { "stream $it failed" }, out)
        assertEquals(listOf("other"), f.filter("other", 2_000))
        assertEquals(listOf("(95 more like this: stream 100 failed)", "stream 7 failed"), f.filter("stream 7 failed", 61_001))
    }
}
