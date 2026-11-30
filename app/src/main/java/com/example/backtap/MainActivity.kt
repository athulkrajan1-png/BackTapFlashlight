package com.example.backtap

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var txtSens: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = Prefs.get(this)
        val swEnable = findViewById<Switch>(R.id.switchEnable)
        val swLocked = findViewById<Switch>(R.id.switchLocked)
        val seek = findViewById<SeekBar>(R.id.seekSens)
        val btnBattery = findViewById<Button>(R.id.btnBattery)
        txtSens = findViewById(R.id.txtSens)

        // Initial state (set before attaching listeners)
        swEnable.isChecked = prefs.getBoolean(Prefs.KEY_ENABLED, false)
        swLocked.isChecked = prefs.getBoolean(Prefs.KEY_ALLOW_LOCKED, true)
        seek.progress = prefs.getInt(Prefs.KEY_SENSITIVITY, Prefs.DEFAULT_SENSITIVITY)
        updateSensLabel(seek.progress)

        swEnable.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_ENABLED, checked).apply()
            if (checked) {
                requestNotificationPermissionIfNeeded()
                startForegroundService(Intent(this, TapService::class.java))
            } else {
                stopService(Intent(this, TapService::class.java))
            }
        }

        swLocked.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(Prefs.KEY_ALLOW_LOCKED, checked).apply()
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                updateSensLabel(progress)
                if (fromUser) prefs.edit().putInt(Prefs.KEY_SENSITIVITY, progress).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        btnBattery.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
    }

    private fun updateSensLabel(progress: Int) {
        txtSens.text = "Sensitivity (spike threshold %.1f m/s², lower = more sensitive)"
            .format(Prefs.thresholdFor(progress))
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
