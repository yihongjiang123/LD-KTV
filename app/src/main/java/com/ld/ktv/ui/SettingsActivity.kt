package com.ld.ktv.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.ld.ktv.BuildConfig
import com.ld.ktv.R
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.net.Async
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Prefs
import com.ld.ktv.util.Snack
import com.ld.ktv.util.Transitions

/**
 * 设置页：缓存（上限 / 清理 / 仅 WiFi）、账号 Cookie（扫码 / 网页填 / 校验 / 清除）、版本信息。
 * 所有反馈都用底部轻提示，不再出现系统居中大白胶囊。
 */
class SettingsActivity : BaseActivity() {

    private lateinit var tvCacheLimit: TextView
    private lateinit var tvCacheUsed: TextView
    private lateinit var tvWifiOnly: TextView
    private lateinit var tvVersion: TextView
    private lateinit var tvUpdateState: TextView
    private lateinit var tvUpdateRemind: TextView

    private val limitOptions = intArrayOf(500, 1024, 2048, 4096)

    private class AccountViews(
        val state: TextView,
        val qr: TextView,
        val web: TextView,
        val verify: TextView,
        val clear: TextView
    )

    private lateinit var kugou: AccountViews
    private lateinit var netease: AccountViews

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        tvCacheLimit = findViewById(R.id.tvCacheLimit)
        tvCacheUsed = findViewById(R.id.tvCacheUsed)
        tvWifiOnly = findViewById(R.id.tvWifiOnly)
        tvVersion = findViewById(R.id.tvVersion)
        tvUpdateState = findViewById(R.id.tvUpdateState)
        tvUpdateRemind = findViewById(R.id.tvUpdateRemind)

