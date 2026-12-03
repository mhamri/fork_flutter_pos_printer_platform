package com.sersoluciones.flutter_pos_printer_platform.bluetooth

import com.sersoluciones.flutter_pos_printer_platform.ConnectAnswer

sealed interface IBluetoothConnection {
    val state: Int
    val address: String?
    fun connect(address: String, answer: ConnectAnswer)
    fun stop()
}
