package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.SafetySettings
import com.example.domain.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.safetyDataStore: DataStore<Preferences> by preferencesDataStore(name = "drivevault_safety_prefs")

class SafetyPreferencesRepository(private val context: Context) {

    private object Keys {
        val WRITE_PROTECT_ON_MOUNT = booleanPreferencesKey("write_protect_on_mount")
        val VERIFY_SHA256 = booleanPreferencesKey("verify_sha256_after_write")
        val ATOMIC_TEMP_STAGING = booleanPreferencesKey("atomic_temp_staging")
        val KEEP_SCREEN_AWAKE = booleanPreferencesKey("keep_screen_awake")
        val BLOCK_SCREENSHOTS = booleanPreferencesKey("block_screenshots")
        val CONFLICT_POLICY = stringPreferencesKey("conflict_policy")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val COMPLETED_MAC_GUIDE_STEPS = stringSetPreferencesKey("completed_mac_guide_steps")
    }

    val settingsFlow: Flow<SafetySettings> = context.safetyDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { prefs ->
            SafetySettings(
                writeProtectOnMount = prefs[Keys.WRITE_PROTECT_ON_MOUNT] ?: true,
                verifySha256AfterWrite = prefs[Keys.VERIFY_SHA256] ?: true,
                atomicTempStaging = prefs[Keys.ATOMIC_TEMP_STAGING] ?: true,
                keepScreenAwakeDuringTransfer = prefs[Keys.KEEP_SCREEN_AWAKE] ?: true,
                blockScreenshots = prefs[Keys.BLOCK_SCREENSHOTS] ?: false,
                conflictPolicy = prefs[Keys.CONFLICT_POLICY]?.let { raw ->
                    runCatching { ConflictPolicy.valueOf(raw) }.getOrDefault(ConflictPolicy.AUTO_RENAME)
                } ?: ConflictPolicy.AUTO_RENAME,
                themeMode = prefs[Keys.THEME_MODE]?.let { raw ->
                    runCatching { ThemeMode.valueOf(raw) }.getOrDefault(ThemeMode.SYSTEM)
                } ?: ThemeMode.SYSTEM
            )
        }

    val completedMacGuideStepsFlow: Flow<Set<Int>> = context.safetyDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { prefs ->
            prefs[Keys.COMPLETED_MAC_GUIDE_STEPS]
                ?.mapNotNull { it.toIntOrNull() }
                ?.toSet()
                ?: emptySet()
        }

    suspend fun toggleMacGuideStep(stepNumber: Int) {
        context.safetyDataStore.edit { prefs ->
            val current = prefs[Keys.COMPLETED_MAC_GUIDE_STEPS] ?: emptySet()
            val key = stepNumber.toString()
            prefs[Keys.COMPLETED_MAC_GUIDE_STEPS] = if (key in current) current - key else current + key
        }
    }

    suspend fun setWriteProtectOnMount(enabled: Boolean) {
        context.safetyDataStore.edit { it[Keys.WRITE_PROTECT_ON_MOUNT] = enabled }
    }

    suspend fun setVerifySha256(enabled: Boolean) {
        context.safetyDataStore.edit { it[Keys.VERIFY_SHA256] = enabled }
    }

    suspend fun setAtomicTempStaging(enabled: Boolean) {
        context.safetyDataStore.edit { it[Keys.ATOMIC_TEMP_STAGING] = enabled }
    }

    suspend fun setKeepScreenAwake(enabled: Boolean) {
        context.safetyDataStore.edit { it[Keys.KEEP_SCREEN_AWAKE] = enabled }
    }

    suspend fun setBlockScreenshots(enabled: Boolean) {
        context.safetyDataStore.edit { it[Keys.BLOCK_SCREENSHOTS] = enabled }
    }

    suspend fun setConflictPolicy(policy: ConflictPolicy) {
        context.safetyDataStore.edit { it[Keys.CONFLICT_POLICY] = policy.name }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.safetyDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }
}
