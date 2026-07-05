package com.venom.grindmate.memory

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Provides an at-rest-encrypted [SharedPreferences] for sensitive data (the user profile,
 * learned memory facts, reminders).
 *
 * Robustness is the priority here: EncryptedSharedPreferences depends on the Android
 * Keystore, which can occasionally be unavailable or corrupted on some devices. Any failure
 * is caught and we fall back to the original plaintext store so the app KEEPS WORKING rather
 * than crashing — encryption is a hardening measure, not a feature the user can see break.
 *
 * The resolved instance is cached process-wide so repeated LockInMemory construction (the
 * service poll loop, the widget, the activity) doesn't re-initialise the keystore each time.
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"
    /** Original plaintext file — kept as the fallback target and the migration source. */
    private const val LEGACY_NAME = "venom_memory"
    /** New encrypted file. */
    private const val SECURE_NAME = "venom_memory_secure"

    @Volatile private var cached: SharedPreferences? = null

    /** Returns the encrypted prefs if available, otherwise the legacy plaintext prefs. */
    fun memoryPrefs(context: Context): SharedPreferences {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val app = context.applicationContext
            val legacy = app.getSharedPreferences(LEGACY_NAME, Context.MODE_PRIVATE)
            val resolved = try {
                val masterKey = MasterKey.Builder(app)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                val encrypted = EncryptedSharedPreferences.create(
                    app,
                    SECURE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                migrateIfNeeded(legacy, encrypted)
                encrypted
            } catch (t: Throwable) {
                // Keystore unavailable/corrupted — never crash, just use plaintext as before.
                Log.e(TAG, "Encrypted prefs unavailable; using plaintext fallback", t)
                legacy
            }
            cached = resolved
            return resolved
        }
    }

    /**
     * One-time copy of any existing plaintext entries into the encrypted store, then wipes the
     * plaintext copy so the sensitive data no longer sits in the clear. Runs only when the
     * encrypted store is still empty (i.e. first launch after this update) and there is legacy
     * data to move.
     */
    @Suppress("UNCHECKED_CAST")
    private fun migrateIfNeeded(legacy: SharedPreferences, encrypted: SharedPreferences) {
        try {
            if (encrypted.all.isNotEmpty()) return        // already migrated
            val old = legacy.all
            if (old.isEmpty()) return                     // nothing to migrate
            val editor = encrypted.edit()
            for ((key, value) in old) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Set<*> -> editor.putStringSet(key, value as Set<String>)
                }
            }
            editor.apply()
            // Remove the now-duplicated cleartext data.
            legacy.edit().clear().apply()
            Log.d(TAG, "Migrated ${old.size} entries from plaintext to encrypted prefs")
        } catch (t: Throwable) {
            // If migration fails for any reason, leave the legacy data intact and carry on.
            Log.e(TAG, "Prefs migration skipped", t)
        }
    }
}
