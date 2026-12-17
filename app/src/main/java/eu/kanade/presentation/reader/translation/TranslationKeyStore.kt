package eu.kanade.presentation.reader.translation

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The user's own API keys for the generative translator, encrypted at rest with a key that lives in
 * the Android keystore and never leaves it. Values are never logged and never written to the debug
 * export.
 *
 * He can keep more than one: the app works through them in order, and a key that is refused is
 * skipped for the next one. One key behaves exactly as it always did.
 */
object TranslationKeyStore {
    private const val PREFS = "translation_engine"
    private const val PREF_KEYS = "api_keys"
    private const val PREF_ACTIVE = "api_key_active"

    /** The single-key pref every older build wrote, read once and moved into the list. */
    private const val PREF_LEGACY_KEY = "api_key"
    private const val ALIAS = "mihon_translation_api_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    fun hasKey(context: Context): Boolean = loadKeys(context).isNotEmpty()

    /** Every stored key, in the order he added them. */
    fun loadKeys(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(PREF_KEYS, null)
        if (stored != null) {
            val plain = runCatching { decrypt(stored) }.getOrNull()
            if (plain != null) {
                val keys = runCatching {
                    val array = JSONArray(plain)
                    (0 until array.length()).mapNotNull { index ->
                        array.optString(index).takeIf { it.isNotBlank() }
                    }
                }.getOrNull().orEmpty()
                if (keys.isNotEmpty()) return keys
            } else {
                TranslationTrace.add("المفاتيح المحفوظة مش بتتقرأ، اتمسحت")
                prefs.edit().remove(PREF_KEYS).apply()
            }
        }
        // A key saved by a build with one field is moved into the list, once.
        val legacy = prefs.getString(PREF_LEGACY_KEY, null)
        if (legacy != null) {
            val plain = runCatching { decrypt(legacy) }.getOrNull()
            if (!plain.isNullOrBlank()) {
                saveKeys(context, listOf(plain))
                prefs.edit().remove(PREF_LEGACY_KEY).apply()
                return listOf(plain)
            }
            prefs.edit().remove(PREF_LEGACY_KEY).apply()
        }
        return emptyList()
    }

    /** The key in use right now, which is the one every single-key path keeps using. */
    fun loadKey(context: Context): String? {
        val keys = loadKeys(context)
        if (keys.isEmpty()) return null
        return keys.getOrNull(activeIndex(context).coerceIn(0, keys.size - 1))
    }

    fun activeIndex(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getInt(PREF_ACTIVE, 0)
    }

    fun setActiveIndex(context: Context, index: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_ACTIVE, index.coerceAtLeast(0))
            .apply()
    }

    fun saveKeys(context: Context, keys: List<String>) {
        val clean = keys.map { it.trim() }.filter { it.isNotBlank() }
        if (clean.isEmpty()) {
            clearKey(context)
            return
        }
        val array = JSONArray()
        clean.forEach { array.put(it) }
        val encrypted = encrypt(array.toString())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEYS, encrypted)
            .apply()
    }

    /** Adds a key at the end. A key already stored is not stored twice. */
    fun addKey(context: Context, key: String): Int {
        val clean = key.trim()
        if (clean.isBlank()) return loadKeys(context).size
        val keys = loadKeys(context).toMutableList()
        if (keys.any { it == clean }) return keys.size
        keys += clean
        saveKeys(context, keys)
        return keys.size
    }

    fun removeKey(context: Context, index: Int) {
        val keys = loadKeys(context).toMutableList()
        if (index !in keys.indices) return
        keys.removeAt(index)
        saveKeys(context, keys)
        val active = activeIndex(context)
        if (active >= keys.size) setActiveIndex(context, (keys.size - 1).coerceAtLeast(0))
    }

    /** The single-key callers keep working: a new key replaces the only one. */
    fun saveKey(context: Context, key: String) {
        val existing = loadKeys(context)
        if (existing.isEmpty()) {
            saveKeys(context, listOf(key))
            setActiveIndex(context, 0)
        } else {
            addKey(context, key)
        }
    }

    fun clearKey(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_KEYS)
            .remove(PREF_LEGACY_KEY)
            .remove(PREF_ACTIVE)
            .apply()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = cipher.iv + encrypted
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val combined = Base64.decode(stored, Base64.NO_WRAP)
        val iv = combined.copyOfRange(0, 12)
        val payload = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(payload), Charsets.UTF_8)
    }
}
