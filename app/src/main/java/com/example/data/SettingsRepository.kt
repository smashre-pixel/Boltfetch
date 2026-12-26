package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "boltfetch_settings")

data class EngineSettings(
    val dualNetworkEnabled: Boolean = true,
    val defaultChunkCount: Int = 32,
    val maxConcurrentDownloads: Int = 3,
    val wifiOnlyMode: Boolean = false,
    val clipboardMonitor: Boolean = true,
    val autoStartDownloads: Boolean = true,
    val cellularWarnMb: Int = 500,
    val themeMode: ThemeMode = ThemeMode.DARK,
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DUAL_NETWORK = booleanPreferencesKey("dual_network_enabled")
        val DEFAULT_CHUNKS = intPreferencesKey("default_chunks")
        val MAX_CONCURRENT = intPreferencesKey("max_concurrent")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val CLIPBOARD_MONITOR = booleanPreferencesKey("clipboard_monitor")
        val AUTO_START = booleanPreferencesKey("auto_start")
        val CELLULAR_WARN_MB = intPreferencesKey("cellular_warn_mb")
        val THEME_MODE = stringPreferencesKey("theme_mode")
    }

    val settings: Flow<EngineSettings> = context.dataStore.data.map { prefs ->
        EngineSettings(
            dualNetworkEnabled = prefs[Keys.DUAL_NETWORK] ?: true,
            defaultChunkCount = (prefs[Keys.DEFAULT_CHUNKS] ?: 32).coerceIn(1, 32),
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT] ?: 3).coerceIn(1, 5),
            wifiOnlyMode = prefs[Keys.WIFI_ONLY] ?: false,
            clipboardMonitor = prefs[Keys.CLIPBOARD_MONITOR] ?: true,
            autoStartDownloads = prefs[Keys.AUTO_START] ?: true,
            cellularWarnMb = prefs[Keys.CELLULAR_WARN_MB] ?: 500,
            themeMode = runCatching {
                ThemeMode.valueOf(prefs[Keys.THEME_MODE] ?: ThemeMode.DARK.name)
            }.getOrDefault(ThemeMode.DARK),
        )
    }

    suspend fun setDualNetworkEnabled(enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.DUAL_NETWORK] = enabled
            if (enabled) it[Keys.WIFI_ONLY] = false
        }
    }

    suspend fun setDefaultChunkCount(count: Int) {
        context.dataStore.edit { it[Keys.DEFAULT_CHUNKS] = count.coerceIn(1, 32) }
    }

    suspend fun setMaxConcurrentDownloads(count: Int) {
        context.dataStore.edit { it[Keys.MAX_CONCURRENT] = count.coerceIn(1, 5) }
    }

    suspend fun setWifiOnlyMode(enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.WIFI_ONLY] = enabled
            if (enabled) it[Keys.DUAL_NETWORK] = false
        }
    }

    suspend fun setClipboardMonitor(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CLIPBOARD_MONITOR] = enabled }
    }

    suspend fun setCellularWarnMb(mb: Int) {
        context.dataStore.edit { it[Keys.CELLULAR_WARN_MB] = mb.coerceIn(50, 10000) }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }
}
