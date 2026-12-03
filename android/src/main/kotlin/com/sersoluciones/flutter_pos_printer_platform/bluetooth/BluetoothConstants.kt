package com.sersoluciones.flutter_pos_printer_platform.bluetooth

object BluetoothConstants {
    const val STATE_NONE = 0
    const val STATE_CONNECTING = 2
    const val STATE_CONNECTED = 3

    const val MESSAGE_STATE_CHANGE = 1
    const val MESSAGE_TOAST = 5

    const val BLUETOOTH_REGEX = "^([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})$"
}
