package ru.mychery.band

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class BleForegroundService : Service() {

    companion object {
        const val PREFS_NAME = "mychery_band_prefs"
        const val KEY_SAVED_MAC = "saved_mac"
        const val KEY_SAVED_NAME = "saved_name"
        const val KEY_LIFT_TO_WAKE = "lift_to_wake"
        const val KEY_CALLS_ENABLED = "calls_enabled"
        const val KEY_NOTIFS_ENABLED = "notifs_enabled"

        const val ACTION_START_AUTOCONNECT = "ru.mychery.band.ACTION_START_AUTOCONNECT"
        const val ACTION_INCOMING_CALL = "ru.mychery.band.ACTION_INCOMING_CALL"
        const val ACTION_CALL_ENDED = "ru.mychery.band.ACTION_CALL_ENDED"
        const val ACTION_APP_NOTIFICATION = "ru.mychery.band.ACTION_APP_NOTIFICATION"

        const val EXTRA_CALLER = "extra_caller"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_NOTIF_TITLE = "extra_notif_title"
        const val EXTRA_NOTIF_TEXT = "extra_notif_text"

        private const val CHANNEL_ID = "mychery_ble_channel"
        private const val NOTIF_ID = 1001
    }

    interface Listener {
        fun onUiStateChanged(snapshot: UiSnapshot)
    }

    data class UiSnapshot(
        val connected: Boolean = false,
        val statusText: String = "Отключено",
        val deviceName: String = "MyChery E14FDB",
        val battery: Int? = null,
        val heartRate: Int? = null,
        val activity: WeLoopProtocol.ActivityData? = null,
        val deviceState: WeLoopProtocol.DeviceState70? = null,
        val logs: String = ""
    )

    inner class LocalBinder : Binder() {
        fun getService(): BleForegroundService = this@BleForegroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: Listener? = null

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var ancsServer: AncsGattServer? = null
    private var gatt: BluetoothGatt? = null
    private var wlWriteChar: BluetoothGattCharacteristic? = null
    private var batChar: BluetoothGattCharacteristic? = null
    private var hrChar: BluetoothGattCharacteristic? = null

    private var snapshot = UiSnapshot()
    private val logLines = ArrayDeque<String>()
    private val sysChunks = mutableMapOf<Int, ByteArray>()

    private sealed class GattOp {
        data class WriteChar(val ch: BluetoothGattCharacteristic, val data: ByteArray, val label: String) : GattOp()
        data class ReadChar(val ch: BluetoothGattCharacteristic) : GattOp()
        data class EnableNotify(val ch: BluetoothGattCharacteristic) : GattOp()
        data class Delay(val ms: Long) : GattOp()
    }

    private val opQueue = ArrayDeque<GattOp>()
    private var opInFlight = false
    private val opTimeoutRunnable = Runnable {
        opInFlight = false
        drainQueue()
    }

    private var scanning = false
    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: ""
            val hasWlUuid = result.scanRecord?.serviceUuids?.any { it.uuid == WeLoopProtocol.WELOOP_SERVICE } == true
            if (name.contains("chery", true) || name.contains("weloop", true) || hasWlUuid) {
                stopScan()
                appendLog("Найден браслет: ${if (name.isNotBlank()) name else dev.address}")
                saveDevice(dev.address, if (name.isNotBlank()) name else "MyChery E14FDB")
                connectMac(dev.address, autoConnect = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        createNotificationChannel()
        startForegroundSafe("Ожидание браслета MyChery...")
        ancsServer = AncsGattServer(this) { appendLog(it) }.also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe(snapshot.statusText)
        when (intent?.action) {
            ACTION_INCOMING_CALL -> {
                val caller = intent.getStringExtra(EXTRA_CALLER) ?: "Входящий звонок"
                ancsServer?.sendIncomingCall(caller)
            }
            ACTION_CALL_ENDED -> {
                ancsServer?.clearIncomingCall()
            }
            ACTION_APP_NOTIFICATION -> {
                val app = intent.getStringExtra(EXTRA_APP_NAME) ?: "App"
                val title = intent.getStringExtra(EXTRA_NOTIF_TITLE) ?: app
                val text = intent.getStringExtra(EXTRA_NOTIF_TEXT) ?: ""
                ancsServer?.sendMessageNotification(app, title, text)
            }
            else -> {
                val savedMac = getSavedMac()
                if (!savedMac.isNullOrBlank() && gatt == null) {
                    connectMac(savedMac, autoConnect = true)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopScan()
        disconnectInternal(closeGatt = true)
        ancsServer?.stop()
        super.onDestroy()
    }

    fun setListener(l: Listener?) {
        listener = l
        l?.onUiStateChanged(snapshot)
    }

    fun getSavedMac(): String? =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SAVED_MAC, null)

    private fun saveDevice(mac: String, name: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SAVED_MAC, mac)
            .putString(KEY_SAVED_NAME, name)
            .apply()
    }

    fun forgetSavedDevice() {
        stopScan()
        disconnectInternal(closeGatt = true)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_SAVED_MAC)
            .remove(KEY_SAVED_NAME)
            .apply()
        updateSnapshot { copy(connected = false, statusText = "Браслет отвязан") }
        appendLog("Сохранённый браслет удалён.")
    }

    fun testIncomingCall() {
        ancsServer?.sendIncomingCall("Тест звонка")
        mainHandler.postDelayed({ ancsServer?.clearIncomingCall() }, 5000L)
    }

    @SuppressLint("MissingPermission")
    fun startScanAndBind() {
        val adapter = bluetoothAdapter ?: run { appendLog("Bluetooth недоступен."); return }
        if (!adapter.isEnabled) { appendLog("Включите Bluetooth на телефоне."); return }
        val scanner = adapter.bluetoothLeScanner ?: return
        stopScan()
        scanning = true
        updateSnapshot { copy(statusText = "Поиск MyChery E14FDB...") }
        appendLog("Сканирование BLE (12 сек)...")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        mainHandler.postDelayed({
            if (scanning) {
                stopScan()
                if (!snapshot.connected) {
                    updateSnapshot { copy(statusText = "Браслет не найден рядом") }
                    appendLog("Поиск завершён: устройство не найдено.")
                }
            }
        }, 12000L)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    fun connectMac(mac: String, autoConnect: Boolean = true) {
        val adapter = bluetoothAdapter ?: return
        disconnectInternal(closeGatt = true)
        val device = adapter.getRemoteDevice(mac)
        updateSnapshot { copy(statusText = "Автоподключение к $mac...") }
        appendLog("Постоянное BLE-подключение к $mac")
        gatt = device.connectGatt(this, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal(closeGatt: Boolean) {
        mainHandler.removeCallbacks(opTimeoutRunnable)
        opQueue.clear()
        opInFlight = false
        wlWriteChar = null
        batChar = null
        hrChar = null
        if (closeGatt) {
            try { gatt?.disconnect() } catch (_: Exception) {}
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
        }
    }

    fun sendWeLoopCommand(data: ByteArray, label: String) {
        val ch = wlWriteChar ?: run { appendLog("Не подключено ($label)"); return }
        enqueueOp(GattOp.WriteChar(ch, data, label))
    }

    // ИСПРАВЛЕНО: 0x70 идёт ПЕРВЫМ + пауза 550 мс, затем 0x8C (время), затем 0x90 (шаги)
    fun syncAllNow() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sysChunks.clear()
        sendWeLoopCommand(WeLoopProtocol.buildReadStatePacket(), "READ STATE 0x70")
        enqueueOp(GattOp.Delay(550L))
        sendWeLoopCommand(WeLoopProtocol.buildSyncTimePacket(), "SYNC TIME 0x8C")
        enqueueOp(GattOp.Delay(250L))
        sendWeLoopCommand(WeLoopProtocol.buildGetStepsPacket(), "GET STEPS 0x90")
        if (prefs.contains(KEY_LIFT_TO_WAKE)) {
            val liftOn = prefs.getBoolean(KEY_LIFT_TO_WAKE, true)
            sendWeLoopCommand(WeLoopProtocol.buildLiftToWakePacket(liftOn), "LIFT-TO-WAKE 0x80")
        }
        batChar?.let { enqueueOp(GattOp.ReadChar(it)) }
    }

    fun setLiftToWake(enable: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LIFT_TO_WAKE, enable)
            .apply()
        sendWeLoopCommand(WeLoopProtocol.buildLiftToWakePacket(enable), "LIFT-TO-WAKE 0x80=${if (enable) 1 else 0}")
    }

    private fun enqueueOp(op: GattOp) {
        mainHandler.post {
            opQueue.addLast(op)
            drainQueue()
        }
    }

    @SuppressLint("MissingPermission")
    private fun drainQueue() {
        if (opInFlight || opQueue.isEmpty()) return
        val activeGatt = gatt ?: run { opQueue.clear(); return }
        val op = opQueue.removeFirst()

        if (op is GattOp.Delay) {
            opInFlight = true
            mainHandler.postDelayed({
                opInFlight = false
                drainQueue()
            }, op.ms)
            return
        }

        opInFlight = true
        mainHandler.removeCallbacks(opTimeoutRunnable)
        mainHandler.postDelayed(opTimeoutRunnable, 1500L)

        var started = false
        when (op) {
            is GattOp.WriteChar -> {
                appendLog("TX (${op.label}): ${WeLoopProtocol.toHex(op.data)}")
                val writeType = if ((op.ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

                started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activeGatt.writeCharacteristic(op.ch, op.data, writeType) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.ch.writeType = writeType
                    @Suppress("DEPRECATION")
                    op.ch.value = op.data
                    @Suppress("DEPRECATION")
                    activeGatt.writeCharacteristic(op.ch)
                }
            }
            is GattOp.ReadChar -> started = activeGatt.readCharacteristic(op.ch)
            is GattOp.EnableNotify -> {
                activeGatt.setCharacteristicNotification(op.ch, true)
                val desc = op.ch.getDescriptor(WeLoopProtocol.CCCD_UUID)
                if (desc != null) {
                    started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        activeGatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        activeGatt.writeDescriptor(desc)
                    }
                }
            }
            is GattOp.Delay -> {}
        }
        if (!started) {
            opInFlight = false
            mainHandler.removeCallbacks(opTimeoutRunnable)
            drainQueue()
        }
    }

    private fun finishOp() {
        mainHandler.post {
            mainHandler.removeCallbacks(opTimeoutRunnable)
            opInFlight = false
            drainQueue()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val devName = g.device?.name ?: "MyChery E14FDB"
                ancsServer?.registerConnectedDevice(g.device)
                appendLog("Подключено к $devName (фоновый режим + ANCS активны)")
                updateSnapshot { copy(connected = true, deviceName = devName, statusText = "Подключено (в фоне)") }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                appendLog("Связь потеряна (status=$status) — ждём браслет рядом...")
                mainHandler.post {
                    opQueue.clear()
                    opInFlight = false
                    wlWriteChar = null
                }
                updateSnapshot { copy(connected = false, statusText = "Ожидание браслета рядом...") }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val wlSvc = g.getService(WeLoopProtocol.WELOOP_SERVICE)
            wlWriteChar = wlSvc?.getCharacteristic(WeLoopProtocol.WELOOP_WRITE)
            val wlNotify = wlSvc?.getCharacteristic(WeLoopProtocol.WELOOP_NOTIFY)
            batChar = g.getService(WeLoopProtocol.BATTERY_SERVICE)?.getCharacteristic(WeLoopProtocol.BATTERY_LEVEL)
            hrChar = g.getService(WeLoopProtocol.HEART_RATE_SERVICE)?.getCharacteristic(WeLoopProtocol.HEART_RATE_MEAS)

            wlNotify?.let { enqueueOp(GattOp.EnableNotify(it)) }
            hrChar?.let { enqueueOp(GattOp.EnableNotify(it)) }
            syncAllNow()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = finishOp()
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = finishOp()

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleCharRead(characteristic, value)
            finishOp()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            handleCharRead(characteristic, characteristic.value ?: ByteArray(0))
            finishOp()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleCharNotify(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleCharNotify(characteristic, characteristic.value ?: ByteArray(0))
        }
    }

    private fun handleCharRead(ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (ch.uuid == WeLoopProtocol.BATTERY_LEVEL && value.isNotEmpty()) {
            val pct = value[0].toInt() and 0xFF
            appendLog("Заряд батареи: $pct%")
            updateSnapshot { copy(battery = pct) }
        }
    }

    private fun handleCharNotify(ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (ch.uuid == WeLoopProtocol.HEART_RATE_MEAS && value.size >= 2) {
            val flags = value[0].toInt() and 0xFF
            val bpm = if ((flags and 0x01) != 0 && value.size >= 3) {
                (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
            } else {
                value[1].toInt() and 0xFF
            }
            appendLog("Пульс: $bpm уд/мин")
            updateSnapshot { copy(heartRate = bpm) }
            return
        }

        if (ch.uuid == WeLoopProtocol.WELOOP_NOTIFY && value.size >= 2) {
            appendLog("RX: ${WeLoopProtocol.toHex(value)}")
            val cmd = value[0].toInt() and 0xFF
            when (cmd) {
                0x90 -> WeLoopProtocol.parsePedometer90(value)?.let { act -> updateSnapshot { copy(activity = act) } }
                0x70 -> {
                    val idx = value[1].toInt() and 0xFF
                    sysChunks[idx] = value.copyOfRange(2, value.size)
                    if (idx == 0) {
                        val sortedKeys = sysChunks.keys.sortedDescending()
                        val total = sortedKeys.sumOf { sysChunks[it]?.size ?: 0 }
                        val merged = ByteArray(total)
                        var off = 0
                        for (k in sortedKeys) {
                            val part = sysChunks[k] ?: continue
                            System.arraycopy(part, 0, merged, off, part.size)
                            off += part.size
                        }
                        sysChunks.clear()
                        WeLoopProtocol.parseSystemState70(merged)?.let { st -> updateSnapshot { copy(deviceState = st) } }
                    }
                }
            }
        }
    }

    private fun updateSnapshot(block: UiSnapshot.() -> UiSnapshot) {
        mainHandler.post {
            snapshot = snapshot.block()
            updateNotification(buildNotifText())
            listener?.onUiStateChanged(snapshot)
        }
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        mainHandler.post {
            logLines.addLast("[$ts] $msg")
            while (logLines.size > 80) logLines.removeFirst()
            snapshot = snapshot.copy(logs = logLines.joinToString("
"))
            listener?.onUiStateChanged(snapshot)
        }
    }

    private fun buildNotifText(): String {
        val stepsPart = snapshot.activity?.let { " · ${it.steps} ш." } ?: ""
        val batPart = snapshot.battery?.let { " · $it%" } ?: ""
        return "${snapshot.statusText}$stepsPart$batPart"
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "Связь с браслетом MyChery", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Черри Браслет")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun startForegroundSafe(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
