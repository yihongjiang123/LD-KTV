package com.ld.ktv.ui

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import com.ld.ktv.R
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.net.LanWeb
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Qr
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/**
 * 主界面：与商用点唱机一致的一屏式宫格。
 *
 * 顶栏（logo / 音源 / 扫码 / 设置）+ 播放状态条（已点、伴唱、切歌、暂停、重唱、调音）
 * + 8 个入口卡片。所有卡片都指向真实功能，没有占位入口。
 */
class MainActivity : BaseActivity() {

    private lateinit var tvHomeMarquee: TextView
    private lateinit var tvQueue: TextView
    private lateinit var tvAccomp: TextView
    private lateinit var tvPause: TextView
    private var qrDialog: Dialog? = null
    private var miniBinder: MiniPlayerBinder? = null

    private val hubListener: () -> Unit = { renderHub() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvHomeMarquee = findViewById(R.id.tvHomeMarquee)
        miniBinder = MiniPlayerBinder.attach(findViewById(R.id.cardNowPlaying), tvHomeMarquee)
        tvQueue = findViewById(R.id.btnBarQueue)
        tvAccomp = findViewById(R.id.btnBarAccomp)
        tvPause = findViewById(R.id.btnBarPause)

        if (!LanWeb.isRunning()) LanWeb.start()

        // 启动静默检查更新（1.7.3 起，开了提醒且有新版才弹窗）
        com.ld.ktv.util.UpdateChecker.autoCheck(this)

        bindCard(R.id.cardNowPlaying) {
            val song = PlaybackHub.state.song
            if (song != null) {
                val pos = if (com.ld.ktv.play.MiniPlayerEngine.isActive) com.ld.ktv.play.MiniPlayerEngine.positionMs() else -1L
                startActivity(PlayerActivity.intentOf(this, song, pos, PlaybackHub.state.accompaniment))
                Transitions.apply(this)
                return@bindCard
            }
            // 还没在唱，但队列里有待唱：取队列首，本页直接拉起播放页；队列为空才提示先点歌
            val next = PlaybackHub.takeNext()
            if (next == null) {
                toast("还没有在唱的歌，先点一首吧")
            } else {
                PlaybackHub.reportLoading(next)
                startActivity(PlayerActivity.intentOf(this, next))
                Transitions.apply(this)
            }
        }
        bindCard(R.id.cardName) { openSearch(SearchActivity.MODE_NAME) }
        bindCard(R.id.cardSinger) { open(ArtistActivity::class.java) }
        bindCard(R.id.cardQueue) { open(RankActivity::class.java) }
        bindCard(R.id.cardNewChart) { open(RankActivity::class.java) }
        bindCard(R.id.cardFav) { openList(SongListActivity.MODE_FAVORITE) }
        bindCard(R.id.cardRecent) { openList(SongListActivity.MODE_RECENT) }
        bindCard(R.id.cardScan) { open(CategoryActivity::class.java) }
        bindCard(R.id.cardSource) { open(LocalActivity::class.java) }

        findViewById<View>(R.id.sourceBadge).setOnClickListener { switchSource() }
        findViewById<View>(R.id.btnScan).setOnClickListener { showQrDialog() }
        findViewById<View>(R.id.btnGuess).setOnClickListener { openList(SongListActivity.MODE_RECENT) }
        findViewById<View>(R.id.btnSettings).setOnClickListener { open(SettingsActivity::class.java) }
        findViewById<View>(R.id.btnExit).setOnClickListener { confirmExit() }

        // 播放状态条：全部接到 PlaybackHub，队列为空/没播放时给明确提示，不做假按钮
        findViewById<View>(R.id.btnBarQueue).setOnClickListener { open(QueueActivity::class.java) }
        findViewById<View>(R.id.btnBarAccomp).setOnClickListener {
            if (PlaybackHub.state.song == null) {
                toast("还没有在唱的歌")
            } else {
                PlaybackHub.setAccompaniment(!PlaybackHub.state.accompaniment)
            }
        }
        findViewById<View>(R.id.btnBarSkip).setOnClickListener {
            if (!PlaybackHub.skipToNext()) toast("待唱队列是空的，先点一首吧")
        }
        findViewById<View>(R.id.btnBarPause).setOnClickListener {
            val song = PlaybackHub.state.song
            when {
                song != null -> {
                    if (PlaybackHub.host == null) toast("先在播放页里开始演唱")
                    else PlaybackHub.togglePlayPause()
                }
                else -> {
                    val next = PlaybackHub.takeNext()
                    if (next == null) toast("还没有在唱的歌，先点一首吧")
                    else {
                        PlaybackHub.reportLoading(next)
                        startActivity(PlayerActivity.intentOf(this, next))
                        Transitions.apply(this)
                    }
                }
            }
        }
        findViewById<View>(R.id.btnBarReplay).setOnClickListener {
            if (PlaybackHub.state.song == null) toast("还没有在唱的歌") else PlaybackHub.restart()
        }
        findViewById<View>(R.id.btnBarTune).setOnClickListener {
            val song = PlaybackHub.state.song
            if (song == null) toast("还没有在唱的歌")
            else {
                startActivity(PlayerActivity.intentOf(this, song))
                Transitions.apply(this)
            }
        }
    }

