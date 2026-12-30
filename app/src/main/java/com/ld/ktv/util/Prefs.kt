package com.ld.ktv.util

import android.content.Context
import android.content.SharedPreferences

/**
 * 全局设置项。所有数据仅保存在本机（应用私有 SharedPreferences）。
 */
object Prefs {

    private const val FILE = "ld_ktv_prefs"

    const val KEY_SOURCE = "source_id"
    const val KEY_CACHE_LIMIT_MB = "cache_limit_mb"
    const val KEY_WIFI_ONLY = "wifi_only_cache"
    const val KEY_UPDATE_REMIND = "update_remind_on"
    const val KEY_UPDATE_URL = "update_url"
    private const val KEY_DISMISSED_VERSION = "update_dismissed_vc"
    private const val KEY_COOKIE_PREFIX = "cookie_"
    private const val KEY_USER_PREFIX = "user_"

    const val DEFAULT_SOURCE = "kugou"
    const val DEFAULT_CACHE_LIMIT_MB = 500

    /** 软件内更新检查地址（默认指向 gitee 发布仓库，用户可在设置页换成自己的直链）。 */
    const val DEFAULT_UPDATE_URL =
        "https://gitee.com/ld-ktv-release/update/raw/master/update.json"

    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        // 2.2.0 起升级为酷狗主源：旧版本默认存的 netease/fivesing 一次性迁移为 kugou，之后用户手动切换不再干预
        if (!sp.getBoolean("kugou_primary_migrated_220", false)) {
            sp.edit().putBoolean("kugou_primary_migrated_220", true).putString(KEY_SOURCE, DEFAULT_SOURCE).apply()
        }
    }

    fun currentSource(): String = sp.getString(KEY_SOURCE, DEFAULT_SOURCE) ?: DEFAULT_SOURCE

    fun setCurrentSource(id: String) {
        sp.edit().putString(KEY_SOURCE, id).apply()
    }

    fun cacheLimitMb(): Int = sp.getInt(KEY_CACHE_LIMIT_MB, DEFAULT_CACHE_LIMIT_MB)

    fun setCacheLimitMb(mb: Int) {
        sp.edit().putInt(KEY_CACHE_LIMIT_MB, mb.coerceIn(100, 8192)).apply()
    }

    fun wifiOnlyCache(): Boolean = sp.getBoolean(KEY_WIFI_ONLY, true)

    /** 更新提醒开关（默认开）：关掉后启动时不再静默弹更新窗。 */
    fun updateRemindOn(): Boolean = sp.getBoolean(KEY_UPDATE_REMIND, true)

    fun setUpdateRemindOn(value: Boolean) {
        sp.edit().putBoolean(KEY_UPDATE_REMIND, value).apply()
    }

    /** 更新版本 JSON 地址：默认占位 gitee 仓库，可在设置里改直链。 */
    fun updateUrl(): String =
        sp.getString(KEY_UPDATE_URL, DEFAULT_UPDATE_URL) ?: DEFAULT_UPDATE_URL

    fun setUpdateUrl(url: String) {
        sp.edit().putString(KEY_UPDATE_URL, url.trim()).apply()
    }

    /** 被“不再提示”跳过的版本号；新版本号出现后重新提醒。0 表示没有跳过任何版本。 */
    fun dismissedVersionCode(): Int = sp.getInt(KEY_DISMISSED_VERSION, 0)

    fun setDismissedVersionCode(vc: Int) {
        sp.edit().putInt(KEY_DISMISSED_VERSION, vc).apply()
    }

    fun setWifiOnlyCache(value: Boolean) {
        sp.edit().putBoolean(KEY_WIFI_ONLY, value).apply()
    }

    /** 读取原始（加密后的）Cookie 串，解密由 CookieVault 负责。 */
    fun rawCookie(sourceId: String): String? = sp.getString(KEY_COOKIE_PREFIX + sourceId, null)

    fun saveRawCookie(sourceId: String, encrypted: String?) {
        sp.edit().apply {
            if (encrypted.isNullOrEmpty()) remove(KEY_COOKIE_PREFIX + sourceId) else putString(KEY_COOKIE_PREFIX + sourceId, encrypted)
        }.apply()
    }

    fun nickname(sourceId: String): String? = sp.getString(KEY_USER_PREFIX + sourceId, null)

    fun setNickname(sourceId: String, name: String?) {
        sp.edit().apply {
            if (name.isNullOrEmpty()) remove(KEY_USER_PREFIX + sourceId) else putString(KEY_USER_PREFIX + sourceId, name)
        }.apply()
    }

    fun clearSourceLogin(sourceId: String) {
        sp.edit().remove(KEY_COOKIE_PREFIX + sourceId).remove(KEY_USER_PREFIX + sourceId).apply()
    }
}
