package ru.mychery.band

import android.Manifest
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

class MainActivity : AppCompatActivity(), BleForegroundService.Listener {

    private var bleService: BleForegroundService? = null
    private var bound = false
    private var updatingUi = false
    private var alarmHour = 7
    private var alarmMinute = 30

    private lateinit var tvStatus: TextView
    private lateinit var tvBattery: TextView
    private lateinit var tvSteps: TextView
    private lateinit var pbSteps: ProgressBar
    private lateinit var tvActivityDetails: TextView
    private lateinit var tvHeartRate: TextView
    private lateinit var tvDeviceMeta: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnPickAlarmTime: Button

    private lateinit var swLiftToWake: MaterialSwitch
    private lateinit var swCalls: MaterialSwitch
    private lateinit var swNotifs: MaterialSwitch
    private lateinit var swAutoHr: MaterialSwitch
    private lateinit var swAutoSync: MaterialSwitch
    private lateinit var swMsgLight: MaterialSwitch
    private lateinit var swAntiLost: MaterialSwitch
    private lateinit var swVibrate: MaterialSwitch
    private lateinit var swRightHand: MaterialSwitch
    private lateinit var swDnd: MaterialSwitch
    private lateinit var swSedentary: MaterialSwitch
    private lateinit var spBacklight: Spinner

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startAndBindService()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as BleForegroundService.LocalBinder
            bleService = binder.getService()
            bound = true
            bleService?.setListener(this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            bleService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvBattery = findViewById(R.id.tvBattery)
        tvSteps = findViewById(R.id.tvSteps)
        pbSteps = findViewById(R.id.pbSteps)
        tvActivityDetails = findViewById(R.id.tvActivityDetails)
        tvHeartRate = findViewById(R.id.tvHeartRate)
        tvDeviceMeta = findViewById(R.id.tvDeviceMeta)
        tvLog = findViewById(R.id.tvLog)
        btnPickAlarmTime = findViewById(R.id.btnPickAlarmTime)

        swLiftToWake = findViewById(R.id.swLiftToWake)
        swCalls = findViewById(R.id.swCalls)
        swNotifs = findViewById(R.id.swNotifs)
        swAutoHr = findViewById(R.id.swAutoHr)
        swAutoSync = findViewById(R.id.swAutoSync)
        swMsgLight = findViewById(R.id.swMsgLight)
        swAntiLost = findViewById(R.id.swAntiLost)
        swVibrate = findViewById(R.id.swVibrate)
        swRightHand = findViewById(R.id.swRightHand)
        swDnd = findViewById(R.id.swDnd)
        swSedentary = findViewById(R.id.swSedentary)
        spBacklight = findViewById(R.id.spBacklight)

        val prefs = getSharedPreferences(BleForegroundService.PREFS_NAME, Context.MODE_PRIVATE)
        swCalls.isChecked = prefs.getBoolean(BleForegroundService.KEY_CALLS_ENABLED, true)
        swNotifs.isChecked = prefs.getBoolean(BleForegroundService.KEY_NOTIFS_ENABLED, true)

        val blOptions = arrayOf("Только ночью (0)", "Всегда включена (1)", "Выключена (2)", "Авто (3)")
        spBacklight.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, blOptions)

