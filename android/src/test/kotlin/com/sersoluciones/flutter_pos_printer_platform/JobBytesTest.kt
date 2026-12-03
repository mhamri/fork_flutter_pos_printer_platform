package com.sersoluciones.flutter_pos_printer_platform

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

internal class JobBytesTest {
    @Test
    fun `a byte array argument is the job`() {
        assertContentEquals(byteArrayOf(0x1B, 0x40), jobBytes(byteArrayOf(0x1B, 0x40)))
    }

    @Test
    fun `a list of numbers is the job, one byte per number`() {
        assertContentEquals(byteArrayOf(0x1B, 0x40, -1), jobBytes(listOf(27, 64, 255)))
    }

    @Test
    fun `a missing argument is no job`() {
        assertNull(jobBytes(null))
    }

    @Test
    fun `an argument of another type is no job`() {
        assertNull(jobBytes("1B40"))
    }

    @Test
    fun `an empty job is no job, so nothing reports it as sent`() {
        assertNull(jobBytes(ByteArray(0)))
        assertNull(jobBytes(emptyList<Int>()))
    }
}
