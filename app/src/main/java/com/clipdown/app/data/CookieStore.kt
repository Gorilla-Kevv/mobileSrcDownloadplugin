package com.clipdown.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.clipdown.parser.model.Platform
import com.clipdown.parser.parsers.IgRiskGuard
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 平台登录态仓库。
 *
 * 需要登录才能拿到原画质资源的平台（Instagram / 小红书 / X / YouTube / Facebook 等），
 * 由用户在设置页粘贴 Cookie 或通过内置浏览器一键登录捕获，
 * 解析内核在请求时通过 cookieProvider 回调取用。
 *
 * 加密存储：使用 Android Keystore（AES-256-GCM，minSdk 26 原生支持，零额外依赖）
 * 对落盘 Cookie 加密，首次读取旧版本明文条目时自动无缝迁移为密文。
 */
object CookieStore {

    private const val TAG = "CookieStore"
    private const val PREF = "clipdown_cookies"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "clipdown_cookie_aes_key"
    private const val ENC_PREFIX = "enc:v1:"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    fun get(context: Context, platform: Platform): String? {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val stored = sp.getString(platform.id, null)?.takeIf { it.isNotBlank() } ?: return null

        val raw: String
        val needsMigration: Boolean
        if (stored.startsWith(ENC_PREFIX)) {
            val decrypted = decrypt(stored.removePrefix(ENC_PREFIX))
            if (decrypted.isNullOrBlank()) {
                Log.w(TAG, "解密 ${platform.id} Cookie 失败，已清理损坏凭据")
                remove(context, platform)
                return null
            }
            raw = decrypted
            needsMigration = false
        } else {
            raw = sanitize(stored)
            needsMigration = true
        }

        // 自动防御：清理历史留下的无核心鉴权会话令牌的非登录态伪 Cookie（如仅包含 mid/csrftoken），
        // 避免误判为已登录而发起私有请求撞风控
        if (!isValidSessionCookie(platform, raw)) {
            remove(context, platform)
            return null
        }

        // 旧明文凭据透明迁移为 Keystore 密文
        if (needsMigration) {
            put(context, platform, raw)
        }
        return raw
    }

    fun put(context: Context, platform: Platform, cookie: String) {
        val clean = sanitize(cookie)
        val valueToStore = encrypt(clean)?.let { ENC_PREFIX + it } ?: clean
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(platform.id, valueToStore)
            .apply()
        if (platform == Platform.INSTAGRAM) {
            IgRiskGuard.reset()
        }
    }

    fun remove(context: Context, platform: Platform) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .remove(platform.id)
            .apply()
        if (platform == Platform.INSTAGRAM) {
            IgRiskGuard.reset()
        }
    }

    fun has(context: Context, platform: Platform): Boolean = !get(context, platform).isNullOrBlank()

    /** 剥离 CR / LF / NUL 控制字符，防止注入非法 HTTP 头导致 OkHttp 抛异常 */
    fun sanitize(cookie: String): String =
        cookie.replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()

    /** 解析标准 Cookie 串为精确的 name -> value 映射（忽略空名或空值条目） */
    private fun parseCookiePairs(cookie: String): Map<String, String> {
        val clean = sanitize(cookie)
        if (clean.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (segment in clean.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                result[name] = value
            }
        }
        return result
    }

    /** 校验 Cookie 是否真正包含核心鉴权会话令牌（精确键名 + 非空值），杜绝游客 Cookie 充数 */
    fun isValidSessionCookie(platform: Platform, cookie: String): Boolean {
        val clean = sanitize(cookie)
        val pairs = parseCookiePairs(clean)
        if (pairs.isEmpty()) return false
        return when (platform) {
            Platform.INSTAGRAM -> !pairs["sessionid"].isNullOrBlank()
            Platform.XIAOHONGSHU -> !pairs["web_session"].isNullOrBlank()
            Platform.X -> !pairs["auth_token"].isNullOrBlank()
            Platform.YOUTUBE -> !pairs["LOGIN_INFO"].isNullOrBlank() ||
                !pairs["SAPISID"].isNullOrBlank() ||
                !pairs["__Secure-3PAPISID"].isNullOrBlank()
            Platform.FACEBOOK -> !pairs["c_user"].isNullOrBlank() && !pairs["xs"].isNullOrBlank()
            else -> clean.length >= 20
        }
    }

    /**
     * 提供"补充 Cookie"入口的平台。
     *
     * 注意与 [Platform.loginRequired] 解耦：小红书笔记解析已实测免登录可用，
     * 但其**主页解析仍强依赖 Cookie**，所以设置页的 Cookie 入口保留。
     * 覆盖四大焦点平台（Instagram、小红书、X、YouTube）及 Facebook。
     */
    fun platformsNeedingCookie(): List<Platform> =
        listOf(Platform.INSTAGRAM, Platform.XIAOHONGSHU, Platform.X, Platform.YOUTUBE, Platform.FACEBOOK)

    // ────────────────────────── Keystore AES-GCM ──────────────────────────

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey()
        }
    }.getOrNull()

    private fun encrypt(plaintext: String): String? = runCatching {
        val key = getOrCreateKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        Base64.encodeToString(combined, Base64.NO_WRAP)
    }.getOrNull()

    private fun decrypt(encoded: String): String? = runCatching {
        val key = getOrCreateKey() ?: return null
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size <= GCM_IV_BYTES) return null
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val ct = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()
}
