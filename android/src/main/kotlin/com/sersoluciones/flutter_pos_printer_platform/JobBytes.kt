package com.sersoluciones.flutter_pos_printer_platform

internal fun jobBytes(argument: Any?): ByteArray? {
    val bytes = when (argument) {
        is ByteArray -> argument
        is List<*> -> ByteArray(argument.size) { i -> (argument[i] as Number).toByte() }
        else -> return null
    }
    return bytes.takeIf { it.isNotEmpty() }
}
