package com.ftms.treadmillpacer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), TreadmillService.Listener {

    private var service: TreadmillService? = null
    private var bound = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeDayFilter = "ALL"
    private var lastRenderedListSignature = ""
    private var logVisible = false

    private var scanning = false
    private val foundDevices = LinkedHashMap<String, BluetoothDevice>()
    private var scanDialogAdapter: ArrayAdapter<String>? = null
    private val scanDisplayList = ArrayList<String>()
    private val scanAddressList = ArrayList<String>()
    private var activeScanCallback: ScanCallback? = null

    private lateinit var tvStatusPill: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnScanAll: Button
    private lateinit var btnDemo: Button
    private lateinit var btnDisconnect: Button

    private lateinit var btnBeeps: Button
    private lateinit var btnVoice: Button
    private lateinit var btnVibrate: Button
    private lateinit var btnNudge: Button
    private lateinit var btnTestAlert: Button
    private lateinit var btnSettings: Button
    private lateinit var btnBatterySettings: Button

    private lateinit var tvToast: TextView
    private lateinit var tvWarningBanner: TextView

    private lateinit var tvWorkoutTitle: TextView
    private lateinit var tvStepCounter: TextView
    private lateinit var tvPhaseBadge: TextView
    private lateinit var tvTotalLeft: TextView
    private lateinit var tvLiveSpeed: TextView
    private lateinit var tvTargetSpeedSub: TextView
    private lateinit var tvStepLeft: TextView
    private lateinit var tvInclineSub: TextView
    private lateinit var pbStep: ProgressBar
    private lateinit var pbTotal: ProgressBar
    private lateinit var tvLiveIncline: TextView
    private lateinit var tvDistance: TextView
    private lateinit var tvElapsed: TextView
    private lateinit var tvAvgSpeed: TextView
    private lateinit var tvNextUp: TextView

    private lateinit var btnStartPause: Button
    private lateinit var btnSkip: Button
    private lateinit var btnSpdDown: Button
    private lateinit var btnSpdUp: Button
    private lateinit var btnIncDown: Button
    private lateinit var btnIncUp: Button
    private lateinit var btnEstop: Button

    private lateinit var btnNewWorkout: Button
    private lateinit var btnEditSelected: Button
    private lateinit var dayChipContainer: LinearLayout
    private lateinit var presetContainer: LinearLayout
    private lateinit var btnToggleLog: Button
    private lateinit var tvLogBox: TextView

    private var pendingScanAll: Boolean? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            val scanAll = pendingScanAll
            pendingScanAll = null
            if (scanAll != null) startBleScanDialog(scanAll)
        } else {
            service?.appendLog("ERR: Required Bluetooth/Notification permissions denied")
            AlertDialog.Builder(this)
                .setTitle("Permissions Required")
                .setMessage("Grant Nearby Devices and Notifications so the app can connect to your treadmill and stay active in the background.")
                .setPositiveButton("Open Settings") { _, _ -> openAppSettings() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as TreadmillService.LocalBinder).getService()
            service = s
            bound = true
            s.setListener(this@MainActivity)
            tvLogBox.text = s.getLogs().joinToString("\n")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        val intent = Intent(this, TreadmillService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)

        requestMissingPermissionsIfNeeded(startScanAfter = null)
    }

    override fun onDestroy() {
        stopBleScan()
        if (bound) {
            service?.setListener(null)
            unbindService(serviceConnection)
            bound = false
        }
        super.onDestroy()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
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

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMissingPermissionsIfNeeded(startScanAfter: Boolean?) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            if (startScanAfter != null) startBleScanDialog(startScanAfter)
        } else {
            pendingScanAll = startScanAfter
            permLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanDialog(showAll: Boolean) {
        val bm = getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter? = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AlertDialog.Builder(this)
                .setTitle("Bluetooth is Off")
                .setMessage("Turn on Bluetooth on your phone, then try connecting again.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            service?.appendLog("ERR: BLE Scanner unavailable")
            return
        }

        foundDevices.clear()
        scanDisplayList.clear()
        scanAddressList.clear()
        scanDisplayList.add("Scanning for ${if (showAll) "all BLE devices" else "FTMS treadmills (0x1826)"}...")

        val listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, scanDisplayList)
        scanDialogAdapter = listAdapter

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (showAll) "Select BLE Device" else "Select FTMS Treadmill")
            .setAdapter(listAdapter) { _, which ->
                if (which < scanAddressList.size) {
                    val addr = scanAddressList[which]
                    val dev = foundDevices[addr]
                    stopBleScan()
                    if (dev != null) {
                        val svcIntent = Intent(this, TreadmillService::class.java)
                        ContextCompat.startForegroundService(this, svcIntent)
                        service?.connectToDevice(dev)
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> stopBleScan() }
            .setOnDismissListener { stopBleScan() }
            .create()

        dialog.show()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = dev.name ?: result.scanRecord?.deviceName ?: "Unknown BLE"
                if (!showAll && name == "Unknown BLE" && result.scanRecord?.serviceUuids?.any { it.uuid == FtmsProtocol.FTMS_SERVICE_UUID } != true) {
                    return
                }
                if (!foundDevices.containsKey(addr)) {
                    foundDevices[addr] = dev
                    mainHandler.post {
                        if (scanAddressList.isEmpty()) scanDisplayList.clear()
                        scanAddressList.add(addr)
                        scanDisplayList.add("$name\n$addr  (${result.rssi} dBm)")
                        scanDialogAdapter?.notifyDataSetChanged()
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                mainHandler.post {
                    service?.appendLog("ERR: BLE scan failed (code $errorCode)")
                }
            }
        }

        activeScanCallback = callback
        scanning = true
        val filters = if (showAll) {
            emptyList()
        } else {
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(FtmsProtocol.FTMS_SERVICE_UUID)).build())
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, callback)
        service?.appendLog("SYS: Started BLE scan (showAll=$showAll)")

        mainHandler.postDelayed({ stopBleScan() }, 12000L)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (!scanning) return
        scanning = false
        val cb = activeScanCallback
        activeScanCallback = null
        if (cb != null && hasAllPermissions()) {
            try {
                val bm = getSystemService(BluetoothManager::class.java)
                bm?.adapter?.bluetoothLeScanner?.stopScan(cb)
            } catch (_: Exception) {}
        }
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }

    private data class DraftStepRow(
        val container: LinearLayout,
        val etName: EditText,
        val etMin: EditText,
        val etSec: EditText,
        val etSpeed: EditText,
        val etIncline: EditText
    )

    private fun openWorkoutEditorDialog(existing: WorkoutPreset?, isNewFromScratch: Boolean) {
        val snap = service?.getSnapshot()
        if (snap != null && snap.status != WorkoutStatus.IDLE) {
            AlertDialog.Builder(this)
                .setTitle("Workout Running")
                .setMessage("Stop the active workout before creating or editing workouts.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val initialSteps = if (isNewFromScratch || existing == null) {
            listOf(
                WorkoutStep("Warm-up", "warmup", 180, 6.0, 1.0),
                WorkoutStep("Main Pace", "steady", 600, 10.0, 1.0),
                WorkoutStep("Cool-down", "cooldown", 120, 6.0, 1.0)
            )
        } else {
            existing.steps
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "WORKOUT NAME"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        })

        val etWorkoutName = EditText(this).apply {
            setText(if (isNewFromScratch || existing == null) "" else existing.name)
            hint = "e.g., 14 km/h Intervals or Morning Climb"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 15f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedBg("#11161F", "#37475E", 10)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        }
        root.addView(etWorkoutName)

        root.addView(TextView(this).apply {
            text = "CATEGORY / DAY TAG"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        })

        val spTag = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                WorkoutCatalog.TAG_OPTIONS
            )
            val initTag = if (isNewFromScratch || existing == null) "CUSTOM" else existing.day
            val idx = WorkoutCatalog.TAG_OPTIONS.indexOf(initTag).coerceAtLeast(0)
            setSelection(idx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(4)
            }
        }
        root.addView(spTag)

        val stepsHeaderRow = makeRow(12)
        stepsHeaderRow.addView(TextView(this).apply {
            text = "WORKOUT STEPS"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E676"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val stepsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val draftRows = mutableListOf<DraftStepRow>()

        fun refreshStepIndices() {
            for (i in draftRows.indices) {
                val lbl = draftRows[i].container.findViewWithTag<TextView>("step_num")
                lbl?.text = "STEP ${i + 1}"
            }
        }

        fun addStepRow(step: WorkoutStep) {
            lateinit var draft: DraftStepRow
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = roundedBg("#151C28", "#2E3C51", 10)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }

            val topBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvNum = TextView(this).apply {
                tag = "step_num"
                text = "STEP ${draftRows.size + 1}"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#00D2FF"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val btnUp = makeSmallBtn("▲", "#1E293B", "#475569") {
                val idx = draftRows.indexOf(draft)
                if (idx > 0) {
                    draftRows.removeAt(idx)
                    draftRows.add(idx - 1, draft)
                    stepsContainer.removeView(card)
                    stepsContainer.addView(card, idx - 1)
                    refreshStepIndices()
                }
            }
            val btnDown = makeSmallBtn("▼", "#1E293B", "#475569") {
                val idx = draftRows.indexOf(draft)
                if (idx >= 0 && idx < draftRows.size - 1) {
                    draftRows.removeAt(idx)
                    draftRows.add(idx + 1, draft)
                    stepsContainer.removeView(card)
                    stepsContainer.addView(card, idx + 1)
                    refreshStepIndices()
                }
            }
            val btnDel = makeSmallBtn("✕", "#3A1014", "#EF4444") {
                if (draftRows.size > 1) {
                    draftRows.remove(draft)
                    stepsContainer.removeView(card)
                    refreshStepIndices()
                }
            }

            topBar.addView(tvNum)
            topBar.addView(btnUp, LinearLayout.LayoutParams(dp(36), dp(32)).apply { marginEnd = dp(4) })
            topBar.addView(btnDown, LinearLayout.LayoutParams(dp(36), dp(32)).apply { marginEnd = dp(4) })
            topBar.addView(btnDel, LinearLayout.LayoutParams(dp(36), dp(32)))
            card.addView(topBar)

            val etName = EditText(this).apply {
                setText(step.name)
                hint = "Step label (e.g., Sprint 1, Warm-up)"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                textSize = 13f
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = roundedBg("#0A0E14", "#37475E", 8)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            }
            card.addView(etName)

            val numRow = makeRow(6)
            val mins = step.durationSec / 60
            val secs = step.durationSec % 60

            fun makeLabeledField(label: String, initial: String, isDecimal: Boolean): Pair<LinearLayout, EditText> {
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply {
                    text = label
                    textSize = 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#94A3B8"))
                })
                val et = EditText(this).apply {
                    setText(initial)
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    gravity = Gravity.CENTER
                    inputType = if (isDecimal) {
                        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    } else {
                        InputType.TYPE_CLASS_NUMBER
                    }
                    setPadding(dp(6), dp(7), dp(6), dp(7))
                    background = roundedBg("#0A0E14", "#37475E", 8)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    }
                }
                col.addView(et)
                return col to et
            }

            val fMin = makeLabeledField("MIN", mins.toString(), isDecimal = false)
            val fSec = makeLabeledField("SEC", secs.toString(), isDecimal = false)
            val fSpd = makeLabeledField("KM/H", String.format(Locale.US, "%.1f", step.speedKmh), isDecimal = true)
            val fInc = makeLabeledField("INC %", String.format(Locale.US, "%.1f", step.inclinePct), isDecimal = true)

            numRow.addView(fMin.first, weightLp(1f, right = 3, heightDp = 54))
            numRow.addView(fSec.first, weightLp(1f, left = 3, right = 3, heightDp = 54))
            numRow.addView(fSpd.first, weightLp(1.15f, left = 3, right = 3, heightDp = 54))
            numRow.addView(fInc.first, weightLp(1.15f, left = 3, heightDp = 54))
            card.addView(numRow)

            draft = DraftStepRow(card, etName, fMin.second, fSec.second, fSpd.second, fInc.second)
            draftRows.add(draft)
            stepsContainer.addView(card)
        }

        val btnAddStep = makeSmallBtn("+ Add Step", "#092415", "#00E676") {
            val last = draftRows.lastOrNull()
            val prevSpd = last?.etSpeed?.text?.toString()?.toDoubleOrNull() ?: 6.0
            val prevInc = last?.etIncline?.text?.toString()?.toDoubleOrNull() ?: 1.0
            addStepRow(WorkoutStep("Step ${draftRows.size + 1}", "walk", 60, prevSpd, prevInc))
        }
        stepsHeaderRow.addView(btnAddStep, LinearLayout.LayoutParams(dp(105), dp(34)))
        root.addView(stepsHeaderRow)

        for (s in initialSteps) addStepRow(s)
        root.addView(stepsContainer)

        val title = when {
            isNewFromScratch || existing == null -> "Create Custom Workout"
            existing.isBuiltIn -> "Edit Built-In Preset"
            else -> "Edit Custom Workout"
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Save Workout") { _, _ ->
                val maxSpd = service?.getSnapshot()?.settings?.maxSpeedCap ?: 18.0
                val maxInc = service?.getSnapshot()?.settings?.maxInclineCap ?: 15.0
                val builtSteps = draftRows.mapIndexed { idx, row ->
                    val sName = row.etName.text.toString().trim().ifEmpty { "Step ${idx + 1}" }
                    val m = (row.etMin.text.toString().toIntOrNull() ?: 0).coerceIn(0, 120)
                    val sec = (row.etSec.text.toString().toIntOrNull() ?: 0).coerceIn(0, 59)
                    val totalDur = (m * 60 + sec).coerceAtLeast(5)
                    val spd = (row.etSpeed.text.toString().replace(',', '.').toDoubleOrNull() ?: 6.0)
                        .coerceIn(WorkoutCatalog.HARD_MIN_SPEED, maxSpd)
                    val inc = (row.etIncline.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0)
                        .coerceIn(WorkoutCatalog.HARD_MIN_INCLINE, maxInc)
                    WorkoutStep(
                        name = sName,
                        type = WorkoutCatalog.inferStepType(sName, spd, inc),
                        durationSec = totalDur,
                        speedKmh = spd,
                        inclinePct = inc
                    )
                }

                val targetId = if (isNewFromScratch || existing == null) {
                    "custom_${UUID.randomUUID().toString().take(8)}"
                } else {
                    existing.id
                }
                val tag = WorkoutCatalog.TAG_OPTIONS.getOrElse(spTag.selectedItemPosition) { "CUSTOM" }
                val wName = etWorkoutName.text.toString().trim().ifEmpty { "Custom Workout" }

                service?.saveCustomOrEditedWorkout(
                    WorkoutPreset(
                        id = targetId,
                        day = tag,
                        name = wName,
                        note = WorkoutCatalog.buildAutoNote(builtSteps),
                        steps = builtSteps,
                        isBuiltIn = existing?.isBuiltIn == true && !isNewFromScratch
                    )
                )
            }
            .setNegativeButton("Cancel", null)

        if (!isNewFromScratch && existing != null) {
            if (!existing.isBuiltIn) {
                builder.setNeutralButton("Delete") { _, _ ->
                    service?.deleteCustomWorkout(existing.id)
                }
            } else if (existing.isModifiedBuiltIn) {
                builder.setNeutralButton("Reset Default") { _, _ ->
                    service?.resetBuiltInPreset(existing.id)
                }
            }
        }

        builder.show()
    }

    private fun openSettingsDialog() {
        val current = service?.getSnapshot()?.settings ?: AppSettings()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#0B0F17"))
        }

        fun addNumInput(label: String, value: String, decimal: Boolean): EditText {
            root.addView(TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
            })
            return EditText(this).apply {
                setText(value)
                setTextColor(Color.WHITE)
                textSize = 15f
                inputType = if (decimal) {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                } else {
                    InputType.TYPE_CLASS_NUMBER
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedBg("#11161F", "#37475E", 8)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                }
                root.addView(this)
            }
        }

        val etMaxSpd = addNumInput("MAX SPEED CAP (KM/H)", String.format(Locale.US, "%.1f", current.maxSpeedCap), true)
        val etMaxInc = addNumInput("MAX INCLINE CAP (%)", String.format(Locale.US, "%.1f", current.maxInclineCap), true)
        val etWarnLead = addNumInput("PRE-CHANGE WARNING LEAD (SECONDS)", current.warnLeadSec.toString(), false)

        val cbKeepOffset = CheckBox(this).apply {
            text = "Keep +/- manual speed & incline offset across step changes"
            isChecked = current.keepManualOffsetAcrossSteps
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        root.addView(cbKeepOffset)

        AlertDialog.Builder(this)
            .setTitle("Safety & Workout Settings")
            .setView(root)
            .setPositiveButton("Save") { _, _ ->
                val maxSpd = (etMaxSpd.text.toString().replace(',', '.').toDoubleOrNull() ?: current.maxSpeedCap)
                    .coerceIn(4.0, WorkoutCatalog.HARD_MAX_SPEED)
                val maxInc = (etMaxInc.text.toString().replace(',', '.').toDoubleOrNull() ?: current.maxInclineCap)
                    .coerceIn(0.0, WorkoutCatalog.HARD_MAX_INCLINE)
                val lead = (etWarnLead.text.toString().toIntOrNull() ?: current.warnLeadSec)
                    .coerceIn(3, 20)
                service?.updateSettings(
                    AppSettings(
                        maxSpeedCap = maxSpd,
                        maxInclineCap = maxInc,
                        warnLeadSec = lead,
                        keepManualOffsetAcrossSteps = cbKeepOffset.isChecked
                    )
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onSnapshotChanged(s: ServiceSnapshot) {
        when {
            s.reconnecting -> {
                tvStatusPill.text = "Reconnecting (${s.reconnectAttempt}/5)"
                tvStatusPill.setTextColor(Color.parseColor("#FF9F0A"))
                tvStatusPill.background = pillBg("#2A1E08", "#FF9F0A")
            }
            s.connected -> {
                tvStatusPill.text = s.deviceName
                tvStatusPill.setTextColor(Color.parseColor("#00E676"))
                tvStatusPill.background = pillBg("#092415", "#00E676")
            }
            s.demoMode -> {
                tvStatusPill.text = "Demo Active"
                tvStatusPill.setTextColor(Color.parseColor("#00D2FF"))
                tvStatusPill.background = pillBg("#07222B", "#00D2FF")
            }
            else -> {
                tvStatusPill.text = "Disconnected"
                tvStatusPill.setTextColor(Color.parseColor("#94A3B8"))
                tvStatusPill.background = pillBg("#18202C", "#37475E")
            }
        }

        btnDisconnect.isEnabled = s.connected || s.reconnecting
        btnDemo.text = if (s.demoMode) "Demo: ON" else "Demo: OFF"
        btnDemo.background = pillBg(if (s.demoMode) "#07222B" else "#18202C", if (s.demoMode) "#00D2FF" else "#37475E")

        styleToggle(btnBeeps, "Beeps", s.beepsEnabled, "#00E676")
        styleToggle(btnVoice, "Voice", s.voiceEnabled, "#00E676")
        styleToggle(btnVibrate, "Vibrate", s.vibrateEnabled, "#00E676")
        styleToggle(btnNudge, "Nudge", s.nudgeEnabled, "#FF9F0A")

        if (s.toastMessage != null) {
            tvToast.visibility = View.VISIBLE
            tvToast.text = s.toastMessage
            tvToast.background = roundedBg(
                if (s.toastIsError) "#3A1014" else "#2E2208",
                if (s.toastIsError) "#FF3B30" else "#FF9F0A",
                10
            )
            tvToast.setTextColor(if (s.toastIsError) Color.parseColor("#FECACA") else Color.parseColor("#FDE68A"))
        } else {
            tvToast.visibility = View.GONE
        }

        if (s.warningKind != WarningKind.NONE && s.warningText.isNotBlank()) {
            tvWarningBanner.visibility = View.VISIBLE
            tvWarningBanner.text = s.warningText
            val (bg, stroke) = when (s.warningKind) {
                WarningKind.SPEEDUP -> "#DC2626" to "#FDE047"
                WarningKind.INCLINE -> "#B45309" to "#FDE047"
                WarningKind.SLOWDOWN -> "#0369A1" to "#00D2FF"
                WarningKind.NONE -> "#11161F" to "#37475E"
            }
            tvWarningBanner.background = roundedBg(bg, stroke, 14, strokeDp = 3)
        } else {
            tvWarningBanner.visibility = View.GONE
        }

        val steps = s.preset.steps
        val cur = steps.getOrNull(s.segIndex) ?: steps.first()
        val next = steps.getOrNull(s.segIndex + 1)
        val totalDur = s.preset.totalDurationSec

        tvWorkoutTitle.text = "[${s.preset.day}] ${s.preset.name}"
        tvStepCounter.text = "STEP ${s.segIndex + 1} / ${steps.size}"

        val prefix = when (s.status) {
            WorkoutStatus.IDLE -> "READY • "
            WorkoutStatus.PAUSED -> "PAUSED • "
            WorkoutStatus.RUNNING -> ""
        }
        tvPhaseBadge.text = prefix + cur.name.uppercase(Locale.US)

        val segRem = if (s.status == WorkoutStatus.IDLE) cur.durationSec.toDouble() else max(0.0, cur.durationSec - s.segElapsedSec)
        var remAfter = 0.0
        for (i in (s.segIndex + 1) until steps.size) remAfter += steps[i].durationSec
        val totalRem = if (s.status == WorkoutStatus.IDLE) totalDur.toDouble() else segRem + remAfter

        tvTotalLeft.text = "TOTAL LEFT ${WorkoutCatalog.formatTime(totalRem)}"

        val shownSpd = if (s.connected || s.demoMode) s.liveSpeed else 0.0
        val shownInc = if ((s.connected || s.demoMode) && s.status != WorkoutStatus.IDLE) s.liveIncline else s.targetIncline

        tvLiveSpeed.text = String.format(Locale.US, "%.1f", shownSpd)
        val spdOffsetStr = if (s.manualSpeedOffset != 0.0) String.format(Locale.US, " (%+.1f)", s.manualSpeedOffset) else ""
        tvTargetSpeedSub.text = "KM/H • TGT ${String.format(Locale.US, "%.1f", s.targetSpeed)}$spdOffsetStr"
        tvStepLeft.text = WorkoutCatalog.formatTime(segRem)
        val incOffsetStr = if (s.manualInclineOffset != 0.0) String.format(Locale.US, " (%+.1f%%)", s.manualInclineOffset) else ""
        tvInclineSub.text = "INC ${String.format(Locale.US, "%.1f", shownInc)}% • TGT ${String.format(Locale.US, "%.1f", s.targetIncline)}%$incOffsetStr"

        val stepPct = if (s.status == WorkoutStatus.IDLE) 0 else ((s.segElapsedSec / max(1, cur.durationSec)) * 100.0).roundToInt().coerceIn(0, 100)
        val totalPct = if (s.status == WorkoutStatus.IDLE) 0 else (((totalDur - totalRem) / max(1, totalDur)) * 100.0).roundToInt().coerceIn(0, 100)
        pbStep.progress = stepPct
        pbTotal.progress = totalPct

        tvLiveIncline.text = String.format(Locale.US, "%.1f%%", shownInc)
        tvDistance.text = String.format(Locale.US, "%.2f km", s.liveDistanceM / 1000.0)
        tvElapsed.text = WorkoutCatalog.formatTime(s.totalElapsedSec)
        tvAvgSpeed.text = String.format(Locale.US, "%.1f", s.liveAvgSpeed)

        tvNextUp.text = if (next != null) {
            "NEXT: ${next.name} • ${String.format(Locale.US, "%.1f", next.speedKmh)} km/h @ ${String.format(Locale.US, "%.1f", next.inclinePct)}% (${WorkoutCatalog.formatTime(next.durationSec.toDouble())})"
        } else {
            "NEXT: Finish & Stop"
        }

        val isIdle = s.status == WorkoutStatus.IDLE
        btnNewWorkout.isEnabled = isIdle
        btnEditSelected.isEnabled = isIdle

        when (s.status) {
            WorkoutStatus.IDLE -> {
                btnStartPause.text = "START WORKOUT"
                btnStartPause.setTextColor(Color.parseColor("#04130A"))
                btnStartPause.background = roundedBg("#00E676", "#00E676", 14)
                btnSkip.isEnabled = false
                btnSpdDown.isEnabled = false
                btnSpdUp.isEnabled = false
                btnIncDown.isEnabled = false
                btnIncUp.isEnabled = false
            }
            WorkoutStatus.RUNNING -> {
                btnStartPause.text = "PAUSE"
                btnStartPause.setTextColor(Color.parseColor("#1C1002"))
                btnStartPause.background = roundedBg("#FBBF24", "#D97706", 14)
                btnSkip.isEnabled = true
                btnSpdDown.isEnabled = true
                btnSpdUp.isEnabled = true
                btnIncDown.isEnabled = true
                btnIncUp.isEnabled = true
            }
            WorkoutStatus.PAUSED -> {
                btnStartPause.text = "RESUME"
                btnStartPause.setTextColor(Color.parseColor("#04121C"))
                btnStartPause.background = roundedBg("#38BDF8", "#0284C7", 14)
                btnSkip.isEnabled = true
                btnSpdDown.isEnabled = false
                btnSpdUp.isEnabled = false
                btnIncDown.isEnabled = false
                btnIncUp.isEnabled = false
            }
        }

        val listSig = "${activeDayFilter}|${s.preset.id}|${s.workouts.joinToString(",") { "${it.id}:${it.name}:${it.day}:${it.totalDurationSec}:${it.isModifiedBuiltIn}" }}"
        if (lastRenderedListSignature != listSig) {
            lastRenderedListSignature = listSig
            renderPresetCards(s.workouts, s.preset.id)
        }
    }

    override fun onLogAppended(line: String) {
        val current = tvLogBox.text.toString()
        val lines = if (current.isEmpty()) mutableListOf() else current.split("\n").toMutableList()
        lines.add(line)
        while (lines.size > 120) lines.removeAt(0)
        tvLogBox.text = lines.joinToString("\n")
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#07090D"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(28))
        }
        scroll.addView(root)

        val headerCard = makeCard()
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "FTMS TREADMILL PACER"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "Bluetooth FTMS 0x1826 • Background Foreground Service"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
        })
        tvStatusPill = TextView(this).apply {
            text = "Disconnected"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillBg("#18202C", "#37475E")
            setTextColor(Color.parseColor("#94A3B8"))
        }
        topRow.addView(titleCol)
        topRow.addView(tvStatusPill)
        headerCard.addView(topRow)

        val bleRow1 = makeRow(topMargin = 10)
        btnConnect = makeSmallBtn("Connect FTMS", "#1D4ED8", "#3B82F6") {
            requestMissingPermissionsIfNeeded(startScanAfter = false)
        }
        btnScanAll = makeSmallBtn("Scan All BLE") {
            requestMissingPermissionsIfNeeded(startScanAfter = true)
        }
        bleRow1.addView(btnConnect, weightLp(1f, right = 4))
        bleRow1.addView(btnScanAll, weightLp(1f, left = 4))
        headerCard.addView(bleRow1)

        val bleRow2 = makeRow(topMargin = 8)
        btnDemo = makeSmallBtn("Demo: OFF") { service?.toggleDemoMode() }
        btnDisconnect = makeSmallBtn("Disconnect") { service?.disconnectBluetooth(manual = true) }
        btnSettings = makeSmallBtn("Settings") { openSettingsDialog() }
        btnBatterySettings = makeSmallBtn("Battery") { openAppSettings() }
        bleRow2.addView(btnDemo, weightLp(1f, right = 3))
        bleRow2.addView(btnDisconnect, weightLp(1f, left = 3, right = 3))
        bleRow2.addView(btnSettings, weightLp(0.9f, left = 3, right = 3))
        bleRow2.addView(btnBatterySettings, weightLp(0.9f, left = 3))
        headerCard.addView(bleRow2)

        val alertRow = makeRow(topMargin = 8)
        btnBeeps = makeSmallBtn("Beeps: ON") { service?.toggleBeeps() }
        btnVoice = makeSmallBtn("Voice: ON") { service?.toggleVoice() }
        btnVibrate = makeSmallBtn("Vibrate: ON") { service?.toggleVibrate() }
        btnNudge = makeSmallBtn("Nudge: OFF") { service?.toggleNudge() }
        alertRow.addView(btnBeeps, weightLp(1f, right = 3))
        alertRow.addView(btnVoice, weightLp(1f, left = 3, right = 3))
        alertRow.addView(btnVibrate, weightLp(1f, left = 3, right = 3))
        alertRow.addView(btnNudge, weightLp(1f, left = 3))
        headerCard.addView(alertRow)

        btnTestAlert = makeSmallBtn("TEST ALERT (Sound + Voice + Vibrate)", "#D97706", "#FDE047") {
            service?.runTestAlert()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(8)
            }
        }
        headerCard.addView(btnTestAlert)
        root.addView(headerCard)

        tvToast = TextView(this).apply {
            visibility = View.GONE
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            setOnClickListener { service?.clearToast() }
        }
        root.addView(tvToast)

        tvWarningBanner = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(16), dp(14), dp(16))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        root.addView(tvWarningBanner)

        val hudCard = makeCard(topMargin = 10, strokeColor = "#37475E")
        val hudTop = makeRow(0)
        tvWorkoutTitle = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvStepCounter = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        hudTop.addView(tvWorkoutTitle)
        hudTop.addView(tvStepCounter)
        hudCard.addView(hudTop)

        val phaseRow = makeRow(6)
        tvPhaseBadge = TextView(this).apply {
            setTextColor(Color.parseColor("#C7D2FE"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillBg("#1E293B", "#818CF8")
        }
        tvTotalLeft = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        phaseRow.addView(tvPhaseBadge)
        phaseRow.addView(tvTotalLeft)
        hudCard.addView(phaseRow)

        val mainMetrics = makeRow(10)
        val spdBox = makeMetricBox("LIVE SPEED", "#00E676")
        tvLiveSpeed = spdBox.second
        tvTargetSpeedSub = spdBox.third
        val timeBox = makeMetricBox("STEP LEFT", "#FFFFFF")
        tvStepLeft = timeBox.second
        tvInclineSub = timeBox.third
        mainMetrics.addView(spdBox.first, weightLp(1f, right = 5))
        mainMetrics.addView(timeBox.first, weightLp(1f, left = 5))
        hudCard.addView(mainMetrics)

        pbStep = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#00E676"))
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(10) }
        }
        pbTotal = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#818CF8"))
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply { topMargin = dp(6) }
        }
        hudCard.addView(pbStep)
        hudCard.addView(pbTotal)

        val subRow = makeRow(10)
        val mInc = makeSubMetric("INCLINE")
        val mDist = makeSubMetric("DISTANCE")
        val mElap = makeSubMetric("ELAPSED")
        val mAvg = makeSubMetric("AVG SPD")
        tvLiveIncline = mInc.second
        tvDistance = mDist.second
        tvElapsed = mElap.second
        tvAvgSpeed = mAvg.second
        subRow.addView(mInc.first, weightLp(1f, right = 3))
        subRow.addView(mDist.first, weightLp(1f, left = 3, right = 3))
        subRow.addView(mElap.first, weightLp(1f, left = 3, right = 3))
        subRow.addView(mAvg.first, weightLp(1f, left = 3))
        hudCard.addView(subRow)

        tvNextUp = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg("#0A0E14", "#232E3E", 10)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        hudCard.addView(tvNextUp)
        root.addView(hudCard)

        val primaryRow = makeRow(10)
        btnStartPause = Button(this).apply {
            text = "START WORKOUT"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#04130A"))
            backgroundTintList = null
            background = roundedBg("#00E676", "#00E676", 14)
            setOnClickListener {
                if (hasAllPermissions()) {
                    val svcIntent = Intent(this@MainActivity, TreadmillService::class.java)
                    ContextCompat.startForegroundService(this@MainActivity, svcIntent)
                }
                service?.startOrPauseWorkout()
            }
        }
        btnSkip = Button(this).apply {
            text = "SKIP STEP"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            backgroundTintList = null
            background = roundedBg("#18202C", "#37475E", 14)
            setOnClickListener { service?.skipStep() }
        }
        primaryRow.addView(btnStartPause, LinearLayout.LayoutParams(0, dp(64), 1.65f).apply { marginEnd = dp(6) })
        primaryRow.addView(btnSkip, LinearLayout.LayoutParams(0, dp(64), 1f).apply { marginStart = dp(6) })
        root.addView(primaryRow)

        val nudgeRow = makeRow(8)
        btnSpdDown = makeSmallBtn("-0.5 km/h") { service?.nudgeSpeed(-0.5) }
        btnSpdUp = makeSmallBtn("+0.5 km/h") { service?.nudgeSpeed(0.5) }
        btnIncDown = makeSmallBtn("-1.0% Inc") { service?.nudgeIncline(-1.0) }
        btnIncUp = makeSmallBtn("+1.0% Inc") { service?.nudgeIncline(1.0) }
        nudgeRow.addView(btnSpdDown, weightLp(1f, right = 3, heightDp = 50))
        nudgeRow.addView(btnSpdUp, weightLp(1f, left = 3, right = 3, heightDp = 50))
        nudgeRow.addView(btnIncDown, weightLp(1f, left = 3, right = 3, heightDp = 50))
        nudgeRow.addView(btnIncUp, weightLp(1f, left = 3, heightDp = 50))
        root.addView(nudgeRow)

        btnEstop = Button(this).apply {
            text = "EMERGENCY STOP"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            backgroundTintList = null
            background = roundedBg("#DC2626", "#FCA5A5", 14, strokeDp = 2)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(62)).apply {
                topMargin = dp(8)
            }
            setOnClickListener { service?.emergencyStop() }
        }
        root.addView(btnEstop)

        val planCard = makeCard(topMargin = 12)
        val planHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        planHeader.addView(TextView(this).apply {
            text = "WORKOUTS (TODAY: ${WorkoutCatalog.todayKey()})"
            setTextColor(Color.parseColor("#00E676"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        btnNewWorkout = makeSmallBtn("+ New Workout", "#092415", "#00E676") {
            openWorkoutEditorDialog(existing = null, isNewFromScratch = true)
        }
        btnEditSelected = makeSmallBtn("Edit Selected", "#1E293B", "#60A5FA") {
            val curPreset = service?.getSnapshot()?.preset
            if (curPreset != null) {
                openWorkoutEditorDialog(existing = curPreset, isNewFromScratch = false)
            }
        }
        planHeader.addView(btnNewWorkout, LinearLayout.LayoutParams(dp(112), dp(36)).apply { marginEnd = dp(6) })
        planHeader.addView(btnEditSelected, LinearLayout.LayoutParams(dp(104), dp(36)))
        planCard.addView(planHeader)

        val hScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        dayChipContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hScroll.addView(dayChipContainer)
        planCard.addView(hScroll)

        presetContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        planCard.addView(presetContainer)
        root.addView(planCard)

        renderDayChips()
        renderPresetCards(WorkoutCatalog.DEFAULT_PRESETS, WorkoutCatalog.DEFAULT_PRESETS.firstOrNull { it.day == WorkoutCatalog.todayKey() }?.id ?: "")

        val logCard = makeCard(topMargin = 12)
        val logHeader = makeRow(0)
        btnToggleLog = makeSmallBtn("Show BLE & System Log") {
            logVisible = !logVisible
            tvLogBox.visibility = if (logVisible) View.VISIBLE else View.GONE
            btnToggleLog.text = if (logVisible) "Hide BLE & System Log" else "Show BLE & System Log"
        }
        val btnClearLog = makeSmallBtn("Clear") {
            service?.clearLogs()
            tvLogBox.text = ""
        }
        logHeader.addView(btnToggleLog, weightLp(2f, right = 4))
        logHeader.addView(btnClearLog, weightLp(0.8f, left = 4))
        logCard.addView(logHeader)

        tvLogBox = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedBg("#05070A", "#232E3E", 8)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        logCard.addView(tvLogBox)
        root.addView(logCard)

        setContentView(scroll)
    }

    private fun renderDayChips() {
        dayChipContainer.removeAllViews()
        val today = WorkoutCatalog.todayKey()
        for (key in WorkoutCatalog.FILTER_KEYS) {
            val isActive = key == activeDayFilter
            val isToday = key == today
            val chip = Button(this).apply {
                text = if (isToday) "$key ★" else key
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    when {
                        isActive -> Color.WHITE
                        isToday -> Color.parseColor("#00E676")
                        else -> Color.parseColor("#94A3B8")
                    }
                )
                backgroundTintList = null
                background = roundedBg(
                    if (isActive) "#1D4ED8" else "#0A0E14",
                    if (isToday) "#00E676" else if (isActive) "#60A5FA" else "#232E3E",
                    8
                )
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    activeDayFilter = key
                    val workouts = service?.getSnapshot()?.workouts ?: WorkoutCatalog.DEFAULT_PRESETS
                    if (key != "ALL") {
                        val first = workouts.firstOrNull { it.day == key }
                        if (first != null) service?.selectPreset(first.id)
                    }
                    renderDayChips()
                    lastRenderedListSignature = ""
                    renderPresetCards(workouts, service?.getSnapshot()?.preset?.id ?: "")
                }
            }
            dayChipContainer.addView(chip)
        }
    }

    private fun renderPresetCards(all: List<WorkoutPreset>, selectedId: String) {
        presetContainer.removeAllViews()
        val today = WorkoutCatalog.todayKey()
        val list = if (activeDayFilter == "ALL") all else all.filter { it.day == activeDayFilter }
        for (p in list) {
            val isSelected = p.id == selectedId
            val isToday = p.day == today
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundedBg(
                    if (isSelected) "#092415" else "#18202C",
                    if (isSelected) "#00E676" else if (isToday) "#10B981" else "#37475E",
                    10,
                    strokeDp = if (isSelected) 2 else 1
                )
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener { service?.selectPreset(p.id) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val top = TextView(this).apply {
                val badges = buildString {
                    append("[${p.day}] ")
                    if (!p.isBuiltIn) append("★ SAVED  ")
                    else if (p.isModifiedBuiltIn) append("EDITED  ")
                    if (isToday) append("TODAY  ")
                    if (isSelected) append("• SELECTED")
                }
                text = badges
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isSelected || isToday || !p.isBuiltIn) Color.parseColor("#00E676") else Color.parseColor("#7DD3FC"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnCardEdit = makeSmallBtn("Edit", "#0F172A", "#475569") {
                openWorkoutEditorDialog(existing = p, isNewFromScratch = false)
            }
            val btnCardCopy = makeSmallBtn("Copy", "#0F172A", "#475569") {
                val copyPreset = p.copy(
                    id = "custom_${UUID.randomUUID().toString().take(8)}",
                    day = "CUSTOM",
                    name = "${p.name} (Copy)",
                    isBuiltIn = false,
                    isModifiedBuiltIn = false
                )
                openWorkoutEditorDialog(existing = copyPreset, isNewFromScratch = false)
            }
            topRow.addView(top)
            topRow.addView(btnCardEdit, LinearLayout.LayoutParams(dp(54), dp(30)).apply { marginEnd = dp(4) })
            topRow.addView(btnCardCopy, LinearLayout.LayoutParams(dp(56), dp(30)))

            val name = TextView(this).apply {
                text = p.name
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            val meta = TextView(this).apply {
                text = "${WorkoutCatalog.formatDurationShort(p.totalDurationSec)} • up to ${String.format(Locale.US, "%.1f", p.peakSpeed)} km/h • ${String.format(Locale.US, "%.1f", p.peakIncline)}% inc"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
            }
            val note = TextView(this).apply {
                text = p.note
                textSize = 11f
                setTextColor(Color.parseColor("#64748B"))
            }
            card.addView(topRow)
            card.addView(name)
            card.addView(meta)
            card.addView(note)
            presetContainer.addView(card)
        }
    }

    private fun styleToggle(btn: Button, label: String, enabled: Boolean, activeHex: String) {
        btn.text = "$label: ${if (enabled) "ON" else "OFF"}"
        btn.setTextColor(if (enabled) Color.parseColor(activeHex) else Color.parseColor("#FCA5A5"))
        btn.background = roundedBg(
            if (enabled) "#0A2218" else "#261215",
            if (enabled) activeHex else "#7F1D1D",
            10
        )
    }

    private fun makeCard(topMargin: Int = 0, strokeColor: String = "#232E3E"): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBg("#11161F", strokeColor, 14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                this.topMargin = dp(topMargin)
            }
        }
    }

    private fun makeRow(topMargin: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                this.topMargin = dp(topMargin)
            }
        }
    }

    private fun makeSmallBtn(label: String, bgHex: String = "#18202C", strokeHex: String = "#37475E", onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            backgroundTintList = null
            background = roundedBg(bgHex, strokeHex, 10)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { onClick() }
        }
    }

    private fun makeMetricBox(label: String, valueColorHex: String): Triple<LinearLayout, TextView, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            background = roundedBg("#07090D", "#232E3E", 14)
        }
        val tvLbl = TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
        }
        val tvVal = TextView(this).apply {
            text = "0.0"
            textSize = 42f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(valueColorHex))
            gravity = Gravity.CENTER
        }
        val tvSub = TextView(this).apply {
            text = ""
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
        }
        box.addView(tvLbl)
        box.addView(tvVal)
        box.addView(tvSub)
        return Triple(box, tvVal, tvSub)
    }

    private fun makeSubMetric(label: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = roundedBg("#18202C", "#232E3E", 10)
        }
        val tvLbl = TextView(this).apply {
            text = label
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        }
        val tvVal = TextView(this).apply {
            text = "0"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        box.addView(tvLbl)
        box.addView(tvVal)
        return Pair(box, tvVal)
    }

    private fun weightLp(weight: Float, left: Int = 0, right: Int = 0, heightDp: Int = 42): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, dp(heightDp), weight).apply {
            marginStart = dp(left)
            marginEnd = dp(right)
        }
    }

    private fun pillBg(bgHex: String, strokeHex: String): GradientDrawable =
        roundedBg(bgHex, strokeHex, 999)

    private fun roundedBg(bgHex: String, strokeHex: String, radiusDp: Int, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
