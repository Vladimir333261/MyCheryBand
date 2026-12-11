package ru.mychery.band

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone
import java.util.UUID

object WeLoopProtocol {
    val WELOOP_SERVICE: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-77656C6F6F70")
    val WELOOP_WRITE: UUID   = UUID.fromString("6E400002-B5A3-F393-E0A9-77656C6F6F70")
    val WELOOP_NOTIFY: UUID  = UUID.fromString("6E400003-B5A3-F393-E0A9-77656C6F6F70")

    val BATTERY_SERVICE: UUID = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB")
    val BATTERY_LEVEL: UUID   = UUID.fromString("00002A19-0000-1000-8000-00805F9B34FB")

    val HEART_RATE_SERVICE: UUID = UUID.fromString("0000180D-0000-1000-8000-00805F9B34FB")
    val HEART_RATE_MEAS: UUID    = UUID.fromString("00002A37-0000-1000-8000-00805F9B34FB")

    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private const val WELOOP_EPOCH_2014 = 1388534400L

    fun buildSyncTimePacket(): ByteArray {
        val nowMs = System.currentTimeMillis()
        val wlSec = ((nowMs / 1000L) - WELOOP_EPOCH_2014).toInt()
        val offsetMin = TimeZone.getDefault().getOffset(nowMs) / 60000
        val tz30 = (offsetMin / 30).toByte()
        val tz15 = (offsetMin / 15).toByte()

        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x8C.toByte())
        buf.put(0x00.toByte())
        buf.putInt(wlSec)
        buf.put(tz30)
        buf.put(tz15)
        return buf.array()
    }

    fun buildGetStepsPacket(): ByteArray = byteArrayOf(0x90.toByte(), 0x00)
    fun buildReadStatePacket(): ByteArray = byteArrayOf(0x70.toByte(), 0x00)

    fun buildLiftToWakePacket(enable: Boolean): ByteArray =
        byteArrayOf(0x80.toByte(), 0x00, if (enable) 1 else 0)

    fun buildBacklightPacket(mode: Int): ByteArray =
        byteArrayOf(0x7E.toByte(), 0x00, (mode and 0x03).toByte())

    fun buildAutoHrPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x97.toByte(), 0x00, if (enable) 1 else 0)

    fun buildAutoSyncPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x98.toByte(), 0x00, if (enable) 1 else 0)

    fun buildMessageLightPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x8D.toByte(), 0x00, if (enable) 1 else 0)

    fun buildAntiLostPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x89.toByte(), 0x00, if (enable) 1 else 0)

    fun buildVibrateSettingPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x88.toByte(), 0x00, if (enable) 1 else 0)

    fun buildWearHandPacket(rightHand: Boolean): ByteArray =
        byteArrayOf(0x95.toByte(), 0x00, if (rightHand) 1 else 0)

    fun buildDndPacket(enable: Boolean, startH: Int = 22, startM: Int = 0, endH: Int = 8, endM: Int = 0): ByteArray =
        if (enable) {
            byteArrayOf(0x86.toByte(), 0x00, startH.toByte(), startM.toByte(), endH.toByte(), endM.toByte())
        } else {
            byteArrayOf(0x86.toByte(), 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        }

    // Проверенный 9-байтовый формат разминки WeLoop V2 (0x8F)
    fun buildSedentaryPacket(enable: Boolean): ByteArray =
        byteArrayOf(0x8F.toByte(), 0x00, if (enable) 1 else 0, 9, 0, 19, 0, 0xC0.toByte(), 0x20, 6, 45)

    // Проверенный 4-байтовый формат будильника WeLoop Now2 / MyChery (0x87)
    fun buildAlarmPacket(id: Int, hour: Int, minute: Int, enabled: Boolean, daysMask: Int = 0x1F): ByteArray {
        val hourByte = if (enabled) (hour and 0x7F) else (hour or 0x80)
        val daysByte = if (daysMask == 0) 0x80 else (daysMask and 0x7F)
        return byteArrayOf(
            0x87.toByte(), 0x00,
            id.toByte(),
            hourByte.toByte(),
            (minute and 0xFF).toByte(),
            daysByte.toByte()
        )
    }

    fun buildRebootPacket(): ByteArray =
        byteArrayOf(0x84.toByte(), 0x00)

    data class ActivityData(
        val steps: Int,
        val distanceMeters: Int,
        val distanceKm: Double,
        val caloriesKcal: Double,
        val minuteOfDay: Int
    )

    fun parsePedometer90(bytes: ByteArray): ActivityData? {
        if (bytes.size < 14 || (bytes[0].toInt() and 0xFF) != 0x90) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val steps = bb.getInt(2)
        val distCm = bb.getInt(6)
        val calRaw = bb.getInt(10)
        val minOfDay = if (bytes.size >= 16) (bb.getShort(14).toInt() and 0xFFFF) else 0
        return ActivityData(
            steps = steps,
            distanceMeters = distCm / 100,
            distanceKm = distCm / 100000.0,
            caloriesKcal = calRaw / 1000.0,
            minuteOfDay = minOfDay
        )
    }

    data class DeviceState70(
        val mac: String,
        val firmware: String,
        val backlightMode: Int,
        val liftToWake: Boolean,
        val antiLost: Boolean,
        val messageLight: Boolean,
        val sedentary: Boolean,
        val rightHand: Boolean,
        val autoHr: Boolean,
        val autoSync: Boolean,
        val dndEnabled: Boolean
    )

    // Проверенные смещения 0x70 по реальному дампу MyChery E14FDB:
    // 18..21: DND | 22..27: MAC | 28: st1 | 29: st2
    fun parseSystemState70(fullBytes: ByteArray): DeviceState70? {
        if (fullBytes.size < 30) return null
        val dndOff = (fullBytes[18].toInt() and 0xFF) == 0xFF &&
            (fullBytes[19].toInt() and 0xFF) == 0xFF &&
            (fullBytes[20].toInt() and 0xFF) == 0xFF &&
            (fullBytes[21].toInt() and 0xFF) == 0xFF
        val mac = (22..27).joinToString(":") { "%02X".format(fullBytes[it].toInt() and 0xFF) }
        val st1 = fullBytes[28].toInt() and 0xFF
        val st2 = fullBytes[29].toInt() and 0xFF
        val fw = if (fullBytes.size >= 65 && (fullBytes[63].toInt() != 0 || fullBytes[64].toInt() != 0)) {
            val code = String(fullBytes.sliceArray(59..62)).replace(Regex("[^\x20-\x7E]"), "")
            val ver = "${fullBytes[64].toInt() and 0xFF}.${fullBytes[63].toInt() and 0xFF}"
            if (code.isNotEmpty()) "$code v$ver" else "v$ver"
        } else "—"

        return DeviceState70(
            mac = mac,
            firmware = fw,
            backlightMode = st1 and 0x03,
            liftToWake = ((st1 shr 4) and 1) == 1,
            antiLost = ((st1 shr 5) and 1) == 1,
            messageLight = ((st2 shr 1) and 1) == 1,
            sedentary = ((st2 shr 3) and 1) == 1,
            rightHand = ((st2 shr 4) and 1) == 1,
            autoHr = ((st2 shr 6) and 1) == 1,
            autoSync = ((st2 shr 7) and 1) == 1,
            dndEnabled = !dndOff
        )
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
