package com.ld.ktv.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Cookie 本机加密存储：密钥由 AndroidKeyStore 托管（不可导出），
 * 使用 AES/GCM/NoPadding，随机 IV 与密文一起 Base64 保存。
 */
object CookieVault {

    private const val KEY_ALIAS = "ld_ktv_cookie_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(body, 0, out, iv.size, body.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String? = try {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        if (raw.size <= IV_LEN) null else {
            val iv = raw.copyOfRange(0, IV_LEN)
            val body = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        }
    } catch (t: Throwable) {
        null
    }

    private const val SOFT_PREFIX = "sw:"
    private const val SOFT_KEY_SLOT = "_vault_sw_aes_key"

    /** 部分电视盒/Robolectric 环境 AndroidKeyStore 不可用时的软件 AES/GCM 降级密钥。 */
    private fun softKey(): SecretKey {
        val existing = Prefs.rawCookie(SOFT_KEY_SLOT)
        if (!existing.isNullOrBlank()) {
            runCatching {
                val raw = Base64.decode(existing, Base64.NO_WRAP)
                return javax.crypto.spec.SecretKeySpec(raw, "AES")
            }
        }
        val gen = KeyGenerator.getInstance("AES")
        gen.init(256)
        val raw = gen.generateKey().encoded
        Prefs.saveRawCookie(SOFT_KEY_SLOT, Base64.encodeToString(raw, Base64.NO_WRAP))
        return javax.crypto.spec.SecretKeySpec(raw, "AES")
    }

    private fun softEncrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, softKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return SOFT_PREFIX + Base64.encodeToString(iv + body, Base64.NO_WRAP)
    }

    private fun softDecrypt(encoded: String): String? = try {
        val raw = Base64.decode(encoded.removePrefix(SOFT_PREFIX), Base64.NO_WRAP)
        if (raw.size <= IV_LEN) null else {
            val iv = raw.copyOfRange(0, IV_LEN)
            val body = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, softKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        }
    } catch (t: Throwable) {
        null
    }

    /** 保存 Cookie（明文进、密文存；Keystore 不可用时自动降级软件 AES/GCM）。 */
    fun save(sourceId: String, cookie: String?) {
        if (cookie.isNullOrBlank()) {
            Prefs.saveRawCookie(sourceId, null)
        } else {
            val trimmed = cookie.trim()
            val stored = runCatching { encrypt(trimmed) }.getOrElse { softEncrypt(trimmed) }
            Prefs.saveRawCookie(sourceId, stored)
        }
    }

    fun load(sourceId: String): String? = Prefs.rawCookie(sourceId)?.let {
        if (it.startsWith(SOFT_PREFIX)) softDecrypt(it) else decrypt(it)
    }

    fun clear(sourceId: String) {
        Prefs.saveRawCookie(sourceId, null)
    }

    fun has(sourceId: String): Boolean = !load(sourceId).isNullOrBlank()
}
