package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import com.sersoluciones.flutter_pos_printer_platform.PrintOutcome
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// The printer answers status requests in the order it reads them, so the n-th status-shaped byte answers request n.
// Counting them keeps a late reply to an earlier request from answering a later one.
internal class StatusReplies {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var requestsSent = 0L
    private var repliesSeen = 0L
    private var awaitedRequest = 0L
    private var awaitedReply: Int? = null
    private var ended = false

    val wasAsked: Boolean
        get() = lock.withLock { requestsSent > 0 }

    val hasAnswered: Boolean
        get() = lock.withLock { repliesSeen > 0 }

    fun request() {
        lock.withLock {
            requestsSent++
            awaitedRequest = requestsSent
            awaitedReply = null
        }
    }

    fun read(bytes: ByteArray, count: Int) {
        for (i in 0 until count) {
            val value = bytes[i].toInt() and 0xFF
            if (PrintOutcome.isOfflineCauseStatus(value)) take(value)
        }
    }

    private fun take(value: Int) {
        lock.withLock {
            if (repliesSeen == requestsSent) return
            repliesSeen++
            if (repliesSeen == awaitedRequest) {
                awaitedReply = value
                changed.signalAll()
            }
        }
    }

    fun await(timeoutMs: Long): Int? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (awaitedReply == null && !ended) {
                val left = deadline - System.nanoTime()
                if (left <= 0) break
                changed.awaitNanos(left)
            }
            val reply = awaitedReply
            awaitedRequest = 0
            awaitedReply = null
            return reply
        }
    }

    fun end() {
        lock.withLock {
            ended = true
            changed.signalAll()
        }
    }
}
