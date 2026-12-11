package com.sproxil.verifykit.internal

import android.content.Context
import android.content.SharedPreferences

/** What the SDK remembers about this installation between app launches. None of it is secret. */
internal interface DeviceStateStore {
    /** The ID the service gave this installation when it registered, or null. */
    var deviceId: String?

    /** Until this time (epoch milliseconds) the device is known to be unable to register. */
    var unsupportedUntilMillis: Long

    /** Milliseconds to add to the device clock to get the service's time. */
    var clockOffsetMillis: Long
}

/**
 * [DeviceStateStore] kept in the app's private preferences. [scope] keeps the state
 * of different environments (production, staging) apart.
 */
internal class PrefsDeviceStateStore(context: Context, private val scope: String) : DeviceStateStore {
    // Opened on first use, which is always on a background thread.
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences("com.sproxil.verifykit.device", Context.MODE_PRIVATE)
    }

    override var deviceId: String?
        get() = prefs.getString(key("deviceId"), null)
        set(value) = prefs.edit().putString(key("deviceId"), value).apply()

    override var unsupportedUntilMillis: Long
        get() = prefs.getLong(key("unsupportedUntil"), 0)
        set(value) = prefs.edit().putLong(key("unsupportedUntil"), value).apply()

    override var clockOffsetMillis: Long
        get() = prefs.getLong(key("clockOffset"), 0)
        set(value) = prefs.edit().putLong(key("clockOffset"), value).apply()

    private fun key(name: String) = "$scope.$name"
}
