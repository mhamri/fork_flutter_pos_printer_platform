package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import com.sersoluciones.flutter_pos_printer_platform.PrintOutcome
import java.io.IOException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal interface ClassicPrinterLink {
    val statusReplies: StatusReplies
    val isLost: Boolean
    val closedAtDeadline: Boolean

    @Throws(IOException::class)
    fun write(bytes: ByteArray, offset: Int, length: Int)

    fun closeAtDeadline()
}

internal class ClassicJobTimeouts(val probeMs: Long, val confirmMs: Long, val writeMs: Long)

internal enum class LinkAction { NONE, CLOSE_AS_LOST, CLOSE_QUIETLY }

internal class ClassicJobResult(val outcome: Map<String, Any?>, val linkAction: LinkAction)

// See README.md, "Print results".
internal class ClassicJobSender(private val deadlines: ScheduledExecutorService) {

    fun send(link: ClassicPrinterLink, bytes: ByteArray, timeouts: ClassicJobTimeouts): ClassicJobResult {
        if (link.isLost) return ClassicJobResult(PrintOutcome.failed("Bluetooth printer is not connected"), LinkAction.NONE)

        val replies = link.statusReplies
        val deadline = deadlines.schedule({ link.closeAtDeadline() }, timeouts.writeMs, TimeUnit.MILLISECONDS)
        var written = 0
        var jobWriteStarted = false
        val printerAnswers: Boolean
        try {
            if (!replies.wasAsked) {
                requestStatus(link)
                replies.await(timeouts.probeMs)
                if (link.isLost) {
                    return ClassicJobResult(PrintOutcome.failed("Bluetooth connection dropped before the job was sent"), LinkAction.NONE)
                }
            }
            printerAnswers = replies.hasAnswered
            while (written < bytes.size) {
                val length = minOf(WRITE_CHUNK_BYTES, bytes.size - written)
                jobWriteStarted = true
                link.write(bytes, written, length)
                written += length
            }
            if (printerAnswers) requestStatus(link)
        } catch (error: Exception) {
            val outcome = writeInterrupted(link, error, jobWriteStarted, written, bytes.size, timeouts.writeMs)
            return ClassicJobResult(outcome, LinkAction.CLOSE_AS_LOST)
        } finally {
            deadline.cancel(false)
        }

        if (!printerAnswers) return ClassicJobResult(PrintOutcome.sent(null, SILENT_PRINTER_REASON), LinkAction.NONE)

        val status = replies.await(timeouts.confirmMs)
        return when {
            status != null -> ClassicJobResult(PrintOutcome.sent(status, null), LinkAction.NONE)
            link.isLost -> ClassicJobResult(
                PrintOutcome.cutOff("Bluetooth connection dropped before the printer confirmed the job"),
                LinkAction.NONE,
            )
            else -> ClassicJobResult(
                PrintOutcome.sent(null, "Bluetooth printer took every byte but did not confirm the job within ${timeouts.confirmMs / 1000} s"),
                LinkAction.CLOSE_QUIETLY,
            )
        }
    }

    private fun requestStatus(link: ClassicPrinterLink) {
        link.statusReplies.request()
        val request = PrintOutcome.OFFLINE_CAUSE_STATUS_REQUEST
        link.write(request, 0, request.size)
    }

    private fun writeInterrupted(
        link: ClassicPrinterLink,
        error: Exception,
        jobWriteStarted: Boolean,
        written: Int,
        total: Int,
        writeTimeoutMs: Long,
    ): Map<String, Any?> {
        val reason = when {
            link.closedAtDeadline -> "Bluetooth printer did not take the job within ${writeTimeoutMs / 1000} s (stopped at byte $written of $total)"
            written == total -> "Bluetooth connection dropped after the job was written, before the printer confirmed it: ${error.message}"
            else -> "Bluetooth connection dropped at byte $written of $total: ${error.message}"
        }
        return if (jobWriteStarted) PrintOutcome.cutOff(reason) else PrintOutcome.failed(reason)
    }

    private companion object {
        const val WRITE_CHUNK_BYTES = 512
        const val SILENT_PRINTER_REASON =
            "Bluetooth printer took every byte. It does not answer status requests, so it cannot confirm the job"
    }
}
