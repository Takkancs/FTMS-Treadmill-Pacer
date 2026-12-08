package com.ftms.treadmillpacer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sign

enum class WorkoutStatus { IDLE, RUNNING, PAUSED }
enum class WarningKind { NONE, SPEEDUP, INCLINE, SLOWDOWN }

data class ServiceSnapshot(
    val connected: Boolean,
    val reconnecting: Boolean,
    val reconnectAttempt: Int,
    val deviceName: String,
    val demoMode: Boolean,
    val status: WorkoutStatus,
    val workouts: List<WorkoutPreset>,
    val preset: WorkoutPreset,
    val settings: AppSettings,
    val segIndex: Int,
    val segElapsedSec: Double,
    val totalElapsedSec: Double,
    val liveSpeed: Double,
    val liveAvgSpeed: Double,
    val liveIncline: Double,
    val liveDistanceM: Double,
    val targetSpeed: Double,
    val targetIncline: Double,
    val manualSpeedOffset: Double,
    val manualInclineOffset: Double,
    val beepsEnabled: Boolean,
    val voiceEnabled: Boolean,
    val vibrateEnabled: Boolean,
    val nudgeEnabled: Boolean,
    val warningKind: WarningKind,
    val warningText: String,
    val toastMessage: String?,
    val toastIsError: Boolean
)

