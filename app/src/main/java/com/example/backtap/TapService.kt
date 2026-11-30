package com.example.backtap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.math.abs

class TapService : Service(), SensorEventListener,
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        private const val CHANNEL_ID = "backtap"
        private const val NOTIF_ID = 1
        private const val SAMPLING_US = 20_000        // 20 ms = 50 Hz
        private const val HP_ALPHA = 0.8f             // high-pass coefficient at 50 Hz
        private const val MIN_GAP_MS = 120L
        private const val MAX_GAP_MS = 450L
        private const val COOLDOWN_MS = 1000L
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var sm: SensorManager
    private lateinit var cm: CameraManager
    private lateinit var pm: PowerManager

    private var accel: Sensor? = null
    private var proximity: Sensor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var torchId: String? = null
    private var torchOn = false

    private var sensing = false
    private var screenReceiverRegistered = false

    // Detection state
    private var threshold = 5f
    private var gravityZ = 0f
    private var primed = false
    private var near = false
    private var firstSpikeMs = 0L
    private var cooldownUntilMs = 0L

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torchId) torchOn = enabled
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) startSensing() else stopSensing()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs.get(this)
        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        pm = getSystemService(POWER_SERVICE) as PowerManager
        accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        proximity = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Back-tap listener", NotificationManager.IMPORTANCE_MIN)
        )

        try {
            torchId = cm.cameraIdList.firstOrNull { id ->
                val c = cm.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            cm.registerTorchCallback(torchCallback, null)
        } catch (e: CameraAccessException) {
            torchId = null
        }

        updateThreshold()
        prefs.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (!prefs.getBoolean(Prefs.KEY_ENABLED, false) || accel == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        applyLockedPolicy()
        return START_STICKY
    }

    override fun onDestroy() {
        stopSensing()
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        releaseWakeLock()
        try { cm.unregisterTorchCallback(torchCallback) } catch (_: Exception) {}
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- Settings handling ----

    override fun onSharedPreferenceChanged(sp: SharedPreferences, key: String?) {
        when (key) {
            Prefs.KEY_SENSITIVITY -> updateThreshold()
            Prefs.KEY_ALLOW_LOCKED -> applyLockedPolicy()
        }
    }

    private fun updateThreshold() {
        threshold = Prefs.thresholdFor(
            prefs.getInt(Prefs.KEY_SENSITIVITY, Prefs.DEFAULT_SENSITIVITY)
        )
    }

    /** Wake lock is held ONLY when "allow when locked" is on. Otherwise sensing pauses with the screen. */
    private fun applyLockedPolicy() {
        if (prefs.getBoolean(Prefs.KEY_ALLOW_LOCKED, true)) {
            if (screenReceiverRegistered) {
                unregisterReceiver(screenReceiver)
                screenReceiverRegistered = false
            }
            acquireWakeLock()
            startSensing()
        } else {
            releaseWakeLock()
            if (!screenReceiverRegistered) {
                val f = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                registerReceiver(screenReceiver, f)
                screenReceiverRegistered = true
            }
            if (pm.isInteractive) startSensing() else stopSensing()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "backtap:service").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ---- Sensors ----

    private fun startSensing() {
        if (sensing) return
        primed = false
        firstSpikeMs = 0L
        accel?.let { sm.registerListener(this, it, SAMPLING_US) }
        proximity?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        sensing = true
    }

    private fun stopSensing() {
        if (!sensing) return
        sm.unregisterListener(this)
        sensing = false
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_PROXIMITY) {
            near = e.values[0] < minOf(e.sensor.maximumRange, 5f)
            return
        }

        // High-pass filter on Z: subtract the slow-moving (gravity/posture) component
        val z = e.values[2]
        if (!primed) {
            gravityZ = z
            primed = true
            return
        }
        gravityZ = HP_ALPHA * gravityZ + (1f - HP_ALPHA) * z
        val hp = z - gravityZ
        if (abs(hp) < threshold) return

        val now = e.timestamp / 1_000_000L
        if (near || now < cooldownUntilMs) {
            firstSpikeMs = 0L
            return
        }

        // First spike, or previous one too old -> start a new sequence
        if (firstSpikeMs == 0L || now - firstSpikeMs > MAX_GAP_MS) {
            firstSpikeMs = now
            return
        }
        // Still within ringing of the first impact -> ignore
        if (now - firstSpikeMs < MIN_GAP_MS) return

        // Second spike 120..450 ms after the first -> double tap
        firstSpikeMs = 0L
        cooldownUntilMs = now + COOLDOWN_MS
        toggleTorch()
    }

    private fun toggleTorch() {
        val id = torchId ?: return
        try {
            cm.setTorchMode(id, !torchOn)
        } catch (_: CameraAccessException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---- Foreground notification ----

    private fun startForegroundCompat() {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Back-tap torch active")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }
}
