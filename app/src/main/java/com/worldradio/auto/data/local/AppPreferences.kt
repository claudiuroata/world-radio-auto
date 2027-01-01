package com.worldradio.auto.data.local

import android.content.Context

object AppPreferences {
    private const val PREFS_NAME = "world_radio_prefs"
    private const val KEY_AUTO_PLAY_AA = "auto_play_on_android_auto"

    fun isAutoPlayOnAndroidAutoEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_PLAY_AA, true)
    }

    fun setAutoPlayOnAndroidAutoEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_PLAY_AA, enabled)
            .apply()
    }
}
