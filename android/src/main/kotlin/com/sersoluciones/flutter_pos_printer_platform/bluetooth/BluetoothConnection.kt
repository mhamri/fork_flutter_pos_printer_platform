/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Bundle
import android.os.Handler
import android.util.Log
import com.sersoluciones.flutter_pos_printer_platform.ConnectAnswer
import com.sersoluciones.flutter_pos_printer_platform.PrintOutcome
import com.sersoluciones.flutter_pos_printer_platform.R
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothConnection(private val mHandler: Handler) : IBluetoothConnection {

    private val mAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private var mConnectThread: ConnectThread? = null
    private var mConnectedThread: ConnectedThread? = null
    private var mState: Int = BluetoothConstants.STATE_NONE
    private var mAddress: String? = null

    override val state: Int
        @Synchronized get() = mState

    override val address: String?
        @Synchronized get() = mAddress

    @Synchronized
    override fun connect(address: String, answer: ConnectAnswer) {
        val device = remoteDevice(address)
        if (device == null) {
            answer.give(false)
            return
        }

        mConnectThread?.cancel()
        mConnectThread = null
        mConnectedThread?.close()
        mConnectedThread = null

        mAddress = address
        val thread = ConnectThread(device, answer)
        mConnectThread = thread
        changeState(BluetoothConstants.STATE_CONNECTING)
        thread.start()
        answer.onDeadline { connectTimedOut(thread) }
    }

    private fun connectTimedOut(thread: ConnectThread) {
        synchronized(this) {
            if (mConnectThread !== thread) return
            mConnectThread = null
            changeState(BluetoothConstants.STATE_NONE)
        }
        thread.cancel()
    }

    @Synchronized
    override fun stop() {
        mConnectThread?.cancel()
        mConnectThread = null
        mConnectedThread?.close()
        mConnectedThread = null
        changeState(BluetoothConstants.STATE_NONE)
    }

    internal fun send(bytes: ByteArray, timeouts: ClassicJobTimeouts): Map<String, Any?> {
        val link = synchronized(this) {
            if (mState == BluetoothConstants.STATE_CONNECTED) mConnectedThread else null
        } ?: return PrintOutcome.failed("Bluetooth printer is not connected")

        val result = jobSender.send(link, bytes, timeouts)
        when (result.linkAction) {
            LinkAction.NONE -> Unit
            LinkAction.CLOSE_AS_LOST -> connectionLost(link)
            LinkAction.CLOSE_QUIETLY -> dropLink(link, lostToast = null)
        }
        return result.outcome
    }

    private fun remoteDevice(address: String): BluetoothDevice? {
        if (!address.matches(ADDRESS_PATTERN)) return null
        return try {
            mAdapter?.getRemoteDevice(address)
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    @Synchronized
    private fun changeState(newState: Int) {
        mState = newState
        mHandler.obtainMessage(BluetoothConstants.MESSAGE_STATE_CHANGE, newState, -1).sendToTarget()
    }

    private fun connected(thread: ConnectThread, socket: BluetoothSocket, input: InputStream, output: OutputStream) {
        val isCurrent = synchronized(this) {
            if (mConnectThread !== thread) return@synchronized false
            mConnectThread = null
            if (!thread.answer.give(true)) {
                changeState(BluetoothConstants.STATE_NONE)
                return@synchronized false
            }
            val link = ConnectedThread(socket, input, output)
            mConnectedThread = link
            link.start()
            changeState(BluetoothConstants.STATE_CONNECTED)
            true
        }
        if (!isCurrent) {
            closeQuietly(socket)
            thread.answer.give(false)
        }
    }

    private fun connectionFailed(thread: ConnectThread) {
        val isCurrent = synchronized(this) {
            if (mConnectThread !== thread) return@synchronized false
            mConnectThread = null
            changeState(BluetoothConstants.STATE_NONE)
            true
        }
        if (isCurrent) showToast(R.string.fail_connect_bt)
        thread.answer.give(false)
    }

    private fun connectionLost(link: ConnectedThread) = dropLink(link, lostToast = R.string.lost_connection_bt)

    private fun dropLink(link: ConnectedThread, lostToast: Int?) {
        if (!link.markLost()) return
        link.close()
        val isCurrent = synchronized(this) {
            if (mConnectedThread !== link) return@synchronized false
            mConnectedThread = null
            changeState(BluetoothConstants.STATE_NONE)
            true
        }
        if (isCurrent && lostToast != null) showToast(lostToast)
    }

    private fun showToast(messageId: Int) {
        val msg = mHandler.obtainMessage(BluetoothConstants.MESSAGE_TOAST)
        msg.data = Bundle().apply { putInt(TOAST, messageId) }
        mHandler.sendMessage(msg)
    }

    private inner class ConnectThread(
        private val device: BluetoothDevice,
        val answer: ConnectAnswer,
    ) : Thread("BluetoothPrinterConnect") {
        private val socket: BluetoothSocket? = try {
            device.createInsecureRfcommSocketToServiceRecord(SampleGattAttributes.SPP_UUID)
        } catch (error: Exception) {
            Log.e(TAG, "Socket: create() failed", error)
            null
        }

        override fun run() {
            val socket = socket ?: return connectionFailed(this)
            try {
                mAdapter?.cancelDiscovery()
            } catch (error: SecurityException) {
                Log.w(TAG, "Could not cancel discovery before connecting", error)
            }
            val streams = try {
                socket.connect()
                socket.inputStream to socket.outputStream
            } catch (error: Exception) {
                closeQuietly(socket)
                return connectionFailed(this)
            }
            connected(this, socket, streams.first, streams.second)
        }

        fun cancel() {
            socket?.let { closeQuietly(it) }
        }
    }

    private inner class ConnectedThread(
        private val socket: BluetoothSocket,
        private val input: InputStream,
        private val output: OutputStream,
    ) : Thread("BluetoothPrinterLink"), ClassicPrinterLink {
        private val buffer = ByteArray(1024)
        private val lost = AtomicBoolean(false)

        override val statusReplies = StatusReplies()

        @Volatile
        override var closedAtDeadline = false
            private set

        override val isLost: Boolean
            get() = lost.get()

        override fun run() {
            while (true) {
                val count = try {
                    input.read(buffer)
                } catch (error: IOException) {
                    -1
                }
                if (count < 0) break
                statusReplies.read(buffer, count)
            }
            connectionLost(this)
        }

        @Throws(IOException::class)
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            output.write(bytes, offset, length)
            output.flush()
        }

        fun markLost(): Boolean {
            if (!lost.compareAndSet(false, true)) return false
            statusReplies.end()
            return true
        }

        override fun closeAtDeadline() {
            closedAtDeadline = true
            close()
        }

        fun close() {
            closeQuietly(socket)
        }
    }

    companion object {
        const val TOAST = "toast"
        private const val TAG = "BluetoothConnection"
        private val ADDRESS_PATTERN = Regex(BluetoothConstants.BLUETOOTH_REGEX)

        // Closing the socket is the only way to end an OutputStream.write that waits for RFCOMM credits.
        private val writeDeadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "BluetoothPrinterWriteDeadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private val jobSender = ClassicJobSender(writeDeadlines)

        private fun closeQuietly(socket: BluetoothSocket) {
            try {
                socket.close()
            } catch (error: IOException) {
                Log.e(TAG, "close() of socket failed", error)
            }
        }
    }
}