    private fun bindCard(id: Int, action: () -> Unit) {
        findViewById<View>(id).setOnClickListener { action() }
    }

    private fun open(cls: Class<*>) {
        startActivity(Intent(this, cls))
        Transitions.apply(this)
    }

    private fun openList(mode: String) {
        startActivity(
            Intent(this, SongListActivity::class.java).putExtra(SongListActivity.EXTRA_MODE, mode)
        )
        Transitions.apply(this)
    }

    private fun openSearch(mode: String) {
        startActivity(
            Intent(this, SearchActivity::class.java).putExtra(SearchActivity.EXTRA_MODE, mode)
        )
        Transitions.apply(this)
    }

    private fun switchSource() {
        val next = if (SourceManager.current().id == "kugou") "netease" else "kugou"
        SourceManager.setCurrent(next)
        renderSource()
        toast("已切换到 ${SourceManager.current().label}")
    }

    private fun renderSource() {
        val source = SourceManager.current()
        findViewById<TextView>(R.id.sourceBadge).text = source.label
        val recents = SongStore.recents(source.id)
        val favorites = SongStore.favorites(source.id)
        findViewById<TextView>(R.id.tvCardRecentSub).text =
            if (recents.isEmpty()) getString(R.string.card_recent_sub_empty) else "${recents.size} 首"
        findViewById<TextView>(R.id.tvCardFavSub).text =
            if (favorites.isEmpty()) getString(R.string.card_fav_sub_empty) else "${favorites.size} 首"
    }

    private fun renderHub() {
        val state = PlaybackHub.state
        val count = PlaybackHub.queueSize()
        tvQueue.text = "已点 $count"
        findViewById<TextView>(R.id.tvCardQueueSub).text =
            if (count == 0) getString(R.string.card_queue_sub_empty) else "$count 首待唱"

        // 首页播放卡：与播放页同款的欢迎跑马灯（欢迎语 + 正在播放 + 下一首，不显示歌手）
        val song = state.song
        val next = PlaybackHub.queueSnapshot().firstOrNull()
        val nowText = song?.name
        val nextText = next?.name
        tvHomeMarquee.text = "欢迎来到 LD KTV！正在播放：${nowText ?: "暂无"}　下一首：${nextText ?: "暂无"}"
        tvHomeMarquee.isSelected = true
        tvAccomp.text = if (state.accompaniment) getString(R.string.accompaniment) else "原唱"
        tvPause.text = if (state.playing) getString(R.string.pause) else "播放"
    }

    override fun onResume() {
        super.onResume()
        PlaybackHub.addListener(hubListener)
        miniBinder?.bind()
        renderSource()
        renderHub()
        if (currentFocus == null) findViewById<View>(R.id.cardName).requestFocus()
    }

    override fun onPause() {
        miniBinder?.unbind()
        PlaybackHub.removeListener(hubListener)
        super.onPause()
    }

    override fun onDestroy() {
        qrDialog?.dismiss()
        qrDialog = null
        if (isFinishing && !isChangingConfigurations) {
            com.ld.ktv.play.MiniPlaybackService.stopAllPlaybackNow(applicationContext)
        }
        // 点歌服务随软件启停：软件退出即关闭
        LanWeb.stop()
        super.onDestroy()
    }

    /** 居中悬浮的扫码点歌二维码窗口：留在首页内，不跳新页面，不放关闭按钮。 */
    private fun showQrDialog() {
        val server = LanWeb.current()
        if (server == null || !server.isRunning) {
            toast(getString(R.string.scan_start_failed))
            return
        }
        qrDialog?.dismiss()
        val dialog = Dialog(this, R.style.SheetDialog)
        val view = View.inflate(this, R.layout.dialog_qr, null)
        val iv = view.findViewById<ImageView>(R.id.ivDialogQr)
        val tvUrl = view.findViewById<TextView>(R.id.tvDialogUrl)
        val tvStatus = view.findViewById<TextView>(R.id.tvDialogStatus)
        tvUrl.text = server.url
        tvStatus.text = getString(R.string.scan_running)
        iv.post {
            val size = iv.width.takeIf { it > 0 } ?: 200
            runCatching { iv.setImageBitmap(Qr.bitmap(server.url, size)) }
        }
        dialog.setContentView(view)
        dialog.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.CENTER)
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.attributes = w.attributes.apply { dimAmount = 0.6f }
        }
        dialog.setOnDismissListener { qrDialog = null }
        qrDialog = dialog
        dialog.show()
    }

    private fun confirmExit() {
        BottomSheets.confirm(
            this,
            getString(R.string.exit_title),
            getString(R.string.exit_msg)
        ) {
            exitAppCompletely()
        }
    }

    private fun exitAppCompletely() {
        miniBinder?.unbind()
        com.ld.ktv.play.MiniPlaybackService.stopAllPlaybackNow(applicationContext)
        PlaybackHub.clearQueue()
        PlaybackHub.reset()
        finishAffinity()
        // 兜底：部分电视 ROM finishAffinity 后进程仍在前台服务里保活，200ms 后再确认一次播放器已释放
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (isFinishing || isDestroyed) {
                com.ld.ktv.play.MiniPlaybackService.stopAllPlaybackNow(applicationContext)
            }
        }, 200L)
    }

    override fun onBackPressed() {
        confirmExit()
    }
}
