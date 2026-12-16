package com.eva.ai.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores API keys (Gemini primary + optional Groq backup) encrypted with an AES-256-GCM key
 * that lives in the Android Keystore (hardware-backed where available). The key material never
 * leaves the Keystore; only ciphertext is written to app-private storage. Nothing is logged.
 */
class SecureKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("eva_secure", Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun savePref(prefKey: String, rawValue: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(rawValue.trim().toByteArray(Charsets.UTF_8))
        val packed = b64(cipher.iv) + ":" + b64(ct)
        prefs.edit().putString(prefKey, packed).apply()
    }

    private fun loadPref(prefKey: String): String? {
        val packed = prefs.getString(prefKey, null) ?: return null
        return try {
            val (iv, ct) = packed.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null // corrupted or key invalidated: treat as "no key"
        }
    }

    // Gemini primary API key
    fun save(apiKey: String) = savePref(PREF, apiKey)
    fun load(): String? = loadPref(PREF)
    fun clear() = prefs.edit().remove(PREF).apply()
    fun hasKey(): Boolean = load() != null

    // Optional Groq free backup API key (auto-fallback on Gemini 503/429)
    fun saveGroq(apiKey: String) = savePref(PREF_GROQ, apiKey)
    fun loadGroq(): String? = loadPref(PREF_GROQ)
    fun clearGroq() = prefs.edit().remove(PREF_GROQ).apply()
    fun hasGroqKey(): Boolean = loadGroq() != null

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    private companion object {
        const val ALIAS = "eva_gemini_key_v1"
        const val PREF = "gemini_key_enc"
        const val PREF_GROQ = "groq_key_enc"
    }
}
