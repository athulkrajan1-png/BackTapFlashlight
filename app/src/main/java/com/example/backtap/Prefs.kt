package com.example.backtap

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val FILE = "backtap_prefs"
    const val KEY_ENABLED = "enabled"
    const val KEY_SENSITIVITY = "sensitivity"      // slider 0..100, higher = more sensitive
    const val KEY_ALLOW_LOCKED = "allow_locked"
    const val DEFAULT_SENSITIVITY = 75

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Slider 0..100 -> Z-axis spike threshold in m/s² (14.0 down to 2.0). */
    fun thresholdFor(progress: Int): Float = 14f - progress * 0.12f
}
