package com.devicesync

import android.content.Context
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Optional end-to-end encryption for everything uploaded to GitHub.
 *
 * The repository stays private, but a private repo is one visibility toggle away
 * from being public, and the blob contents are plain `DS1` text. When a sync
 * passphrase is set, every uploaded blob is wrapped as
 * `DSENC1:<salt>:<iv+ciphertext+tag>` (AES-256-GCM) and every downloaded blob is
 * unwrapped before parsing. Without a passphrase the plugin behaves exactly as
 * before, so existing repositories migrate on the next push.
 *
 * The passphrase never leaves the device. Losing it means the uploaded data
 * cannot be read again, which is the point.
 */
object CloudCrypto {

    private const val MAGIC = "DSENC1:"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    internal const val KEY_PASSPHRASE = "sync_passphrase"
    internal const val KEY_SALT = "sync_salt"
    internal const val KEY_PASSPHRASE_NEXT = "sync_passphrase_next"
    internal const val KEY_SEAL_PENDING = "sync_seal_pending"

    /** Thrown when a blob is encrypted and this device has no usable passphrase. */
    class LockedException : IllegalStateException(
        "This repository is encrypted. Enter the sync passphrase on this device."
    )

    fun isEnabled(context: Context): Boolean = passphrase(context) != null

    /** True while the existing cloud repo still has to be rewritten in encrypted form. */
    fun isSealPending(context: Context): Boolean =
        isEnabled(context) && prefs(context).getBoolean(KEY_SEAL_PENDING, false)

    /** Called once every blob in the repo has been written in encrypted form. */
    fun markSealed(context: Context) {
        prefs(context).edit().remove(KEY_SEAL_PENDING).apply()
    }

    fun passphrase(context: Context): String? =
        prefs(context).getString(KEY_PASSPHRASE, null)?.takeIf { it.isNotBlank() }

    /** Target passphrase of a queued rotation, applied once the repo is re-wrapped. */
    fun pendingPassphrase(context: Context): String? =
        prefs(context).getString(KEY_PASSPHRASE_NEXT, null)?.takeIf { it.isNotBlank() }

    /** Key new blobs are written with: the rotation target when one is queued. */
    fun uploadPassphrase(context: Context): String? = pendingPassphrase(context) ?: passphrase(context)

    fun setPassphrase(context: Context, value: String) {
        val trimmed = value.trim()
        val store = prefs(context)
        val current = passphrase(context)
        val editor = store.edit()
        when {
            trimmed.isEmpty() -> {
                editor.remove(KEY_PASSPHRASE)
                editor.remove(KEY_PASSPHRASE_NEXT)
                editor.remove(KEY_SEAL_PENDING)
            }
            current == null -> {
                editor.putString(KEY_PASSPHRASE, trimmed)
                editor.putBoolean(KEY_SEAL_PENDING, true)
            }
            // Re-saving the active passphrase cancels a queued rotation.
            current == trimmed -> editor.remove(KEY_PASSPHRASE_NEXT)
            // Rotation: keep reading with the current key until the repo is re-wrapped.
            else -> {
                editor.putString(KEY_PASSPHRASE_NEXT, trimmed)
                editor.putBoolean(KEY_SEAL_PENDING, true)
            }
        }
        if (trimmed.isNotEmpty() && store.getString(KEY_SALT, null) == null) {
            editor.putString(KEY_SALT, Base64Codec.encode(randomBytes(SALT_BYTES)))
        }
        editor.apply()
    }

    /** Promotes a queued rotation target after the repo has been re-wrapped. */
    fun completeRotation(context: Context) {
        val next = pendingPassphrase(context) ?: return
        prefs(context).edit().putString(KEY_PASSPHRASE, next).remove(KEY_PASSPHRASE_NEXT).apply()
    }

    /** Wraps a plaintext blob when a passphrase is configured. */
    fun wrap(context: Context, plain: String): String {
        val pass = uploadPassphrase(context) ?: return plain
        return wrapWith(pass, ensureSalt(context), plain)
    }

    /**
     * Returns [text] untouched when it is not encrypted, the decrypted text when it is,
     * or throws [LockedException] when this device cannot read it. Callers must treat
     * the exception as fatal for the current sync so an encrypted repo is never
     * overwritten with plaintext by a device that lacks the key.
     */
    fun unwrap(context: Context, text: String): String {
        if (!text.startsWith(MAGIC)) return text
        val pass = passphrase(context) ?: throw LockedException()
        return unwrapWith(pass, text) ?: throw LockedException()
    }

    // ---------------------------------------------------------------- pure core

    internal fun wrapWith(passphrase: String, salt: ByteArray, plain: String): String {
        val iv = randomBytes(IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyFor(passphrase, salt), GCMParameterSpec(TAG_BITS, iv))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return MAGIC + Base64Codec.encode(salt) + ":" + Base64Codec.encode(iv + body)
    }

    internal fun unwrapWith(passphrase: String, text: String): String? {
        if (!text.startsWith(MAGIC)) return text
        val rest = text.removePrefix(MAGIC)
        val separator = rest.indexOf(':')
        if (separator <= 0 || separator >= rest.length - 1) return null
        val salt = runCatching { Base64Codec.decode(rest.substring(0, separator)) }.getOrNull() ?: return null
        val blob = runCatching { Base64Codec.decode(rest.substring(separator + 1)) }.getOrNull() ?: return null
        if (salt.isEmpty() || blob.size <= IV_BYTES) return null
        val iv = blob.copyOfRange(0, IV_BYTES)
        val body = blob.copyOfRange(IV_BYTES, blob.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyFor(passphrase, salt), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun prefs(context: Context) = GitHubAuth.prefs(context)

    private fun ensureSalt(context: Context): ByteArray {
        prefs(context).getString(KEY_SALT, null)?.let { stored ->
            runCatching { Base64Codec.decode(stored) }.getOrNull()?.takeIf { it.size == SALT_BYTES }?.let { return it }
        }
        val salt = randomBytes(SALT_BYTES)
        prefs(context).edit().putString(KEY_SALT, Base64Codec.encode(salt)).apply()
        return salt
    }

    private fun randomBytes(size: Int): ByteArray =
        ByteArray(size).also { SecureRandom().nextBytes(it) }

    private fun derive(passphrase: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val factory = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        } catch (_: Exception) {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        }
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    /** Small LRU so a multi-file sync derives the key once per salt, not once per blob. */
    private val keyCache = object : LinkedHashMap<String, SecretKey>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SecretKey>?): Boolean =
            size > 8
    }

    private fun keyFor(passphrase: String, salt: ByteArray): SecretKey = synchronized(keyCache) {
        val id = passphrase.hashCode().toString() + ":" + Base64Codec.encode(salt)
        keyCache[id] ?: derive(passphrase, salt).also { keyCache[id] = it }
    }
}
