package com.ld.ktv.ui

import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.ld.ktv.R

/**
 * 内置结束公益广告视频：全屏、原声、无限循环，只有返回键有效。
 * 顶部叠加与播放页同款的白色跑马灯（放在视频图层之上，视频层用 TextureView 防电视 ROM 遮挡 UI）。
 * 视频文件打包在 assets/ending_video.mp4。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class EndingVideoActivity : AppCompatActivity() {

    internal var player: ExoPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = android.widget.FrameLayout(this)
        root.setBackgroundColor(android.graphics.Color.BLACK)
        val textureView = android.view.TextureView(this)
        root.addView(
            textureView,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val d = resources.displayMetrics.density
        val marquee = MarqueeTextView(this).apply {
            id = android.view.View.generateViewId()
            isFocusable = false
            isClickable = false
            maxLines = 1
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_caption))
            setShadowLayer(5f * d, 0f, 1f, android.graphics.Color.parseColor("#CC000000"))
            background = null
            text = "欢迎来到 LD KTV！正在播放：公益广告"
        }
        // 与播放 MV 页 tvMarquee 完全一致的显示范围：440dp 宽、44dp 高、顶部居中、距顶 12dp、右往左滚动
        val mlp = android.widget.FrameLayout.LayoutParams(
            (440 * d).toInt(),
            (44 * d).toInt(),
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = (12 * d).toInt() }
        root.addView(marquee, mlp)

        setContentView(root)
        // 沉浸全屏：隐藏状态栏与导航栏，视频铺满整屏
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )

        runCatching { com.ld.ktv.play.MiniPlayerEngine.stopForFullPlayer() }
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        exo.setVideoTextureView(textureView)
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.volume = 1f
        exo.setMediaItem(MediaItem.fromUri("asset:///ending_video.mp4"))
        exo.prepare()
        exo.play()
        exo.addListener(object : Player.Listener {
            private var retriedAfterError = false
            override fun onPlayerError(error: PlaybackException) {
                // 内置视频偶发解码器初始化失败时自动重试一次，不直接停在黑屏；仍失败则保留页面与顶部提示供返回
                if (!retriedAfterError) {
                    retriedAfterError = true
                    window.decorView.postDelayed({
                        if (player === exo && !isFinishing) {
                            runCatching { exo.setMediaItem(MediaItem.fromUri("asset:///ending_video.mp4")); exo.prepare(); exo.play() }
                        }
                    }, 600L)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) retriedAfterError = false
            }
        })
    }

    /** 视频播放期间除返回键外其他遥控键无效。 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            return super.dispatchKeyEvent(event)
        }
        return true
    }

    override fun onBackPressed() {
        finish()
        overridePendingTransition(R.anim.page_enter, R.anim.page_exit)
    }

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) player?.play()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}
