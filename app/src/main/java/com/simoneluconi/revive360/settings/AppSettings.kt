package com.simoneluconi.revive360.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Accent colors the user can pick; values are (day, night). */
enum class Accent(val day: Long, val night: Long) {
    BLUE(0xFF0B63CE, 0xFF5EA8FF),
    TEAL(0xFF00796B, 0xFF4DD0C1),
    GREEN(0xFF2E7D32, 0xFF7BD389),
    AMBER(0xFFB26A00, 0xFFFFB74D),
    RED(0xFFC62828, 0xFFFF7A7A),
    PURPLE(0xFF6A3FC8, 0xFFB79CFF),
    GRAPHITE(0xFF37474F, 0xFFB0BEC5),
}

/** The user's preferences, persisted, as StateFlows the UI follows. The paired camera lives in CameraStore. */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _theme = MutableStateFlow(enumOr(prefs.getString(THEME, null), ThemeMode.SYSTEM))
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()

    private val _accent = MutableStateFlow(enumOr(prefs.getString(ACCENT, null), Accent.BLUE))
    val accent: StateFlow<Accent> = _accent.asStateFlow()

    private val _haptics = MutableStateFlow(prefs.getBoolean(HAPTICS, true))
    val haptics: StateFlow<Boolean> = _haptics.asStateFlow()

    private val _devHost = MutableStateFlow(prefs.getString(DEV_HOST, null))
    /**
     * Debug builds only: "host:port" of a camera server reached over the phone's normal network
     * (the controller's simulator on a PC) instead of the camera's Wi-Fi. Null = the real camera.
     */
    val devHost: StateFlow<String?> = _devHost.asStateFlow()

    /** The Wi-Fi code the camera shows on its screen, kept so it is typed once. App-private, never logged. */
    var stockPassphrase: String?
        get() = prefs.getString(STOCK_PASSPHRASE, null)
        set(value) = prefs.edit { putString(STOCK_PASSPHRASE, value) }

    /** The Wi-Fi code for Street View (.OSC) mode, kept so it is typed once. App-private, never logged. */
    var oscPassphrase: String?
        get() = prefs.getString(OSC_PASSPHRASE, null) ?: stockPassphrase
        set(value) = prefs.edit { putString(OSC_PASSPHRASE, value) }

    /** The stock camera's network for [mode] (iOS or OSC), learned on the first connection, so later ones go straight to it. */
    fun stockSsid(mode: String): String? = prefs.getString("$STOCK_SSID$mode", null)
    fun stockBssid(mode: String): String? = prefs.getString("$STOCK_BSSID$mode", null)
    fun setStockNetwork(mode: String, ssid: String, bssid: String?) =
        prefs.edit { putString("$STOCK_SSID$mode", ssid); putString("$STOCK_BSSID$mode", bssid) }

    fun setTheme(mode: ThemeMode) {
        _theme.value = mode
        prefs.edit { putString(THEME, mode.name) }
    }

    fun setAccent(accent: Accent) {
        _accent.value = accent
        prefs.edit { putString(ACCENT, accent.name) }
    }

    fun setHaptics(on: Boolean) {
        _haptics.value = on
        prefs.edit { putBoolean(HAPTICS, on) }
    }

    fun setDevHost(host: String?) {
        val value = host?.trim()?.takeIf { it.isNotEmpty() }
        _devHost.value = value
        prefs.edit { putString(DEV_HOST, value) }
    }

    private companion object {
        const val THEME = "theme"
        const val ACCENT = "accent"
        const val HAPTICS = "haptics"
        const val DEV_HOST = "dev_host"
        const val STOCK_PASSPHRASE = "stock_passphrase"
        const val OSC_PASSPHRASE = "osc_passphrase"
        const val STOCK_SSID = "stock_ssid_"
        const val STOCK_BSSID = "stock_bssid_"

        inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
            enumValues<T>().firstOrNull { it.name == name } ?: default
    }
}