        findViewById<Button>(R.id.btnScanConnect).setOnClickListener { bleService?.startScanAndBind() }
        findViewById<Button>(R.id.btnSyncNow).setOnClickListener { bleService?.syncAllNow() }
        findViewById<Button>(R.id.btnSyncTimeOnly).setOnClickListener {
            bleService?.sendWeLoopCommand(WeLoopProtocol.buildSyncTimePacket(), "SYNC TIME 0x8C")
        }
        findViewById<Button>(R.id.btnReboot).setOnClickListener {
            bleService?.sendWeLoopCommand(WeLoopProtocol.buildRebootPacket(), "REBOOT 0x84")
        }
        findViewById<Button>(R.id.btnForget).setOnClickListener { bleService?.forgetSavedDevice() }
        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.btnTestCall).setOnClickListener { bleService?.testIncomingCall() }
        findViewById<Button>(R.id.btnCopyLog).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MyCheryLog", tvLog.text))
            Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
        }

        btnPickAlarmTime.setOnClickListener {
            TimePickerDialog(this, { _, h, m ->
                alarmHour = h
                alarmMinute = m
                btnPickAlarmTime.text = String.format(Locale.getDefault(), "Время: %02d:%02d", h, m)
            }, alarmHour, alarmMinute, true).show()
        }
        findViewById<Button>(R.id.btnSaveAlarm).setOnClickListener {
            val pkt = WeLoopProtocol.buildAlarmPacket(0, alarmHour, alarmMinute, true, 0x1F)
            bleService?.sendWeLoopCommand(pkt, "ALARM %02d:%02d".format(alarmHour, alarmMinute))
        }

        swCalls.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(BleForegroundService.KEY_CALLS_ENABLED, checked).apply()
        }
        swNotifs.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(BleForegroundService.KEY_NOTIFS_ENABLED, checked).apply()
        }
        swLiftToWake.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.setLiftToWake(checked)
        }
        swAutoHr.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildAutoHrPacket(checked), "AUTO HR 0x97")
        }
        swAutoSync.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildAutoSyncPacket(checked), "AUTO SYNC 0x98")
        }
        swMsgLight.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildMessageLightPacket(checked), "MSG LIGHT 0x8D")
        }
        swAntiLost.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildAntiLostPacket(checked), "ANTI LOST 0x89")
        }
        swVibrate.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildVibrateSettingPacket(checked), "VIBRATE 0x88")
        }
        swRightHand.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildWearHandPacket(checked), "WEAR HAND 0x95")
        }
        swDnd.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildDndPacket(checked), "DND 0x86")
        }
        swSedentary.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) bleService?.sendWeLoopCommand(WeLoopProtocol.buildSedentaryPacket(checked), "SEDENTARY 0x8F")
        }

        spBacklight.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!updatingUi) {
                    bleService?.sendWeLoopCommand(WeLoopProtocol.buildBacklightPacket(pos), "BACKLIGHT 0x7E=$pos")
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        ensurePermissionsAndStart()
    }

    override fun onStart() {
        super.onStart()
        if (hasBlePermissions()) startAndBindService()
    }

    override fun onStop() {
        if (bound) {
            bleService?.setListener(null)
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_SCAN)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasBlePermissions(): Boolean {
        val ble = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return ble.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun ensurePermissionsAndStart() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAndBindService()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startAndBindService() {
        val intent = Intent(this, BleForegroundService::class.java).apply {
            action = BleForegroundService.ACTION_START_AUTOCONNECT
        }
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onUiStateChanged(snapshot: BleForegroundService.UiSnapshot) {
        updatingUi = true
        try {
            tvStatus.text = snapshot.statusText
            tvBattery.text = snapshot.battery?.let { "$it%" } ?: "--%"
            tvHeartRate.text = snapshot.heartRate?.let { "$it уд/мин" } ?: "-- уд/мин"

            snapshot.activity?.let { act ->
                tvSteps.text = String.format(Locale("ru"), "%,d шагов", act.steps)
                pbSteps.progress = act.steps.coerceIn(0, pbSteps.max)
                val distStr = if (act.distanceMeters < 1000) "${act.distanceMeters} м" else String.format(Locale("ru"), "%.2f км", act.distanceKm)
                tvActivityDetails.text = String.format(
                    Locale("ru"),
                    "Дистанция: %s  ·  Калории: %.1f ккал",
                    distStr, act.caloriesKcal
                )
            }

            snapshot.deviceState?.let { st ->
                tvDeviceMeta.text = "MAC: ${st.mac}  ·  Прошивка: ${st.firmware}"
                swLiftToWake.isChecked = st.liftToWake
                swAutoHr.isChecked = st.autoHr
                swAutoSync.isChecked = st.autoSync
                swMsgLight.isChecked = st.messageLight
                swAntiLost.isChecked = st.antiLost
                swRightHand.isChecked = st.rightHand
                swSedentary.isChecked = st.sedentary
                swDnd.isChecked = st.dndEnabled
                if (st.backlightMode in 0..3) spBacklight.setSelection(st.backlightMode)
            }

            tvLog.text = snapshot.logs
        } finally {
            updatingUi = false
        }
    }
}
