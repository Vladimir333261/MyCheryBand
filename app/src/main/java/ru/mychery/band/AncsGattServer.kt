package ru.mychery.band

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AncsGattServer(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    companion object {
        val ANCS_SERVICE: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
        val CHAR_NOTIFICATION_SOURCE: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
        val CHAR_CONTROL_POINT: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
        val CHAR_DATA_SOURCE: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        const val CAT_INCOMING_CALL: Byte = 1
        const val CAT_SOCIAL: Byte = 4
    }

    data class AncsItem(
        val uid: Int,
        val categoryId: Byte,
        val appId: String,
        val title: String,
        val message: String
    )

    private val handler = Handler(Looper.getMainLooper())
    private var gattServer: BluetoothGattServer? = null
    private var nsChar: BluetoothGattCharacteristic? = null
    private var dsChar: BluetoothGattCharacteristic? = null

    private val uidGen = AtomicInteger(1)
    private val activeItems = ConcurrentHashMap<Int, AncsItem>()
    private val connectedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private var activeCallUid: Int? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (gattServer != null) return
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val server = bm.openGattServer(context, serverCallback) ?: run {
            onLog("ANCS: не удалось открыть GATT-сервер")
            return
        }

        val service = BluetoothGattService(ANCS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val ns = BluetoothGattCharacteristic(
            CHAR_NOTIFICATION_SOURCE,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        }

        val cp = BluetoothGattCharacteristic(
            CHAR_CONTROL_POINT,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val ds = BluetoothGattCharacteristic(
            CHAR_DATA_SOURCE,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        }

        service.addCharacteristic(ns)
        service.addCharacteristic(cp)
        service.addCharacteristic(ds)

        nsChar = ns
        dsChar = ds
        gattServer = server
        server.addService(service)
        onLog("ANCS-сервер звонков и уведомлений запущен")
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        try { gattServer?.close() } catch (_: Exception) {}
        gattServer = null
        connectedDevices.clear()
        activeItems.clear()
    }

    fun registerConnectedDevice(device: BluetoothDevice?) {
        if (device != null) {
            connectedDevices[device.address] = device
        }
    }

    fun sendIncomingCall(caller: String) {
        clearIncomingCall()
        val uid = uidGen.incrementAndGet()
        activeCallUid = uid
        val item = AncsItem(uid, CAT_INCOMING_CALL, "com.apple.mobilephone", caller.ifBlank { "Входящий звонок" }, "Входящий звонок")
        activeItems[uid] = item
        notifySource(eventId = 0, categoryId = CAT_INCOMING_CALL, uid = uid)
        onLog("ANCS: входящий звонок -> ${item.title}")
    }

    fun clearIncomingCall() {
        val uid = activeCallUid ?: return
        activeCallUid = null
        activeItems.remove(uid)
        notifySource(eventId = 2, categoryId = CAT_INCOMING_CALL, uid = uid)
        onLog("ANCS: звонок завершён")
    }

    fun sendMessageNotification(appName: String, title: String, text: String) {
        val uid = uidGen.incrementAndGet()
        val item = AncsItem(
            uid = uid,
            categoryId = CAT_SOCIAL,
            appId = appName,
            title = title.ifBlank { appName },
            message = text.ifBlank { title }
        )
        activeItems[uid] = item
        if (activeItems.size > 30) {
            activeItems.keys.minOrNull()?.let { activeItems.remove(it) }
        }
        notifySource(eventId = 0, categoryId = CAT_SOCIAL, uid = uid)
        onLog("ANCS: уведомление [$appName] ${item.title}")
    }

    @SuppressLint("MissingPermission")
    private fun notifySource(eventId: Byte, categoryId: Byte, uid: Int) {
        val server = gattServer ?: return
        val ch = nsChar ?: return
        val payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put(eventId)
            .put(0.toByte())
            .put(categoryId)
            .put(1.toByte())
            .putInt(uid)
            .array()

        connectedDevices.values.forEach { dev ->
            sendNotifyChunk(server, dev, ch, payload)
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendNotifyChunk(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        ch: BluetoothGattCharacteristic,
        data: ByteArray
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, ch, false, data)
            } else {
                @Suppress("DEPRECATION")
                ch.value = data
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, ch, false)
            }
        } catch (_: Exception) {}
    }

    private fun buildDataSourceResponse(req: ByteArray): ByteArray? {
        if (req.size < 5) return null
        val cmdId = req[0].toInt() and 0xFF
        if (cmdId != 0) return null

        val uid = ByteBuffer.wrap(req, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val item = activeItems[uid] ?: return null

        val out = ByteArrayOutputStream()
        out.write(0)
        out.write(req, 1, 4)

        var pos = 5
        while (pos < req.size) {
            val attrId = req[pos].toInt() and 0xFF
            pos += 1
            var maxLen = 64
            if (attrId == 1 || attrId == 2 || attrId == 3) {
                if (pos + 2 <= req.size) {
                    maxLen = (req[pos].toInt() and 0xFF) or ((req[pos + 1].toInt() and 0xFF) shl 8)
                    pos += 2
                }
            }
            val rawStr = when (attrId) {
                0 -> item.appId
                1 -> item.title
                2 -> ""
                3 -> item.message
                4 -> "0"
                5 -> ""
                else -> ""
            }
            val utf8 = truncateUtf8(rawStr, maxLen.coerceAtMost(96))
            out.write(attrId)
            out.write(utf8.size and 0xFF)
            out.write((utf8.size shr 8) and 0xFF)
            out.write(utf8)
        }
        return out.toByteArray()
    }

    private fun truncateUtf8(s: String, maxBytes: Int): ByteArray {
        val full = s.toByteArray(StandardCharsets.UTF_8)
        if (full.size <= maxBytes) return full
        var len = maxBytes
        while (len > 0 && (full[len].toInt() and 0xC0) == 0x80) len--
        return full.copyOf(len.coerceAtLeast(0))
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                connectedDevices[device.address] = device
            } else {
                connectedDevices.remove(device.address)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            connectedDevices[device.address] = device
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            connectedDevices[device.address] = device
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            connectedDevices[device.address] = device
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (characteristic.uuid == CHAR_CONTROL_POINT && value != null) {
                val resp = buildDataSourceResponse(value) ?: return
                val server = gattServer ?: return
                val ds = dsChar ?: return
                var idx = 0
                var delayMs = 20L
                while (idx < resp.size) {
                    val end = (idx + 20).coerceAtMost(resp.size)
                    val chunk = resp.copyOfRange(idx, end)
                    handler.postDelayed({ sendNotifyChunk(server, device, ds, chunk) }, delayMs)
                    idx = end
                    delayMs += 35L
                }
            }
        }
    }
}
