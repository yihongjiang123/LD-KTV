package com.ld.ktv.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.ld.ktv.R
import com.ld.ktv.net.Async
import com.ld.ktv.net.LanCookieServer
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Qr
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/**
 * 登录页：两种官方路径并行提供
 *  1) 官方二维码扫码登录（按各音源网页版扫码协议实现）
 *  2) 局域网网页填写 Cookie（电视显示地址/二维码，手机在同一 WiFi 下打开填写，填完即关）
 * 不做任何自动回落：扫码失败就如实提示失败。
 */
class LoginActivity : BaseActivity() {

    companion object {
        const val EXTRA_SOURCE = "source_id"
        const val EXTRA_MODE = "login_mode"
        const val MODE_QR = "qr"
        const val MODE_LAN = "lan"
        private const val POLL_INTERVAL = 2_000L
        private const val MAX_POLLS = 90
    }

    private lateinit var sourceId: String
    private lateinit var ivQr: ImageView
    private lateinit var qrBox: android.widget.FrameLayout
    private lateinit var tvQrPlaceholder: TextView
    private lateinit var tvQrStatus: TextView
    private lateinit var ivLanQr: ImageView
    private lateinit var lanQrBox: android.widget.FrameLayout
    private lateinit var tvLanPlaceholder: TextView
    private lateinit var tvLanUrl: TextView
    private lateinit var tvLanStatus: TextView
    private lateinit var btnLogout: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var handle: QrHandle? = null
    private var polls = 0
    private var polling = false
    @Volatile private var loginSucceeded = false
    private var server: LanCookieServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)
        sourceId = intent.getStringExtra(EXTRA_SOURCE) ?: "netease"
        val source = SourceManager.get(sourceId)

        findViewById<TextView>(R.id.tvTitle).text = "${source.label} 登录"
        ivQr = findViewById(R.id.ivQr)
        qrBox = findViewById(R.id.qrBox)
        tvQrPlaceholder = findViewById(R.id.tvQrPlaceholder)
        tvQrStatus = findViewById(R.id.tvQrStatus)
        ivLanQr = findViewById(R.id.ivLanQr)
        lanQrBox = findViewById(R.id.lanQrBox)
        tvLanPlaceholder = findViewById(R.id.tvLanPlaceholder)
        tvLanUrl = findViewById(R.id.tvLanUrl)
        tvLanStatus = findViewById(R.id.tvLanStatus)
        btnLogout = findViewById(R.id.btnLogout)

        findViewById<View>(R.id.btnQrRefresh).setOnClickListener { startQr() }
        findViewById<View>(R.id.btnLanRestart).setOnClickListener { startLanServer() }
        btnLogout.setOnClickListener { logout() }

        updateLoginState()
        val mode = intent.getStringExtra(EXTRA_MODE) ?: ""
        if (mode == MODE_LAN) {
            // 本次只启动局域网填写服务：左栏占位明确写成可手动切换扫码，不再残留「正在获取二维码…」假加载
            tvQrPlaceholder.text = "也可点下方按钮\n改用 ${source.label} App 扫码登录"
            tvQrStatus.text = "本次用网页填 Cookie（也可点下方改用扫码）"
            findViewById<TextView>(R.id.btnQrRefresh).text = "改用 App 扫码登录"
        } else {
            startQr()
        }
        if (mode == MODE_QR) {
            tvLanUrl.text = "—"
            tvLanStatus.text = "本次选择扫码登录，如扫码不可用可返回设置改用网页填写"
        } else {
            startLanServer()
        }
    }

    private fun updateLoginState() {
        val source = SourceManager.get(sourceId)
        if (source.isLoggedIn()) {
            tvQrStatus.text = "已登录：${source.nickname() ?: "已保存 Cookie"}"
            btnLogout.visibility = View.VISIBLE
        } else {
            btnLogout.visibility = View.GONE
        }
    }

    // ---------------- 官方扫码 ----------------

    private fun startQr() {
        stopPolling()
        findViewById<TextView>(R.id.btnQrRefresh).text = "刷新二维码"
        tvQrStatus.text = "正在获取二维码…"
        ivQr.visibility = View.GONE
        tvQrPlaceholder.visibility = View.VISIBLE
        tvQrPlaceholder.text = "正在获取二维码…"
        Async.run({ SourceManager.get(sourceId).qrCreate() }) { result ->
            if (isFinishing) return@run
            result.onSuccess { h ->
                handle = h
                val size = (qrBox.width.takeIf { it > 0 }
                    ?: (150 * resources.displayMetrics.density).toInt())
                runCatching { Qr.bitmap(h.payload, size) }
                    .onSuccess { bmp ->
                        ivQr.setImageBitmap(bmp)
                        ivQr.visibility = View.VISIBLE
                        tvQrPlaceholder.visibility = View.GONE
                    }
                    .onFailure {
                        ivQr.visibility = View.GONE
                        tvQrPlaceholder.visibility = View.VISIBLE
                        tvQrPlaceholder.text = "二维码绘制失败\n可点下方「刷新二维码」重试"
                    }
                tvQrStatus.text = "请用${SourceManager.get(sourceId).label} App 扫码登录"
                polls = 0
                polling = true
                handler.postDelayed(pollRunnable, POLL_INTERVAL)
            }.onFailure { t ->
                handle = null
                val reason = t.message ?: "接口异常"
                tvQrStatus.text = "二维码获取失败：$reason，可点“刷新二维码”重试"
                ivQr.visibility = View.GONE
                tvQrPlaceholder.visibility = View.VISIBLE
                tvQrPlaceholder.text = "二维码获取失败\n$reason"
            }
        }
    }

    private val pollRunnable: Runnable = Runnable { pollOnce() }

    private fun pollOnce() {
        run {
            val h = handle ?: return
            if (!polling) return
            if (polls++ > MAX_POLLS) {
                polling = false
                tvQrStatus.text = "二维码已超时，请刷新后重试"
                return
            }
            Async.run({ SourceManager.get(sourceId).qrPoll(h) }) { result ->
                if (isFinishing || !polling) return@run
                val poll = result.getOrNull()
                when (poll?.state) {
                    QrState.CONFIRMED -> {
                        polling = false
                        tvQrStatus.text = "登录成功：${poll.nickname ?: ""}"
                        updateLoginState()
                        toast("${SourceManager.get(sourceId).label} 登录成功")
                        finish()
                    }
                    QrState.SCANNED -> {
                        tvQrStatus.text = "已扫码，请在手机上确认登录"
                        handler.postDelayed(pollRunnable, POLL_INTERVAL)
                    }
                    QrState.EXPIRED -> {
                        polling = false
                        tvQrStatus.text = "二维码已失效，请点“刷新二维码”"
                    }
                    QrState.ERROR -> {
                        polling = false
                        tvQrStatus.text = "扫码登录失败：${poll.message ?: "接口异常"}"
                    }
                    else -> {
                        tvQrStatus.text = "等待扫码…"
                        handler.postDelayed(pollRunnable, POLL_INTERVAL)
                    }
                }
            }
        }
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    // ---------------- 局域网填 Cookie ----------------

    private fun startLanServer() {
        server?.stop()
        server = null
        loginSucceeded = false
        tvLanUrl.text = "正在启动…"
        tvLanStatus.text = "手机与电视连同一 WiFi，扫码或输入地址"
        val label = SourceManager.get(sourceId).label
        val s = LanCookieServer(
            sourceLabel = label,
            onCookie = { cookie ->
                handler.post { verifyCookie(cookie) }
            },
            onClosed = {
                handler.post {
                    if (!isFinishing && !loginSucceeded) {
                        tvLanStatus.text = "填写页链接已失效（5 分钟自动过期），可点「重新生成链接」"
                    }
                }
            },
            verifyAndSave = { cookie -> verifyCookieSync(cookie) }
        )
        if (!s.start()) {
            tvLanUrl.text = "—"
            tvLanStatus.text = "局域网服务启动失败，请改用扫码登录"
            ivLanQr.visibility = View.GONE
            tvLanPlaceholder.visibility = View.VISIBLE
            tvLanPlaceholder.text = "局域网服务未启动"
            return
        }
        server = s
        val url = s.url
        tvLanUrl.text = url
        tvLanStatus.text = "用手机浏览器打开上面的地址（或扫码）填写 Cookie"
        ivLanQr.post {
            val size = (lanQrBox.width.takeIf { it > 0 }
                ?: (120 * resources.displayMetrics.density).toInt())
            runCatching { Qr.bitmap(url, size) }
                .onSuccess { bmp ->
                    ivLanQr.setImageBitmap(bmp)
                    ivLanQr.visibility = View.VISIBLE
                    tvLanPlaceholder.visibility = View.GONE
                }
                .onFailure {
                    ivLanQr.visibility = View.GONE
                    tvLanPlaceholder.visibility = View.VISIBLE
                    tvLanPlaceholder.text = "二维码绘制失败\n可直接输入上面的地址"
                }
        }
    }

    /** 在局域网填写服务的后台线程同步执行校验，手机网页立即拿到真实校验结果。 */
    private fun verifyCookieSync(cookie: String): Result<String> {
        handler.post {
            if (!isFinishing) tvLanStatus.text = "收到 Cookie，正在联网校验 VIP…"
        }
        val result = runCatching {
            SourceManager.get(sourceId).saveCookieAndVerify(cookie)
                ?: throw IllegalArgumentException("Cookie 校验未通过，请重新复制完整 Cookie")
        }
        val nickname = result.getOrNull()
        handler.post {
            if (!isFinishing) {
                if (nickname != null) {
                    loginSucceeded = true
                    tvLanStatus.text = "校验通过：$nickname"
                    toast("Cookie 已保存并生效")
                    updateLoginState()
                    stopPolling()
                    finish()
                } else {
                    tvLanStatus.text = "校验失败：${result.exceptionOrNull()?.message ?: "请重新复制 Cookie"}（手机页可直接重填）"
                    toast("Cookie 校验失败，手机页可直接重新提交")
                }
            }
        }
        return if (nickname != null) Result.success(nickname) else {
            Result.failure(IllegalArgumentException(result.exceptionOrNull()?.message ?: "Cookie 校验失败，请重新提交"))
        }
    }

    private fun verifyCookie(cookie: String) {
        tvLanStatus.text = "收到 Cookie，正在校验…"
        Async.run({ SourceManager.get(sourceId).saveCookieAndVerify(cookie) }) { result ->
            if (isFinishing) return@run
            val nickname = result.getOrNull()
            if (nickname != null) {
                tvLanStatus.text = "校验通过：$nickname"
                toast("Cookie 已保存并生效")
                updateLoginState()
                stopPolling()
                finish()
            } else {
                val reason = result.exceptionOrNull()?.message
                    ?: "Cookie 校验失败（可能已过期或缺少必要字段），请重新填写"
                tvLanStatus.text = reason
                toast("Cookie 校验失败")
            }
        }
    }

    private fun logout() {
        BottomSheets.confirm(
            this,
            "退出 ${SourceManager.get(sourceId).label} 登录？",
            "将清除本机保存的 Cookie，收藏与记录不受影响"
        ) {
            SourceManager.get(sourceId).clearLogin()
            updateLoginState()
            tvQrStatus.text = "已退出登录"
            toast("已清除本机 Cookie")
        }
    }

    override fun onDestroy() {
        stopPolling()
        handler.removeCallbacksAndMessages(null)
        server?.stop()
        server = null
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