        findViewById<View>(R.id.rowCacheLimit).setOnClickListener { cycleCacheLimit() }
        findViewById<View>(R.id.rowClearCache).setOnClickListener { clearCache() }
        findViewById<View>(R.id.rowWifiOnly).setOnClickListener { toggleWifiOnly() }
        findViewById<View>(R.id.rowCheckUpdate).setOnClickListener { checkUpdate() }
        findViewById<View>(R.id.rowUpdateRemind).setOnClickListener { toggleUpdateRemind() }
        findViewById<View>(R.id.rowVersion).setOnClickListener {
            Snack.show(this, "LD KTV ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        }

        kugou = AccountViews(
            state = findViewById(R.id.tvKugouState),
            qr = findViewById(R.id.btnKugouQr),
            web = findViewById(R.id.btnKugouWeb),
            verify = findViewById(R.id.btnKugouVerify),
            clear = findViewById(R.id.btnKugouClear)
        )
        netease = AccountViews(
            state = findViewById(R.id.tvNeteaseState),
            qr = findViewById(R.id.btnNeteaseQr),
            web = findViewById(R.id.btnNeteaseWeb),
            verify = findViewById(R.id.btnNeteaseVerify),
            clear = findViewById(R.id.btnNeteaseClear)
        )
        bindAccount("kugou", kugou)
        bindAccount("netease", netease)

        // 酷狗走 Cookie/VIP 登录：显示「网页填 Cookie / 校验 / 清除」，隐藏不支持的二维码按钮
        kugou.qr.visibility = View.GONE
        listOf(kugou.web, kugou.verify, kugou.clear).forEach { it.visibility = View.VISIBLE }

        findViewById<View>(R.id.rowCacheLimit).requestFocus()
    }

    private fun bindAccount(id: String, views: AccountViews) {
        views.qr.setOnClickListener { openLogin(id, LoginActivity.MODE_QR) }
        views.web.setOnClickListener { openLogin(id, LoginActivity.MODE_LAN) }
        views.verify.setOnClickListener { verify(id, views) }
        views.clear.setOnClickListener { confirmClear(id, views) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        tvCacheLimit.text = formatMb(Prefs.cacheLimitMb())
        tvWifiOnly.text = if (Prefs.wifiOnlyCache()) "开启" else "关闭"
        tvVersion.text = "v${BuildConfig.VERSION_NAME}"
        tvUpdateRemind.text = if (Prefs.updateRemindOn()) "开启" else "关闭"
        tvUpdateState.text = "当前 v${BuildConfig.VERSION_NAME}"
        refreshCacheSize()
        refreshAccount("kugou", kugou)
        refreshAccount("netease", netease)
    }

    private fun refreshAccount(id: String, views: AccountViews) {
        val source = SourceManager.get(id)

        val logged = source.isLoggedIn()
        val name = source.nickname()
        views.state.text = when {
            !logged -> getString(R.string.not_login)
            name.isNullOrBlank() -> getString(R.string.login_ok)
            else -> "已登录 · $name"
        }
        views.state.setTextColor(getColor(if (logged) R.color.ice else R.color.text_secondary))
    }

    private fun refreshCacheSize() {
        Async.run({ CacheManager.totalSize() }) { result ->
            if (isFinishing) return@run
            tvCacheUsed.text = "已用 " + formatBytes(result.getOrDefault(0L))
        }
    }

    private fun checkUpdate() {
        com.ld.ktv.util.UpdateChecker.manualCheck(this)
    }

    private fun toggleUpdateRemind() {
        val next = !Prefs.updateRemindOn()
        Prefs.setUpdateRemindOn(next)
        tvUpdateRemind.text = if (next) "开启" else "关闭"
        Snack.show(this, if (next) "启动时将自动检查更新" else "已关闭启动更新提醒")
    }

    /** 500 MB / 1 GB / 2 GB / 4 GB 统一格式，不再出现 2000 MB 这种混用。 */
    private fun formatMb(mb: Int): String =
        if (mb >= 1024 && mb % 1024 == 0) "${mb / 1024} GB" else "$mb MB"

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return when {
            mb >= 1024 -> String.format("%.1f GB", mb / 1024.0)
            mb > 0 -> "$mb MB"
            bytes > 0 -> "<1 MB"
            else -> "0 MB"
        }
    }

    private fun cycleCacheLimit() {
        val current = Prefs.cacheLimitMb()
        val index = limitOptions.indexOfFirst { it == current }
        val next = limitOptions[if (index < 0) 0 else (index + 1) % limitOptions.size]
        Prefs.setCacheLimitMb(next)
        tvCacheLimit.text = formatMb(next)
        // 提示里带的就是刚刚生效的值，避免"已设为 500 MB"却显示 300 MB 的错位
        Snack.show(this, "缓存上限已设为 ${formatMb(next)}")
        Async.run({ CacheManager.trimToLimit() }) {
            if (!isFinishing) refreshCacheSize()
        }
    }

    private fun clearCache() {
        BottomSheets.confirm(
            this,
            "清理全部缓存？",
            "将删除已缓存的音源、歌词与封面（收藏和演唱记录不受影响）"
        ) {
            Async.run({ CacheManager.clearAll() }) { result ->
                if (isFinishing) return@run
                val freed = result.getOrDefault(0L)
                Snack.show(this, "已清理 ${formatBytes(freed)}")
                refreshCacheSize()
            }
        }
    }

    private fun toggleWifiOnly() {
        val next = !Prefs.wifiOnlyCache()
        Prefs.setWifiOnlyCache(next)
        tvWifiOnly.text = if (next) "开启" else "关闭"
        Snack.show(this, if (next) "仅在 WiFi 下缓存" else "允许在移动网络下缓存")
    }

    private fun openLogin(sourceId: String, mode: String) {
        startActivity(
            Intent(this, LoginActivity::class.java)
                .putExtra(LoginActivity.EXTRA_SOURCE, sourceId)
                .putExtra(LoginActivity.EXTRA_MODE, mode)
        )
        Transitions.apply(this)
    }

    private fun verify(id: String, views: AccountViews) {
        val source: MusicSource = SourceManager.get(id)
        val cookie = source.cookie()
        if (cookie.isNullOrBlank()) {
            Snack.show(this, "还没登录，先扫码或粘贴 Cookie")
            return
        }
        views.state.text = getString(R.string.verifying)
        Async.run({ source.saveCookieAndVerify(cookie) }) { result ->
            if (isFinishing) return@run
            val nickname = result.getOrNull()
            if (nickname != null) {
                views.state.text = if (nickname.isBlank()) "已登录" else "已登录 · $nickname"
                views.state.setTextColor(getColor(R.color.ice))
                Snack.show(this, "Cookie 有效，登录状态已确认")
            } else {
                val reason = result.exceptionOrNull()?.message ?: "Cookie 已失效"
                views.state.text = "Cookie 无效"
                views.state.setTextColor(getColor(R.color.text_secondary))
                Snack.show(this, reason)
            }
        }
    }

    private fun confirmClear(id: String, views: AccountViews) {
        val label = SourceManager.get(id).label
        BottomSheets.confirm(this, "退出 $label 登录？", "将清除本机保存的 Cookie，收藏与记录不受影响") {
            SourceManager.get(id).clearLogin()
            views.state.text = getString(R.string.not_login)
            views.state.setTextColor(getColor(R.color.text_secondary))
            Snack.show(this, "已清除 $label Cookie")
        }
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
