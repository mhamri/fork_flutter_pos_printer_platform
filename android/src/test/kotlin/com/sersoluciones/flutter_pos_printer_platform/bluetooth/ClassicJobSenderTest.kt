package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import com.sersoluciones.flutter_pos_printer_platform.PrintOutcome
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class ClassicJobSenderTest {
    private val deadlines = Executors.newSingleThreadScheduledExecutor()
    private val printers = mutableListOf<FakePrinter>()
    private val sender = ClassicJobSender(deadlines)

    @AfterTest
    fun stop() {
        printers.forEach { it.shutdown() }
        deadlines.shutdownNow()
    }

    private fun printer(vararg replyDelaysMs: Long?): FakePrinter = FakePrinter(replyDelaysMs.toList()).also { printers += it }

    private fun timeouts(probeMs: Long = 300, confirmMs: Long = 5_000, writeMs: Long = 5_000) =
        ClassicJobTimeouts(probeMs = probeMs, confirmMs = confirmMs, writeMs = writeMs)

    private fun job(size: Int) = ByteArray(size) { (it % 7).toByte() }

    private fun timed(block: () -> ClassicJobResult): Pair<ClassicJobResult, Long> {
        val start = System.nanoTime()
        val result = block()
        return result to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    @Test
    fun `a printer that answers the status request after the job confirms the job`() {
        val printer = printer(0, 0)

        val result = sender.send(printer, job(10), timeouts())

        assertEquals(PrintOutcome.sent(0x12, null), result.outcome)
        assertEquals(LinkAction.NONE, result.linkAction)
    }

    @Test
    fun `the job goes to the printer in pieces of 512 bytes`() {
        val printer = printer(0, 0)
        val bytes = job(1_100)

        sender.send(printer, bytes, timeouts())

        val jobPieces = printer.writes.filterNot { it.contentEquals(STATUS_REQUEST) }
        assertEquals(listOf(512, 512, 76), jobPieces.map { it.size })
        assertContentEquals(bytes, jobPieces.reduce { all, piece -> all + piece })
    }

    @Test
    fun `the status request goes after the last byte of the job`() {
        val printer = printer(0, 0)

        sender.send(printer, job(10), timeouts())

        assertContentEquals(STATUS_REQUEST, printer.writes.last())
    }

    @Test
    fun `a job whose first piece throws is cut off, because part of it may have left`() {
        val printer = printer(0, 0).apply { failWriteOf = { piece -> piece.size == 10 } }

        val result = sender.send(printer, job(10), timeouts())

        assertEquals("cutOff", result.outcome["outcome"])
        assertTrue((result.outcome["reason"] as String).contains("at byte 0 of 10"), result.outcome["reason"] as String)
        assertEquals(LinkAction.CLOSE_AS_LOST, result.linkAction)
    }

    @Test
    fun `a job that throws halfway is cut off at the byte where it stopped`() {
        val printer = printer(0, 0).apply { failWriteOf = { piece -> piece.size == 88 } }

        val result = sender.send(printer, job(600), timeouts())

        assertEquals("cutOff", result.outcome["outcome"])
        assertTrue((result.outcome["reason"] as String).contains("at byte 512 of 600"), result.outcome["reason"] as String)
        assertEquals(LinkAction.CLOSE_AS_LOST, result.linkAction)
    }

    @Test
    fun `a job that was written whole but whose status request throws is cut off`() {
        val printer = printer(0, 0)
        printer.failWriteOf = { piece -> piece.contentEquals(STATUS_REQUEST) && printer.writes.any { it.size == 10 } }

        val result = sender.send(printer, job(10), timeouts())

        assertEquals("cutOff", result.outcome["outcome"])
        assertTrue((result.outcome["reason"] as String).contains("after the job was written"), result.outcome["reason"] as String)
        assertEquals(LinkAction.CLOSE_AS_LOST, result.linkAction)
    }

    @Test
    fun `a job the printer does not take before the write deadline is cut off and names the deadline`() {
        val printer = printer(0, 0).apply { blockWriteOf = { piece -> piece.size == 10 } }

        val result = sender.send(printer, job(10), timeouts(writeMs = 1_000))

        assertEquals("cutOff", result.outcome["outcome"])
        assertTrue((result.outcome["reason"] as String).contains("did not take the job within 1 s"), result.outcome["reason"] as String)
        assertEquals(LinkAction.CLOSE_AS_LOST, result.linkAction)
    }

    @Test
    fun `a link that is already lost sends nothing and fails`() {
        val printer = printer(0, 0).apply { lose() }

        val result = sender.send(printer, job(10), timeouts())

        assertEquals("failed", result.outcome["outcome"])
        assertTrue(printer.writes.isEmpty())
        assertEquals(LinkAction.NONE, result.linkAction)
    }

    @Test
    fun `a printer that answered before but does not confirm this job within the confirm timeout makes the job unconfirmed and closes the link quietly`() {
        val printer = printer(0)

        val (result, waitedMs) = timed { sender.send(printer, job(10), timeouts(confirmMs = 1_000)) }

        assertEquals(PrintOutcome.sent(null, "Bluetooth printer took every byte but did not confirm the job within 1 s"), result.outcome)
        assertEquals(LinkAction.CLOSE_QUIETLY, result.linkAction)
        assertTrue(waitedMs >= 900, "waited $waitedMs ms")
    }

    @Test
    fun `a link that drops while the app waits for the status reply cuts the job off`() {
        val printer = printer(0)
        printer.loseAfter(300)

        val result = sender.send(printer, job(10), timeouts())

        assertEquals(PrintOutcome.cutOff("Bluetooth connection dropped before the printer confirmed the job"), result.outcome)
        assertEquals(LinkAction.NONE, result.linkAction)
    }

    @Test
    fun `the first job on a link starts with one status request, so the app learns whether the printer answers`() {
        val printer = printer(0, 0)

        sender.send(printer, job(10), timeouts())

        assertEquals(listOf(3, 10, 3), printer.writes.map { it.size })
        assertContentEquals(STATUS_REQUEST, printer.writes.first())
    }

    @Test
    fun `a printer that never answers gets the job and the app does not wait for a confirmation`() {
        val printer = printer()

        val (result, waitedMs) = timed { sender.send(printer, job(10), timeouts(probeMs = 300, confirmMs = 5_000)) }

        assertEquals(PrintOutcome.sent(null, SILENT_PRINTER_REASON), result.outcome)
        assertEquals(LinkAction.NONE, result.linkAction)
        assertTrue(waitedMs < 1_800, "waited $waitedMs ms")
        assertEquals(listOf(3, 10), printer.writes.map { it.size })
        assertFalse(printer.isLost)
    }

    @Test
    fun `the app asks a printer that never answers only once on a link`() {
        val printer = printer()
        sender.send(printer, job(10), timeouts(probeMs = 1_000))

        val (result, waitedMs) = timed { sender.send(printer, job(20), timeouts(probeMs = 1_000)) }

        assertEquals(PrintOutcome.sent(null, SILENT_PRINTER_REASON), result.outcome)
        assertTrue(waitedMs < 500, "waited $waitedMs ms")
        assertEquals(listOf(3, 10, 20), printer.writes.map { it.size })
    }

    @Test
    fun `a printer whose first answer comes late confirms the next job on the link`() {
        val printer = printer(500, 0)
        val first = sender.send(printer, job(10), timeouts(probeMs = 200))
        assertEquals(PrintOutcome.sent(null, SILENT_PRINTER_REASON), first.outcome)
        awaitAnswer(printer)

        val second = sender.send(printer, job(20), timeouts(probeMs = 200))

        assertEquals(PrintOutcome.sent(0x12, null), second.outcome)
        assertEquals(listOf(3, 10, 20, 3), printer.writes.map { it.size })
    }

    @Test
    fun `a later job on a link where the printer answers sends its status request only after the job`() {
        val printer = printer(0, 0, 0)
        sender.send(printer, job(10), timeouts())

        val result = sender.send(printer, job(20), timeouts())

        assertEquals(PrintOutcome.sent(0x12, null), result.outcome)
        assertEquals(listOf(3, 10, 3, 20, 3), printer.writes.map { it.size })
    }

    @Test
    fun `a link that drops while the app waits for the first answer fails the job and sends none of it`() {
        val printer = printer()
        printer.loseAfter(100)

        val result = sender.send(printer, job(10), timeouts(probeMs = 2_000))

        assertEquals("failed", result.outcome["outcome"])
        assertEquals(listOf(3), printer.writes.map { it.size })
        assertEquals(LinkAction.NONE, result.linkAction)
    }

    @Test
    fun `a first status request that throws fails the job, because no byte of the job left`() {
        val printer = printer().apply { failWriteOf = { piece -> piece.contentEquals(STATUS_REQUEST) } }

        val result = sender.send(printer, job(10), timeouts())

        assertEquals("failed", result.outcome["outcome"])
        assertTrue(printer.writes.isEmpty())
        assertEquals(LinkAction.CLOSE_AS_LOST, result.linkAction)
    }

    @Test
    fun `the wait for the first answer does not use up the time the job has to be written`() {
        val printer = printer().apply { slowWriteMsOf = { piece -> if (piece.size == 10) 300 else 0 } }

        val result = sender.send(printer, job(10), timeouts(probeMs = 400, writeMs = 500))

        assertEquals(PrintOutcome.sent(null, SILENT_PRINTER_REASON), result.outcome)
        assertFalse(printer.isLost)
    }

    @Test
    fun `a write deadline that fires as the job ends closes the link before the send returns, so it cannot close the next job's link`() {
        val deadlineStalled = CountDownLatch(1)
        val printer = printer().apply {
            slowWriteMsOf = { piece -> if (piece.size == 10) 1_300 else 0 }
            stallFirstDeadlineClose = deadlineStalled
        }

        val result = sender.send(printer, job(10), timeouts(probeMs = 100, writeMs = 1_000))
        val lostWhenSendReturned = printer.isLost
        deadlineStalled.countDown()

        assertTrue(lostWhenSendReturned)
        assertEquals(LinkAction.CLOSE_QUIETLY, result.linkAction)
        assertEquals(
            PrintOutcome.sent(null, "Bluetooth printer took every byte just as the 1 s write deadline passed, so the link was closed"),
            result.outcome,
        )
    }

    private fun awaitAnswer(printer: FakePrinter) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!printer.statusReplies.hasAnswered) {
            assertTrue(System.nanoTime() < deadline, "the printer never answered")
            Thread.sleep(10)
        }
    }

    private class FakePrinter(private val replyDelaysMs: List<Long?>) : ClassicPrinterLink {
        private val clock = Executors.newSingleThreadScheduledExecutor()
        private val pieces = mutableListOf<ByteArray>()
        private val closed = CountDownLatch(1)
        private var requestsRead = 0

        override val statusReplies = StatusReplies()

        @Volatile
        override var isLost = false
            private set

        @Volatile
        override var closedAtDeadline = false
            private set

        @Volatile
        var failWriteOf: (ByteArray) -> Boolean = { false }

        @Volatile
        var blockWriteOf: (ByteArray) -> Boolean = { false }

        @Volatile
        var slowWriteMsOf: (ByteArray) -> Long = { 0 }

        @Volatile
        var stallFirstDeadlineClose: CountDownLatch? = null

        private val deadlineCloses = AtomicInteger(0)

        val writes: List<ByteArray>
            get() = synchronized(pieces) { pieces.toList() }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val piece = bytes.copyOfRange(offset, offset + length)
            if (isLost) throw IOException("socket closed")
            if (failWriteOf(piece)) throw IOException("broken pipe")
            if (blockWriteOf(piece)) {
                closed.await()
                throw IOException("socket closed")
            }
            val slowMs = slowWriteMsOf(piece)
            if (slowMs > 0 && closed.await(slowMs, TimeUnit.MILLISECONDS)) throw IOException("socket closed")
            synchronized(pieces) { pieces += piece }
            if (piece.contentEquals(STATUS_REQUEST)) answer(++requestsRead)
        }

        private fun answer(request: Int) {
            val delayMs = replyDelaysMs.getOrNull(request - 1) ?: return
            clock.schedule({ statusReplies.read(byteArrayOf(0x12), 1) }, delayMs, TimeUnit.MILLISECONDS)
        }

        fun loseAfter(delayMs: Long) {
            clock.schedule({ lose() }, delayMs, TimeUnit.MILLISECONDS)
        }

        fun lose() {
            isLost = true
            statusReplies.end()
            closed.countDown()
        }

        override fun closeAtDeadline() {
            val stall = stallFirstDeadlineClose
            if (stall != null && deadlineCloses.getAndIncrement() == 0) stall.await()
            closedAtDeadline = true
            lose()
        }

        fun shutdown() {
            clock.shutdownNow()
        }
    }

    private companion object {
        val STATUS_REQUEST = PrintOutcome.OFFLINE_CAUSE_STATUS_REQUEST
        const val SILENT_PRINTER_REASON =
            "Bluetooth printer took every byte. It does not answer status requests, so it cannot confirm the job"
    }
}
