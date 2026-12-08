package com.ftms.treadmillpacer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

object FtmsProtocol {
    val FTMS_SERVICE_UUID: UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
    val TREADMILL_DATA_UUID: UUID = UUID.fromString("00002acd-0000-1000-8000-00805f9b34fb")
    val CONTROL_POINT_UUID: UUID = UUID.fromString("00002ad9-0000-1000-8000-00805f9b34fb")
    val MACHINE_STATUS_UUID: UUID = UUID.fromString("00002ada-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    val RESULT_NAMES = mapOf(
        0x01 to "Success",
        0x02 to "Op Code Not Supported",
        0x03 to "Invalid Parameter",
        0x04 to "Operation Failed",
        0x05 to "Control Not Permitted"
    )

    val STATUS_NAMES = mapOf(
        0x01 to "Reset",
        0x02 to "Stopped or Paused by User",
        0x03 to "Stopped by Safety Key",
        0x04 to "Started or Resumed by User",
        0x05 to "Target Speed Changed",
        0x06 to "Target Incline Changed",
        0xFF to "Control Permission Lost"
    )

    fun buildRequestControl(): ByteArray = byteArrayOf(0x00)

    fun buildSetTargetSpeed(kmh: Double): ByteArray {
        val raw = (kmh * 100.0).roundToInt().coerceIn(100, 2200)
        return ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x02.toByte())
            .putShort(raw.toShort())
            .array()
    }

    fun buildSetTargetIncline(pct: Double): ByteArray {
        val raw = (pct * 10.0).roundToInt().coerceIn(0, 150)
        return ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x03.toByte())
            .putShort(raw.toShort())
            .array()
    }

    fun buildStartResume(): ByteArray = byteArrayOf(0x07)
    fun buildStop(): ByteArray = byteArrayOf(0x08, 0x01)
    fun buildPause(): ByteArray = byteArrayOf(0x08, 0x02)

    data class TreadmillTelemetry(
        val speedKmh: Double?,
        val avgSpeedKmh: Double?,
        val distanceMeters: Int?,
        val inclinePct: Double?
    )

    fun parseTreadmillData(bytes: ByteArray): TreadmillTelemetry? {
        if (bytes.size < 2) return null
        val flags = readUInt16LE(bytes, 0)
        var offset = 2
        var speed: Double? = null
        var avgSpeed: Double? = null
        var dist: Int? = null
        var inc: Double? = null

        if ((flags and 0x0001) == 0 && offset + 2 <= bytes.size) {
            speed = readUInt16LE(bytes, offset) * 0.01
            offset += 2
        }
        if ((flags and 0x0002) != 0 && offset + 2 <= bytes.size) {
            avgSpeed = readUInt16LE(bytes, offset) * 0.01
            offset += 2
        }
        if ((flags and 0x0004) != 0 && offset + 3 <= bytes.size) {
            dist = readUInt24LE(bytes, offset)
            offset += 3
        }
        if ((flags and 0x0008) != 0 && offset + 2 <= bytes.size) {
            inc = readInt16LE(bytes, offset) * 0.1
            offset += if (offset + 4 <= bytes.size) 4 else 2
        }

        return TreadmillTelemetry(speed, avgSpeed, dist, inc)
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { String.format(Locale.US, "0x%02X", it.toInt() and 0xFF) }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readInt16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)

    private fun readUInt24LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)
}