class TreadmillService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val ONGOING_CHANNEL_ID = "ftms_pacer_ongoing"
        private const val ALERT_CHANNEL_ID = "ftms_pacer_alerts"
        private const val ONGOING_NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002
        private const val BLE_OP_TIMEOUT_MS = 3000L
    }

    inner class LocalBinder : Binder() {
        fun getService(): TreadmillService = this@TreadmillService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var repo: WorkoutRepository

    interface Listener {
        fun onSnapshotChanged(snapshot: ServiceSnapshot)
        fun onLogAppended(line: String)
    }

    private var listener: Listener? = null

    private var gatt: BluetoothGatt? = null
    private var connectedDevice: BluetoothDevice? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null

    private var connected = false
    private var reconnecting = false
    private var reconnectAttempt = 0
    private var manualDisconnect = false
    private var demoMode = false

    private sealed class BleOp(val label: String, val postDelayMs: Long) {
        class WriteChar(val ch: BluetoothGattCharacteristic, val data: ByteArray, label: String, postDelayMs: Long = 120L) : BleOp(label, postDelayMs)
        class WriteDesc(val desc: BluetoothGattDescriptor, val data: ByteArray, label: String, postDelayMs: Long = 80L) : BleOp(label, postDelayMs)
    }

    private val bleQueue = ArrayDeque<BleOp>()
    private var currentBleOp: BleOp? = null
    private var lastSentSpeedCmd = 0.0
    private val bleTimeoutRunnable = Runnable {
        val op = currentBleOp
        if (op != null) {
            appendLog("ERR: BLE op timeout (${op.label}) — recovering queue")
            currentBleOp = null
            processNextBleOp()
        }
    }

    private var allWorkouts: List<WorkoutPreset> = emptyList()
    private lateinit var selectedPreset: WorkoutPreset
    private var appSettings: AppSettings = AppSettings()

    private var status = WorkoutStatus.IDLE
    private var segIndex = 0
    private var segElapsedSec = 0.0
    private var totalElapsedSec = 0.0
    private var stepEndRealtimeMs = 0L
    private var lastTickRealtimeMs = 0L
    private var manualSpeedOffset = 0.0
    private var manualInclineOffset = 0.0

    private var liveSpeed = 0.0
    private var liveAvgSpeed = 0.0
    private var liveIncline = 0.0
    private var liveDistanceM = 0.0
    private var targetSpeed = 6.0
    private var targetIncline = 0.0

    var beepsEnabled = true
    var voiceEnabled = true
    var vibrateEnabled = true
    var nudgeEnabled = false

    private var warningKind = WarningKind.NONE
    private var warningText = ""
    private var lastAnnouncedKey = ""
    private var nudgedForSegIndex = -1
    private var lastNotifUpdateMs = 0L
    private var isForegroundActive = false
    private var toastMessage: String? = null
    private var toastIsError = false

    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var toneGen: ToneGenerator? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (status != WorkoutStatus.RUNNING) return
            onWorkoutTick()
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repo = WorkoutRepository(this)
        appSettings = repo.getSettings()
        allWorkouts = repo.getAllWorkouts()
        val savedId = repo.getSelectedWorkoutId()
        selectedPreset = allWorkouts.firstOrNull { it.id == savedId }
            ?: allWorkouts.firstOrNull { it.day == WorkoutCatalog.todayKey() }
            ?: allWorkouts.first()
        targetSpeed = clampSpeed(selectedPreset.steps.first().speedKmh)
        targetIncline = clampIncline(selectedPreset.steps.first().inclinePct)

        createNotificationChannels()
        try {
            tts = TextToSpeech(this, this)
        } catch (e: Exception) {
            appendLog("SYS: TTS init skipped: ${e.message}")
        }
        try {
            toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 95)
        } catch (e: Exception) {
            appendLog("SYS: ToneGenerator unavailable: ${e.message}")
        }
        appendLog("SYS: Service ready. Selected [${selectedPreset.day}] ${selectedPreset.name}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForegroundNotification()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopWorkoutLoop()
        releaseWakeLock()
        disconnectBluetooth(manual = true)
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { toneGen?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInit(statusCode: Int) {
        if (statusCode == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            ttsReady = true
            appendLog("SYS: Native Voice TTS ready")
        }
    }

    fun setListener(l: Listener?) {
        listener = l
        emitSnapshot()
    }

    fun getLogs(): List<String> = logLines.toList()

    fun clearLogs() {
        logLines.clear()
    }

    fun clearToast() {
        toastMessage = null
        emitSnapshot()
    }

    fun getSnapshot(): ServiceSnapshot = ServiceSnapshot(
        connected = connected,
        reconnecting = reconnecting,
        reconnectAttempt = reconnectAttempt,
        deviceName = safeDeviceName(connectedDevice),
        demoMode = demoMode,
        status = status,
        workouts = allWorkouts,
        preset = selectedPreset,
        settings = appSettings,
        segIndex = segIndex,
        segElapsedSec = segElapsedSec,
        totalElapsedSec = totalElapsedSec,
        liveSpeed = liveSpeed,
        liveAvgSpeed = liveAvgSpeed,
        liveIncline = liveIncline,
        liveDistanceM = liveDistanceM,
        targetSpeed = targetSpeed,
        targetIncline = targetIncline,
        manualSpeedOffset = manualSpeedOffset,
        manualInclineOffset = manualInclineOffset,
        beepsEnabled = beepsEnabled,
        voiceEnabled = voiceEnabled,
        vibrateEnabled = vibrateEnabled,
        nudgeEnabled = nudgeEnabled,
        warningKind = warningKind,
        warningText = warningText,
        toastMessage = toastMessage,
        toastIsError = toastIsError
    )

    private fun emitSnapshot() {
        val snap = getSnapshot()
        mainHandler.post { listener?.onSnapshotChanged(snap) }
    }

    private fun showToast(msg: String, isError: Boolean = false) {
        toastMessage = msg
        toastIsError = isError
        emitSnapshot()
    }

    fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logLines) {
            logLines.addLast(line)
            while (logLines.size > 200) logLines.removeFirst()
        }
        mainHandler.post { listener?.onLogAppended(line) }
    }

    fun selectPreset(presetId: String) {
        if (status != WorkoutStatus.IDLE) {
            showToast("Stop current workout before switching presets.", false)
            return
        }
        val p = allWorkouts.firstOrNull { it.id == presetId } ?: return
        selectedPreset = p
        repo.setSelectedWorkoutId(p.id)
        segIndex = 0
        segElapsedSec = 0.0
        totalElapsedSec = 0.0
        manualSpeedOffset = 0.0
        manualInclineOffset = 0.0
        nudgedForSegIndex = -1
        targetSpeed = clampSpeed(p.steps.first().speedKmh)
        targetIncline = clampIncline(p.steps.first().inclinePct)
        appendLog("SYS: Selected [${p.day}] ${p.name}")
        emitSnapshot()
    }

    fun saveCustomOrEditedWorkout(preset: WorkoutPreset) {
        if (status != WorkoutStatus.IDLE) {
            showToast("Stop the active workout before saving edits.", true)
            return
        }
        repo.saveWorkout(preset)
        allWorkouts = repo.getAllWorkouts()
        val updated = allWorkouts.firstOrNull { it.id == preset.id } ?: allWorkouts.first()
        selectedPreset = updated
        repo.setSelectedWorkoutId(updated.id)
        segIndex = 0
        segElapsedSec = 0.0
        totalElapsedSec = 0.0
        manualSpeedOffset = 0.0
        manualInclineOffset = 0.0
        targetSpeed = clampSpeed(updated.steps.first().speedKmh)
        targetIncline = clampIncline(updated.steps.first().inclinePct)
        appendLog("SYS: Saved workout '${updated.name}' (${updated.steps.size} steps)")
        showToast("Saved '${updated.name}'", false)
    }

    fun deleteCustomWorkout(id: String) {
        if (status != WorkoutStatus.IDLE) {
            showToast("Stop the active workout first.", true)
            return
        }
        repo.deleteCustomWorkout(id)
        allWorkouts = repo.getAllWorkouts()
        if (selectedPreset.id == id) {
            selectedPreset = allWorkouts.first()
            repo.setSelectedWorkoutId(selectedPreset.id)
            targetSpeed = clampSpeed(selectedPreset.steps.first().speedKmh)
            targetIncline = clampIncline(selectedPreset.steps.first().inclinePct)
        }
        appendLog("SYS: Deleted custom workout ($id)")
        showToast("Workout deleted.", false)
    }

    fun resetBuiltInPreset(id: String) {
        if (status != WorkoutStatus.IDLE) {
            showToast("Stop the active workout first.", true)
            return
        }
        repo.resetBuiltInPreset(id)
        allWorkouts = repo.getAllWorkouts()
        if (selectedPreset.id == id) {
            selectedPreset = allWorkouts.firstOrNull { it.id == id } ?: allWorkouts.first()
            targetSpeed = clampSpeed(selectedPreset.steps.first().speedKmh)
            targetIncline = clampIncline(selectedPreset.steps.first().inclinePct)
        }
        appendLog("SYS: Reset built-in preset ($id)")
        showToast("Preset reset to default.", false)
    }

    fun updateSettings(newSettings: AppSettings) {
        appSettings = newSettings
        repo.saveSettings(newSettings)
        val cur = currentStep()
        if (cur != null && status == WorkoutStatus.IDLE) {
            targetSpeed = clampSpeed(cur.speedKmh)
            targetIncline = clampIncline(cur.inclinePct)
        }
        appendLog("SYS: Updated settings (maxSpd=${newSettings.maxSpeedCap}, maxInc=${newSettings.maxInclineCap}, lead=${newSettings.warnLeadSec}s, keepOffset=${newSettings.keepManualOffsetAcrossSteps})")
        showToast("Settings saved.", false)
    }

    fun toggleDemoMode() {
        if (connected) {
            showToast("Disconnect Bluetooth first to use Demo Mode.", false)
            return
        }
        demoMode = !demoMode
        if (!demoMode && status != WorkoutStatus.IDLE) {
            haltWorkoutLocal()
        }
        appendLog("SYS: Demo Mode ${if (demoMode) "ON" else "OFF"}")
        emitSnapshot()
    }

    fun toggleBeeps() { beepsEnabled = !beepsEnabled; emitSnapshot() }
    fun toggleVoice() {
        voiceEnabled = !voiceEnabled
        if (!voiceEnabled) try { tts?.stop() } catch (_: Exception) {}
        emitSnapshot()
    }
    fun toggleVibrate() {
        vibrateEnabled = !vibrateEnabled
        if (vibrateEnabled) vibrate(longArrayOf(0, 150))
        emitSnapshot()
    }
    fun toggleNudge() {
        nudgeEnabled = !nudgeEnabled
        if (nudgeEnabled) {
            showToast("Pre-Beep Nudge ON: +0.1 km/h FTMS ping 3s before jumps.", false)
        }
        emitSnapshot()
    }

    fun runTestAlert() {
        val lead = appSettings.warnLeadSec
        if (beepsEnabled) playDoubleBeep(isGo = true)
        if (vibrateEnabled) vibrate(longArrayOf(0, 400, 120, 400))
        if (voiceEnabled) speak("Speed increasing in $lead seconds", flush = true)
        sendAlertNotification("TEST ALERT: SPEED UP", "Speed increasing in $lead seconds!")
        warningKind = WarningKind.SPEEDUP
        warningText = "TEST ALERT: SPEED INCREASING IN ${lead}s"
        emitSnapshot()
        mainHandler.postDelayed({
            if (status != WorkoutStatus.RUNNING) {
                warningKind = WarningKind.NONE
                warningText = ""
                emitSnapshot()
            }
        }, 2200L)
        appendLog("SYS: Fired native TEST ALERT (Audio + Voice + Vibrate + Notification)")
    }

    fun startOrPauseWorkout() {
        when (status) {
            WorkoutStatus.IDLE -> {
                if (!connected && !demoMode) {
                    showToast("Connect to a treadmill first, or turn Demo: ON to test.", false)
                    return
                }
                ensureForegroundNotification()
                acquireWakeLock()
                toastMessage = null
                status = WorkoutStatus.RUNNING
                segIndex = 0
                segElapsedSec = 0.0
                totalElapsedSec = 0.0
                manualSpeedOffset = 0.0
                manualInclineOffset = 0.0
                liveDistanceM = 0.0
                liveAvgSpeed = 0.0
                lastAnnouncedKey = ""
                nudgedForSegIndex = -1
                warningKind = WarningKind.NONE
                warningText = ""

                val first = selectedPreset.steps.first()
                val initSpd = clampSpeed(first.speedKmh)
                val initInc = clampIncline(first.inclinePct)
                val now = SystemClock.elapsedRealtime()
                lastTickRealtimeMs = now
                stepEndRealtimeMs = now + first.durationSec * 1000L

                playDoubleBeep(isGo = false)
                vibrate(longArrayOf(0, 250))
                speak("Starting workout. ${first.name}, ${WorkoutCatalog.formatSpokenNumber(initSpd)} kilometers per hour.", true)

                sendStartupSequence(initSpd, initInc)
                updateOngoingNotification()
                startWorkoutLoop()
                emitSnapshot()
            }
            WorkoutStatus.RUNNING -> pauseWorkout(sendBle = true)
            WorkoutStatus.PAUSED -> {
                val cur = currentStep() ?: return
                ensureForegroundNotification()
                acquireWakeLock()
                status = WorkoutStatus.RUNNING
                val now = SystemClock.elapsedRealtime()
                lastTickRealtimeMs = now
                val remSec = max(0.2, cur.durationSec - segElapsedSec)
                stepEndRealtimeMs = now + (remSec * 1000.0).toLong()

                val spd = effectiveTargetSpeed(cur)
                val inc = effectiveTargetIncline(cur)
                speak("Resuming workout.", true)
                sendFtmsCommand(FtmsProtocol.buildStartResume(), "Resume", 400L)
                applyTargetSpeedAndIncline(spd, inc)
                updateOngoingNotification()
                startWorkoutLoop()
                emitSnapshot()
            }
        }
    }

    fun pauseWorkout(sendBle: Boolean) {
        if (status != WorkoutStatus.RUNNING) return
        status = WorkoutStatus.PAUSED
        stopWorkoutLoop()
        releaseWakeLock()
        warningKind = WarningKind.NONE
        warningText = ""
        if (sendBle && (connected || demoMode)) {
            sendFtmsCommand(FtmsProtocol.buildPause(), "Pause", 100L)
        }
        speak("Workout paused.", true)
        updateOngoingNotification()
        emitSnapshot()
    }

    fun skipStep() {
        if (status == WorkoutStatus.IDLE) return
        advanceSegment(wasManualSkip = true)
    }

    fun nudgeSpeed(delta: Double) {
        if (status != WorkoutStatus.RUNNING) return
        val cur = currentStep() ?: return
        val nextEff = clampSpeed(effectiveTargetSpeed(cur) + delta)
        manualSpeedOffset = round((nextEff - cur.speedKmh) * 10.0) / 10.0
        targetSpeed = nextEff
        lastSentSpeedCmd = nextEff
        appendLog("SYS: Manual Speed -> ${String.format(Locale.US, "%.1f", nextEff)} km/h (offset ${String.format(Locale.US, "%+.1f", manualSpeedOffset)})")
        playShortTone(if (delta > 0) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK)
        sendFtmsCommand(FtmsProtocol.buildSetTargetSpeed(nextEff), "Manual Speed ${String.format(Locale.US, "%.1f", nextEff)} km/h", 100L)
        emitSnapshot()
    }

    fun nudgeIncline(delta: Double) {
        if (status != WorkoutStatus.RUNNING) return
        val cur = currentStep() ?: return
        val nextEff = clampIncline(effectiveTargetIncline(cur) + delta)
        manualInclineOffset = round((nextEff - cur.inclinePct) * 10.0) / 10.0
        targetIncline = nextEff
        appendLog("SYS: Manual Incline -> ${String.format(Locale.US, "%.1f", nextEff)}% (offset ${String.format(Locale.US, "%+.1f", manualInclineOffset)})")
        playShortTone(if (delta > 0) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK)
        sendFtmsCommand(FtmsProtocol.buildSetTargetIncline(nextEff), "Manual Incline ${String.format(Locale.US, "%.1f", nextEff)}%", 100L)
        emitSnapshot()
    }

    fun emergencyStop() {
        vibrate(longArrayOf(0, 450, 100, 450))
        synchronized(bleQueue) { bleQueue.clear() }
        mainHandler.removeCallbacks(bleTimeoutRunnable)
        currentBleOp = null
        haltWorkoutLocal()
        playShortTone(ToneGenerator.TONE_CDMA_ABBR_ALERT)
        speak("Emergency stop.", true)
        if (connected || demoMode) {
            sendFtmsCommand(FtmsProtocol.buildStop(), "EMERGENCY STOP", 100L)
        }
        showToast("EMERGENCY STOP SENT — Treadmill halted.", isError = true)
    }

    private fun haltWorkoutLocal() {
        status = WorkoutStatus.IDLE
        stopWorkoutLoop()
        releaseWakeLock()
        warningKind = WarningKind.NONE
        warningText = ""
        segIndex = 0
        segElapsedSec = 0.0
        stepEndRealtimeMs = 0L
        manualSpeedOffset = 0.0
        manualInclineOffset = 0.0
        nudgedForSegIndex = -1
        targetSpeed = clampSpeed(selectedPreset.steps.first().speedKmh)
        targetIncline = clampIncline(selectedPreset.steps.first().inclinePct)
        if (demoMode) {
            liveSpeed = 0.0
            liveIncline = 0.0
        }
        stopForegroundIfIdle()
        emitSnapshot()
    }

    private fun startWorkoutLoop() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    private fun stopWorkoutLoop() {
        mainHandler.removeCallbacks(tickRunnable)
    }

    private fun onWorkoutTick() {
        if (status != WorkoutStatus.RUNNING) return
        val cur = currentStep()
        if (cur == null) {
            completeWorkout()
            return
        }

        val now = SystemClock.elapsedRealtime()
        val dt = ((now - lastTickRealtimeMs) / 1000.0).coerceIn(0.0, 2.0)
        lastTickRealtimeMs = now

        val remainingExact = (stepEndRealtimeMs - now) / 1000.0
        segElapsedSec = max(0.0, cur.durationSec - remainingExact)

        var priorSec = 0.0
        for (i in 0 until segIndex) priorSec += selectedPreset.steps[i].durationSec
        totalElapsedSec = priorSec + segElapsedSec

        if (demoMode && !connected) {
            val spdDiff = targetSpeed - liveSpeed
            val maxSpdStep = 1.6 * dt
            liveSpeed = if (abs(spdDiff) <= maxSpdStep) targetSpeed else liveSpeed + sign(spdDiff) * maxSpdStep

            val incDiff = targetIncline - liveIncline
            val maxIncStep = 1.0 * dt
            liveIncline = if (abs(incDiff) <= maxIncStep) targetIncline else liveIncline + sign(incDiff) * maxIncStep

            liveDistanceM += (liveSpeed / 3.6) * dt
            liveAvgSpeed = if (totalElapsedSec > 1.0) (liveDistanceM / totalElapsedSec) * 3.6 else liveSpeed
        }

        if (remainingExact <= 0.0) {
            advanceSegment(wasManualSkip = false)
            return
        }

        val remainingWhole = ceil(remainingExact).toInt()
        evaluatePreChangeWarning(cur, nextStep(), remainingWhole)

        if (now - lastNotifUpdateMs >= 1000L) {
            lastNotifUpdateMs = now
            updateOngoingNotification()
        }
        emitSnapshot()
    }

    private fun evaluatePreChangeWarning(cur: WorkoutStep, next: WorkoutStep?, remainingSec: Int) {
        val lead = appSettings.warnLeadSec
        if (next == null || remainingSec > lead || remainingSec <= 0) {
            if (warningKind != WarningKind.NONE) {
                warningKind = WarningKind.NONE
                warningText = ""
            }
            return
        }

        val curSpd = effectiveTargetSpeed(cur)
        val curInc = effectiveTargetIncline(cur)
        val nextSpd = nextStepTargetSpeed(next)
        val nextInc = nextStepTargetIncline(next)

        val isSpeedUp = nextSpd > curSpd + 0.05
        val isInclineUp = nextInc > curInc + 0.05
        val isSpeedDown = nextSpd < curSpd - 0.05
        val isInclineDown = nextInc < curInc - 0.05

        if (!isSpeedUp && !isInclineUp && !isSpeedDown && !isInclineDown) {
            warningKind = WarningKind.NONE
            warningText = ""
            return
        }

        val key = "${segIndex}_${remainingSec}"
        val isNewSecond = key != lastAnnouncedKey
        if (isNewSecond) lastAnnouncedKey = key

        if ((isSpeedUp || isInclineUp) && nudgeEnabled && remainingSec == 3 && nudgedForSegIndex != segIndex) {
            nudgedForSegIndex = segIndex
            val pingSpd = clampSpeed(curSpd + 0.1)
            appendLog("SYS: Pre-Beep Nudge ${String.format(Locale.US, "%.1f", pingSpd)} km/h (3s pre-jump)")
            sendFtmsCommand(FtmsProtocol.buildSetTargetSpeed(pingSpd), "Pre-Beep Nudge", 80L)
        }

        when {
            isSpeedUp -> {
                warningKind = WarningKind.SPEEDUP
                val incExtra = if (isInclineUp) " & ${String.format(Locale.US, "%.1f", nextInc)}% INC" else ""
                warningText = "SPEED INCREASING TO ${String.format(Locale.US, "%.1f", nextSpd)} KM/H$incExtra IN ${remainingSec}..."
                if (isNewSecond) {
                    if (remainingSec == lead) {
                        playDoubleBeep(isGo = false)
                        vibrate(longArrayOf(0, 450, 100, 450))
                        speak("Speed increasing to ${WorkoutCatalog.formatSpokenNumber(nextSpd)} in $lead seconds", true)
                        sendAlertNotification("SPEED UP IN ${lead}s", "Jumping to ${String.format(Locale.US, "%.1f", nextSpd)} km/h$incExtra")
                    } else if (remainingSec in 1..3) {
                        playShortTone(ToneGenerator.TONE_PROP_BEEP2)
                        vibrate(longArrayOf(0, 180))
                        speak(remainingSec.toString(), false)
                    } else {
                        playShortTone(ToneGenerator.TONE_PROP_BEEP)
                    }
                }
            }
            isInclineUp -> {
                warningKind = WarningKind.INCLINE
                warningText = "INCLINE INCREASING TO ${String.format(Locale.US, "%.1f", nextInc)}% IN ${remainingSec}..."
                if (isNewSecond) {
                    if (remainingSec == lead) {
                        playDoubleBeep(isGo = false)
                        vibrate(longArrayOf(0, 450, 100, 450))
                        speak("Incline increasing to ${WorkoutCatalog.formatSpokenNumber(nextInc)} percent in $lead seconds", true)
                        sendAlertNotification("INCLINE UP IN ${lead}s", "Raising incline to ${String.format(Locale.US, "%.1f", nextInc)}%")
                    } else if (remainingSec in 1..3) {
                        playShortTone(ToneGenerator.TONE_PROP_BEEP2)
                        vibrate(longArrayOf(0, 180))
                        speak(remainingSec.toString(), false)
                    } else {
                        playShortTone(ToneGenerator.TONE_PROP_BEEP)
                    }
                }
            }
            else -> {
                warningKind = WarningKind.SLOWDOWN
                warningText = if (isSpeedDown) {
                    "SLOWING DOWN TO ${String.format(Locale.US, "%.1f", nextSpd)} KM/H IN ${remainingSec}..."
                } else {
                    "LOWERING INCLINE TO ${String.format(Locale.US, "%.1f", nextInc)}% IN ${remainingSec}..."
                }
                if (isNewSecond) {
                    if (remainingSec == lead) {
                        if (isSpeedDown) {
                            speak("Slowing down to ${WorkoutCatalog.formatSpokenNumber(nextSpd)} in $lead seconds", true)
                        } else {
                            speak("Lowering incline to ${WorkoutCatalog.formatSpokenNumber(nextInc)} percent in $lead seconds", true)
                        }
                    }
                    if (remainingSec in 1..3) {
                        playShortTone(ToneGenerator.TONE_PROP_ACK)
                    }
                }
            }
        }
    }

    private fun advanceSegment(wasManualSkip: Boolean) {
        warningKind = WarningKind.NONE
        warningText = ""
        val prev = currentStep()
        val prevSpd = prev?.let { effectiveTargetSpeed(it) } ?: 0.0
        val prevInc = prev?.let { effectiveTargetIncline(it) } ?: 0.0

        segIndex += 1
        segElapsedSec = 0.0
        if (!appSettings.keepManualOffsetAcrossSteps) {
            manualSpeedOffset = 0.0
            manualInclineOffset = 0.0
        }
        lastAnnouncedKey = ""

        if (segIndex >= selectedPreset.steps.size) {
            completeWorkout()
            return
        }

        val next = selectedPreset.steps[segIndex]
        val nextSpd = effectiveTargetSpeed(next)
        val nextInc = effectiveTargetIncline(next)
        stepEndRealtimeMs = SystemClock.elapsedRealtime() + next.durationSec * 1000L

        val isFaster = nextSpd > prevSpd + 0.05
        val isSteeper = nextInc > prevInc + 0.05
        val isSlower = nextSpd < prevSpd - 0.05

        when {
            isFaster || isSteeper -> {
                playDoubleBeep(isGo = true)
                vibrate(longArrayOf(0, 600))
                if (isFaster) {
                    speak("Go! Speed ${WorkoutCatalog.formatSpokenNumber(nextSpd)}", true)
                    sendAlertNotification("GO: ${String.format(Locale.US, "%.1f", nextSpd)} km/h", "${next.name} @ ${String.format(Locale.US, "%.1f", nextInc)}%")
                } else {
                    speak("Incline ${WorkoutCatalog.formatSpokenNumber(nextInc)} percent", true)
                    sendAlertNotification("INCLINE: ${String.format(Locale.US, "%.1f", nextInc)}%", "${next.name} @ ${String.format(Locale.US, "%.1f", nextSpd)} km/h")
                }
            }
            isSlower -> {
                playShortTone(ToneGenerator.TONE_PROP_ACK)
                vibrate(longArrayOf(0, 220))
                speak("Slowing down to ${WorkoutCatalog.formatSpokenNumber(nextSpd)}", true)
                sendAlertNotification("Recovery: ${String.format(Locale.US, "%.1f", nextSpd)} km/h", "${next.name} @ ${String.format(Locale.US, "%.1f", nextInc)}%")
            }
            else -> {
                playShortTone(ToneGenerator.TONE_PROP_BEEP)
                vibrate(longArrayOf(0, 220))
                speak(next.name, true)
            }
        }

        appendLog("SYS: ${if (wasManualSkip) "Skipped -> " else ""}Step ${segIndex + 1}/${selectedPreset.steps.size}: ${next.name} (${nextSpd} km/h, ${nextInc}%)")
        applyTargetSpeedAndIncline(nextSpd, nextInc)
        updateOngoingNotification()
        emitSnapshot()
    }

    private fun completeWorkout() {
        stopWorkoutLoop()
        releaseWakeLock()
        warningKind = WarningKind.NONE
        warningText = ""
        status = WorkoutStatus.IDLE
        manualSpeedOffset = 0.0
        manualInclineOffset = 0.0
        playDoubleBeep(isGo = true)
        vibrate(longArrayOf(0, 400, 120, 400, 120, 600))
        speak("Workout complete. Stopping treadmill.", true)
        sendAlertNotification("Workout Complete!", "Stopping treadmill. Great job!")
        if (connected || demoMode) {
            sendFtmsCommand(FtmsProtocol.buildStop(), "Stop (Complete)", 100L)
        }
        segIndex = 0
        segElapsedSec = 0.0
        showToast("Workout complete! Treadmill stopped.", false)
        stopForegroundIfIdle()
        emitSnapshot()
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        if (!hasBluetoothConnectPermission()) {
            showToast("Missing Nearby Devices (Bluetooth) permission.", true)
            return
        }
        disconnectBluetooth(manual = true)
        manualDisconnect = false
        demoMode = false
        connectedDevice = device
        reconnecting = false
        reconnectAttempt = 0
        ensureForegroundNotification()
        appendLog("SYS: Connecting GATT to ${safeDeviceName(device)} (${device.address})...")
        gatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        emitSnapshot()
    }

    @SuppressLint("MissingPermission")
    fun disconnectBluetooth(manual: Boolean = true) {
        manualDisconnect = manual
        reconnecting = false
        synchronized(bleQueue) { bleQueue.clear() }
        mainHandler.removeCallbacks(bleTimeoutRunnable)
        currentBleOp = null
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
        controlChar = null
        dataChar = null
        statusChar = null
        connected = false
        if (manual) {
            connectedDevice = null
            stopForegroundIfIdle()
        }
        emitSnapshot()
    }

    private fun enqueueBle(op: BleOp) {
        synchronized(bleQueue) {
            bleQueue.addLast(op)
        }
        mainHandler.post { processNextBleOp() }
    }

    @SuppressLint("MissingPermission")
    private fun processNextBleOp() {
        if (currentBleOp != null) return
        val next = synchronized(bleQueue) {
            if (bleQueue.isEmpty()) null else bleQueue.removeFirst()
        } ?: return

        currentBleOp = next

        when (next) {
            is BleOp.WriteChar -> {
                val hex = FtmsProtocol.toHex(next.data)
                if (demoMode && !connected) {
                    appendLog("TX [DEMO] ${next.label}: $hex")
                    mainHandler.postDelayed({
                        currentBleOp = null
                        processNextBleOp()
                    }, max(40L, next.postDelayMs))
                    return
                }
                val g = gatt
                if (g == null || !connected) {
                    appendLog("ERR: Cannot send ${next.label} (disconnected)")
                    currentBleOp = null
                    processNextBleOp()
                    return
                }
                appendLog("TX ${next.label}: $hex")
                mainHandler.postDelayed(bleTimeoutRunnable, BLE_OP_TIMEOUT_MS)
                val ok = writeCharCompat(g, next.ch, next.data)
                if (!ok) {
                    mainHandler.removeCallbacks(bleTimeoutRunnable)
                    appendLog("ERR: writeCharacteristic returned false (${next.label})")
                    currentBleOp = null
                    mainHandler.postDelayed({ processNextBleOp() }, 120L)
                }
            }
            is BleOp.WriteDesc -> {
                val g = gatt
                if (g == null) {
                    currentBleOp = null
                    processNextBleOp()
                    return
                }
                appendLog("TX ${next.label}")
                mainHandler.postDelayed(bleTimeoutRunnable, BLE_OP_TIMEOUT_MS)
                val ok = writeDescCompat(g, next.desc, next.data)
                if (!ok) {
                    mainHandler.removeCallbacks(bleTimeoutRunnable)
                    appendLog("ERR: writeDescriptor returned false (${next.label})")
                    currentBleOp = null
                    mainHandler.postDelayed({ processNextBleOp() }, 100L)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeCharCompat(g: BluetoothGatt, ch: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = data
            g.writeCharacteristic(ch)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeDescCompat(g: BluetoothGatt, desc: BluetoothGattDescriptor, data: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(desc, data) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            desc.value = data
            g.writeDescriptor(desc)
        }
    }

    private fun sendFtmsCommand(bytes: ByteArray, label: String, postDelayMs: Long = 120L) {
        val ch = controlChar
        if (demoMode && !connected) {
            val dummy = BluetoothGattCharacteristic(FtmsProtocol.CONTROL_POINT_UUID, 0, 0)
            enqueueBle(BleOp.WriteChar(dummy, bytes, label, postDelayMs))
            return
        }
        if (ch == null) {
            appendLog("ERR: FTMS Control Point not ready ($label)")
            return
        }
        enqueueBle(BleOp.WriteChar(ch, bytes, label, postDelayMs))
    }

    private fun applyTargetSpeedAndIncline(kmh: Double, pct: Double) {
        val spd = clampSpeed(kmh)
        val inc = clampIncline(pct)
        targetSpeed = spd
        targetIncline = inc
        lastSentSpeedCmd = spd
        sendFtmsCommand(FtmsProtocol.buildSetTargetSpeed(spd), "Set Speed ${String.format(Locale.US, "%.1f", spd)} km/h", 150L)
        sendFtmsCommand(FtmsProtocol.buildSetTargetIncline(inc), "Set Incline ${String.format(Locale.US, "%.1f", inc)}%", 120L)
    }

    private fun sendStartupSequence(kmh: Double, pct: Double) {
        sendFtmsCommand(FtmsProtocol.buildRequestControl(), "Request Control", 250L)
        sendFtmsCommand(FtmsProtocol.buildStartResume(), "Start / Resume", 500L)
        applyTargetSpeedAndIncline(kmh, pct)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            mainHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    appendLog("RX: GATT Connected (status=$statusCode). Discovering services...")
                    reconnecting = false
                    reconnectAttempt = 0
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    appendLog("ERR: GATT Disconnected (status=$statusCode)")
                    mainHandler.removeCallbacks(bleTimeoutRunnable)
                    currentBleOp = null
                    synchronized(bleQueue) { bleQueue.clear() }
                    connected = false
                    controlChar = null
                    dataChar = null
                    statusChar = null
                    try { g.close() } catch (_: Exception) {}
                    if (gatt == g) gatt = null

                    if (!manualDisconnect && connectedDevice != null && status != WorkoutStatus.IDLE) {
                        attemptAutoReconnect()
                    } else {
                        if (status == WorkoutStatus.RUNNING) {
                            pauseWorkout(sendBle = false)
                            showToast("Treadmill disconnected — workout paused.", true)
                        }
                        emitSnapshot()
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            mainHandler.post {
                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    appendLog("ERR: Service discovery failed ($statusCode)")
                    showToast("FTMS service discovery failed.", true)
                    return@post
                }
                val ftms = g.getService(FtmsProtocol.FTMS_SERVICE_UUID)
                if (ftms == null) {
                    appendLog("ERR: FTMS Service 0x1826 not found on device!")
                    showToast("Selected device does not advertise FTMS (0x1826).", true)
                    disconnectBluetooth(manual = true)
                    return@post
                }

                val ctrl = ftms.getCharacteristic(FtmsProtocol.CONTROL_POINT_UUID)
                val data = ftms.getCharacteristic(FtmsProtocol.TREADMILL_DATA_UUID)
                val stat = ftms.getCharacteristic(FtmsProtocol.MACHINE_STATUS_UUID)

                if (ctrl == null || data == null) {
                    appendLog("ERR: Missing 0x2AD9 or 0x2ACD characteristic!")
                    showToast("Missing required FTMS characteristics.", true)
                    disconnectBluetooth(manual = true)
                    return@post
                }

                controlChar = ctrl
                dataChar = data
                statusChar = stat
                connected = true
                appendLog("RX: Discovered FTMS (0x1826). Enabling notifications...")

                enableNotifications(g, ctrl, "Enable 0x2AD9 Control Indications")
                enableNotifications(g, data, "Enable 0x2ACD Treadmill Data")
                if (stat != null) {
                    enableNotifications(g, stat, "Enable 0x2ADA Machine Status")
                }

                if (status == WorkoutStatus.RUNNING) {
                    sendFtmsCommand(FtmsProtocol.buildRequestControl(), "Re-Request Control", 200L)
                }

                showToast("Connected to ${safeDeviceName(connectedDevice)}", false)
                updateOngoingNotification()
                emitSnapshot()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            mainHandler.post {
                mainHandler.removeCallbacks(bleTimeoutRunnable)
                val op = currentBleOp
                appendLog("RX: Descriptor write (${op?.label ?: "?"}) status=$statusCode")
                val delay = op?.postDelayMs ?: 80L
                currentBleOp = null
                mainHandler.postDelayed({ processNextBleOp() }, delay)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
            mainHandler.post {
                mainHandler.removeCallbacks(bleTimeoutRunnable)
                val op = currentBleOp
                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    appendLog("ERR: Write failed (${op?.label ?: "?"}) status=$statusCode")
                }
                val delay = op?.postDelayMs ?: 120L
                currentBleOp = null
                mainHandler.postDelayed({ processNextBleOp() }, delay)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicUpdate(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val value = characteristic.value ?: return
                handleCharacteristicUpdate(characteristic.uuid, value)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic, label: String) {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(FtmsProtocol.CCCD_UUID) ?: return
        val isIndicate = (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        val value = if (isIndicate) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        enqueueBle(BleOp.WriteDesc(cccd, value, label, 100L))
    }

    private fun handleCharacteristicUpdate(uuid: java.util.UUID, bytes: ByteArray) {
        mainHandler.post {
            when (uuid) {
                FtmsProtocol.TREADMILL_DATA_UUID -> {
                    val t = FtmsProtocol.parseTreadmillData(bytes) ?: return@post
                    t.speedKmh?.let { liveSpeed = it }
                    t.avgSpeedKmh?.let { liveAvgSpeed = it }
                    t.distanceMeters?.let { liveDistanceM = it.toDouble() }
                    t.inclinePct?.let { liveIncline = it }
                    emitSnapshot()
                }
                FtmsProtocol.CONTROL_POINT_UUID -> {
                    if (bytes.size >= 3 && (bytes[0].toInt() and 0xFF) == 0x80) {
                        val reqOp = bytes[1].toInt() and 0xFF
                        val resCode = bytes[2].toInt() and 0xFF
                        val name = FtmsProtocol.RESULT_NAMES[resCode] ?: "0x${resCode.toString(16)}"
                        appendLog("RX 0x2AD9: ${FtmsProtocol.toHex(bytes)} (Op 0x${reqOp.toString(16)} -> $name)")
                        if (reqOp == 0x02 && resCode == 0x03 && lastSentSpeedCmd > WorkoutCatalog.CONSOLE_FALLBACK_MAX_SPEED) {
                            appendLog("SYS: Speed $lastSentSpeedCmd rejected (0x03) -> retrying at ${WorkoutCatalog.CONSOLE_FALLBACK_MAX_SPEED} km/h")
                            val fb = WorkoutCatalog.CONSOLE_FALLBACK_MAX_SPEED
                            targetSpeed = fb
                            lastSentSpeedCmd = fb
                            sendFtmsCommand(FtmsProtocol.buildSetTargetSpeed(fb), "Fallback Speed $fb km/h", 120L)
                        }
                    }
                }
                FtmsProtocol.MACHINE_STATUS_UUID -> {
                    if (bytes.isEmpty()) return@post
                    val code = bytes[0].toInt() and 0xFF
                    val name = FtmsProtocol.STATUS_NAMES[code] ?: "0x${code.toString(16)}"
                    appendLog("RX 0x2ADA Status: $name (${FtmsProtocol.toHex(bytes)})")
                    if (code == 0x03) {
                        showToast("Safety Key removed! Workout stopped.", true)
                        haltWorkoutLocal()
                    } else if (code == 0x02 && status == WorkoutStatus.RUNNING) {
                        pauseWorkout(sendBle = false)
                        showToast("Paused from treadmill console.", false)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun attemptAutoReconnect() {
        val dev = connectedDevice ?: return
        if (reconnectAttempt >= 5) {
            reconnecting = false
            if (status == WorkoutStatus.RUNNING) {
                pauseWorkout(sendBle = false)
                showToast("Treadmill reconnect failed — workout paused.", true)
            }
            emitSnapshot()
            return
        }
        reconnecting = true
        reconnectAttempt += 1
        appendLog("SYS: Auto-reconnect attempt $reconnectAttempt/5...")
        emitSnapshot()
        mainHandler.postDelayed({
            if (!manualDisconnect && !connected && hasBluetoothConnectPermission()) {
                gatt = dev.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
        }, 1500L)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ongoing = NotificationChannel(
            ONGOING_CHANNEL_ID,
            "Active Treadmill Workout",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps treadmill Bluetooth active while using other apps"
            setShowBadge(false)
        }
        val alerts = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Speed & Incline Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Pre-change warnings and step transitions"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 450, 120, 450)
        }
        nm.createNotificationChannel(ongoing)
        nm.createNotificationChannel(alerts)
    }

    private fun buildOngoingNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cur = currentStep()
        val title = when (status) {
            WorkoutStatus.RUNNING -> "${cur?.name ?: "Workout"} • ${String.format(Locale.US, "%.1f", liveSpeed)} km/h @ ${String.format(Locale.US, "%.1f", liveIncline)}%"
            WorkoutStatus.PAUSED -> "PAUSED • ${cur?.name ?: "Workout"}"
            WorkoutStatus.IDLE -> if (connected) "Connected: ${safeDeviceName(connectedDevice)}" else "FTMS Pacer Ready"
        }
        val rem = cur?.let { max(0.0, it.durationSec - segElapsedSec) } ?: 0.0
        val text = if (status != WorkoutStatus.IDLE && cur != null) {
            "Step ${segIndex + 1}/${selectedPreset.steps.size} • Left ${WorkoutCatalog.formatTime(rem)} • Target ${String.format(Locale.US, "%.1f", targetSpeed)} km/h @ ${String.format(Locale.US, "%.1f", targetIncline)}%"
        } else {
            "[${selectedPreset.day}] ${selectedPreset.name}"
        }

        return NotificationCompat.Builder(this, ONGOING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_treadmill)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun ensureForegroundNotification() {
        val notif = buildOngoingNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (hasBluetoothConnectPermission()) {
                    startForeground(ONGOING_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    isForegroundActive = true
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ONGOING_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                isForegroundActive = true
            } else {
                startForeground(ONGOING_NOTIF_ID, notif)
                isForegroundActive = true
            }
        } catch (e: SecurityException) {
            appendLog("ERR: Foreground service permission missing: ${e.message}")
        }
    }

    private fun updateOngoingNotification() {
        if (!isForegroundActive) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(ONGOING_NOTIF_ID, buildOngoingNotification())
    }

    private fun stopForegroundIfIdle() {
        if (status == WorkoutStatus.IDLE && !connected && isForegroundActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundActive = false
        } else {
            updateOngoingNotification()
        }
    }

    private fun sendAlertNotification(title: String, body: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_treadmill)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(ALERT_NOTIF_ID, notif)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FtmsTreadmillPacer::WorkoutWakeLock").apply {
            acquire(3 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun playShortTone(toneType: Int) {
        if (!beepsEnabled) return
        try { toneGen?.startTone(toneType, 160) } catch (_: Exception) {}
    }

    private fun playDoubleBeep(isGo: Boolean) {
        if (!beepsEnabled) return
        val t1 = if (isGo) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_BEEP
        val t2 = if (isGo) ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD else ToneGenerator.TONE_PROP_BEEP2
        try {
            toneGen?.startTone(t1, 150)
            mainHandler.postDelayed({
                try { toneGen?.startTone(t2, 240) } catch (_: Exception) {}
            }, 200L)
        } catch (_: Exception) {}
    }

    private fun speak(text: String, flush: Boolean) {
        if (!voiceEnabled || !ttsReady) return
        try {
            val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts?.speak(text, mode, null, "ftms_${System.currentTimeMillis()}")
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun vibrate(pattern: LongArray) {
        if (!vibrateEnabled) return
        try {
            val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vib?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    private fun currentStep(): WorkoutStep? = selectedPreset.steps.getOrNull(segIndex)
    private fun nextStep(): WorkoutStep? = selectedPreset.steps.getOrNull(segIndex + 1)
    private fun clampSpeed(kmh: Double): Double = round(kmh.coerceIn(WorkoutCatalog.HARD_MIN_SPEED, appSettings.maxSpeedCap) * 10.0) / 10.0
    private fun clampIncline(pct: Double): Double = round(pct.coerceIn(WorkoutCatalog.HARD_MIN_INCLINE, appSettings.maxInclineCap) * 10.0) / 10.0
    private fun effectiveTargetSpeed(step: WorkoutStep): Double = clampSpeed(step.speedKmh + manualSpeedOffset)
    private fun effectiveTargetIncline(step: WorkoutStep): Double = clampIncline(step.inclinePct + manualInclineOffset)
    private fun nextStepTargetSpeed(step: WorkoutStep): Double =
        if (appSettings.keepManualOffsetAcrossSteps) clampSpeed(step.speedKmh + manualSpeedOffset) else clampSpeed(step.speedKmh)
    private fun nextStepTargetIncline(step: WorkoutStep): Double =
        if (appSettings.keepManualOffsetAcrossSteps) clampIncline(step.inclinePct + manualInclineOffset) else clampIncline(step.inclinePct)

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(dev: BluetoothDevice?): String {
        if (dev == null) return "Disconnected"
        return try {
            dev.name?.takeIf { it.isNotBlank() } ?: dev.address
        } catch (_: SecurityException) {
            "FTMS Treadmill"
        }
    }
}
