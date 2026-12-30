package com.ld.ktv.ui

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.ld.ktv.R
import com.ld.ktv.net.LanWeb
import com.ld.ktv.util.Qr
import com.ld.ktv.util.Snack
import com.ld.ktv.util.Transitions

/**
 * 扫码点歌：把内网网页端的地址做成二维码。
 * 手机 / 电视都能点开这一页当「点歌台服务端」。
 */
class ScanActivity : BaseActivity() {

    private lateinit var ivQr: ImageView
    private lateinit var tvUrl: TextView
    private lateinit var tvStatus: TextView

    private val closedListener: () -> Unit = {
        runOnUiThread { render() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)

        ivQr = findViewById(R.id.ivScanQr)
        tvUrl = findViewById(R.id.tvScanUrl)
        tvStatus = findViewById(R.id.tvScanStatus)

        findViewById<View>(R.id.btnScanStop).setOnClickListener {
            LanWeb.stop()
            Snack.show(this, getString(R.string.scan_stopped))
            render()
        }

        LanWeb.addListener(closedListener)
        if (!LanWeb.isRunning() && LanWeb.start() == null) {
            tvStatus.text = getString(R.string.scan_start_failed)
            tvUrl.text = "—"
            return
        }
        render()
    }

    private fun render() {
        val server = LanWeb.current()
        if (server == null || !server.isRunning) {
            tvStatus.text = getString(R.string.scan_stopped)
            tvUrl.text = "—"
            ivQr.setImageDrawable(null)
            return
        }
        val url = server.url
        tvUrl.text = url
        tvStatus.text = getString(R.string.scan_running)
        ivQr.post {
            val size = ivQr.width.takeIf { it > 0 } ?: 480
            runCatching { ivQr.setImageBitmap(Qr.bitmap(url, size)) }
        }
    }

    override fun onDestroy() {
        LanWeb.removeListener(closedListener)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        Transitions.apply(this)
    }
}
