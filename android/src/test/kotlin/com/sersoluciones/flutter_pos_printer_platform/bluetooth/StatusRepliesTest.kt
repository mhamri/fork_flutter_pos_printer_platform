package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class StatusRepliesTest {
    private val printer = Executors.newSingleThreadScheduledExecutor()
    private val replies = StatusReplies()

    @AfterTest
    fun stopPrinter() {
        printer.shutdownNow()
    }

    private fun printerSends(vararg bytes: Int, afterMs: Long = 0) {
        val reply = ByteArray(bytes.size) { bytes[it].toByte() }
        printer.schedule({ replies.read(reply, reply.size) }, afterMs, TimeUnit.MILLISECONDS)
    }

    private fun elapsedMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    @Test
    fun `a reply answers the request that the app waits for`() {
        replies.request()
        printerSends(0x12, afterMs = 50)

        assertEquals(0x12, replies.await(2_000))
    }

    @Test
    fun `a reply that came before the app started to wait still answers the request`() {
        replies.request()
        replies.read(byteArrayOf(0x16), 1)

        assertEquals(0x16, replies.await(0))
    }

    @Test
    fun `a late reply to an earlier request does not answer the next request`() {
        replies.request()
        assertNull(replies.await(10))

        replies.request()
        replies.read(byteArrayOf(0x12), 1)
        assertNull(replies.await(50))
    }

    @Test
    fun `the reply after a late reply answers the next request`() {
        replies.request()
        assertNull(replies.await(10))

        replies.request()
        replies.read(byteArrayOf(0x12, 0x36), 2)

        assertEquals(0x36, replies.await(50))
    }

    @Test
    fun `a byte without the status reply shape is not a reply`() {
        replies.request()
        replies.read(byteArrayOf(0x11, 0x13, 0x00, 0x7F), 4)

        assertNull(replies.await(50))
        assertFalse(replies.hasAnswered)
    }

    @Test
    fun `only the first count bytes of the buffer are read`() {
        replies.request()
        replies.read(byteArrayOf(0x00, 0x12), 1)

        assertNull(replies.await(50))
    }

    @Test
    fun `a reply that comes when no request is open is ignored`() {
        replies.read(byteArrayOf(0x12), 1)
        assertFalse(replies.hasAnswered)

        replies.request()
        replies.read(byteArrayOf(0x16), 1)
        assertEquals(0x16, replies.await(50))
    }

    @Test
    fun `the wait ends at its timeout when the printer does not answer`() {
        replies.request()

        val waited = elapsedMs { assertNull(replies.await(200)) }

        assertTrue(waited in 150..1_500, "waited $waited ms")
    }

    @Test
    fun `the wait ends at once when the link ends`() {
        replies.request()
        printer.schedule({ replies.end() }, 100, TimeUnit.MILLISECONDS)

        val waited = elapsedMs { assertNull(replies.await(10_000)) }

        assertTrue(waited < 2_000, "waited $waited ms")
    }

    @Test
    fun `the link knows that the printer answered, even when the answer came after the wait`() {
        replies.request()
        assertNull(replies.await(10))
        assertFalse(replies.hasAnswered)

        replies.read(byteArrayOf(0x12), 1)

        assertTrue(replies.hasAnswered)
    }

    @Test
    fun `the link knows whether the app ever asked the printer for its status`() {
        assertFalse(replies.wasAsked)

        replies.request()

        assertTrue(replies.wasAsked)
    }
}
