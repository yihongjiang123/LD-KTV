package com.ld.ktv.ui

import android.app.Activity
import android.view.View
import android.widget.TextView
import com.ld.ktv.R
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.util.Transitions
import com.ld.ktv.util.toast

/**
 * 子页面共享框架接线：顶栏胶囊、状态行、面包屑、返回与分页。
 * 各目录 / 列表页复用同一套，避免重复连 PlaybackHub。
 */
object ShellController {

    fun attach(
        activity: Activity,
        title: String,
        toggleLabel: String? = null,
        onBack: (() -> Unit)? = null,
        onPrev: (() -> Unit)? = null,
        onNext: (() -> Unit)? = null
    ) {
        activity.findViewById<TextView>(R.id.shellCrumbTitle).text = title

        // 小播放窗（左 MV 黑窗）：后台续播时显示 MV 画面与歌词；生命周期自动绑定/解绑，覆盖所有走壳的子页面
        (activity.findViewById<View?>(R.id.shellMvWindow) as? android.widget.FrameLayout)?.let { mvWin ->
            val marquee = activity.findViewById<View?>(R.id.shellStatus)
            val binder = MiniPlayerBinder.attach(mvWin, marquee)
            (activity as? androidx.lifecycle.LifecycleOwner)?.let { owner ->
                owner.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                    override fun onResume(owner: androidx.lifecycle.LifecycleOwner) { binder.bind() }
                    override fun onPause(owner: androidx.lifecycle.LifecycleOwner) { binder.unbind() }
                    override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { binder.unbind() }
                })
            }
            mvWin.isClickable = true
            mvWin.setOnClickListener {
                val s = PlaybackHub.state.song ?: return@setOnClickListener
                val pos = if (com.ld.ktv.play.MiniPlayerEngine.isActive) com.ld.ktv.play.MiniPlayerEngine.positionMs() else -1L
                activity.startActivity(
                    PlayerActivity.intentOf(activity, s, pos, PlaybackHub.state.accompaniment)
                )
                Transitions.apply(activity)
            }
        }

        // 子页公共操作/顶栏/面包屑：确保遥控器在 touch mode 下也可聚焦；<主页 补焦点白框背景
        listOf(
            R.id.shellBarQueue, R.id.shellBarAccomp, R.id.shellBarSkip, R.id.shellBarPlay,
            R.id.shellBarReplay, R.id.shellBarTune, R.id.shellCrumbHome, R.id.shellBack,
            R.id.shellPrev, R.id.shellNext, R.id.shellToggle
        ).forEach { vid ->
            activity.findViewById<View?>(vid)?.let { v ->
                v.isFocusable = true
                v.isFocusableInTouchMode = true
            }
        }
        activity.findViewById<TextView?>(R.id.shellCrumbHome)?.let { home ->
            home.setBackgroundResource(R.drawable.focus_ring_flat)
            home.gravity = android.view.Gravity.CENTER_VERTICAL
            home.setPadding(14, 0, 14, 0)
        }

        activity.findViewById<View>(R.id.shellBack).setOnClickListener {
            onBack?.invoke() ?: activity.finish()
            Transitions.apply(activity)
        }
        activity.findViewById<View>(R.id.shellCrumbHome).setOnClickListener {
            onBack?.invoke() ?: activity.finish()
        }

        val toggle = activity.findViewById<TextView>(R.id.shellToggle)
        if (toggleLabel == null) {
            toggle.visibility = View.GONE
        } else {
            toggle.visibility = View.VISIBLE
            toggle.text = toggleLabel
        }

        activity.findViewById<View>(R.id.shellPrev).setOnClickListener { onPrev?.invoke() }
        activity.findViewById<View>(R.id.shellNext).setOnClickListener { onNext?.invoke() }

        // 顶栏胶囊：与首页同一套播放控制
        activity.findViewById<View>(R.id.shellBarQueue).setOnClickListener {
            activity.startActivity(android.content.Intent(activity, QueueActivity::class.java))
            Transitions.apply(activity)
        }
        activity.findViewById<View>(R.id.shellBarAccomp).setOnClickListener {
            if (PlaybackHub.state.song == null) activity.toast("还没有在唱的歌")
            else PlaybackHub.setAccompaniment(!PlaybackHub.state.accompaniment)
        }
        activity.findViewById<View>(R.id.shellBarSkip).setOnClickListener {
            if (!PlaybackHub.skipToNext()) activity.toast("待唱队列是空的，先点一首吧")
        }
        activity.findViewById<View>(R.id.shellBarPlay).setOnClickListener {
            val song = PlaybackHub.state.song
            when {
                song != null -> {
                    if (PlaybackHub.host == null) {
                        activity.startActivity(PlayerActivity.intentOf(activity, song))
                        Transitions.apply(activity)
                    } else PlaybackHub.togglePlayPause()
                }
                else -> {
                    val next = PlaybackHub.takeNext()
                    if (next == null) activity.toast("还没有在唱的歌，先点一首吧")
                    else {
                        PlaybackHub.reportLoading(next)
                        activity.startActivity(PlayerActivity.intentOf(activity, next))
                        Transitions.apply(activity)
                    }
                }
            }
        }
        activity.findViewById<View>(R.id.shellBarReplay).setOnClickListener {
            if (PlaybackHub.state.song == null) activity.toast("还没有在唱的歌")
            else PlaybackHub.restart()
        }
        activity.findViewById<View>(R.id.shellBarTune).setOnClickListener {
            val song = PlaybackHub.state.song
            if (song == null) activity.toast("还没有在唱的歌")
            else {
                activity.startActivity(PlayerActivity.intentOf(activity, song))
                Transitions.apply(activity)
            }
        }
    }

    /** 刷新状态行：当前 / 下一首。 */
    fun renderStatus(activity: Activity) {
        val view = activity.findViewById<TextView>(R.id.shellStatus) ?: return
        val song = PlaybackHub.state.song
        val next = PlaybackHub.queueSnapshot().firstOrNull()
        val now = song?.let { "${it.name} - ${it.singer}" } ?: "未播放"
        val up = next?.let { "${it.name} - ${it.singer}" } ?: "无"
        view.text = "当前：$now　下一首：$up"
        view.setTextColor(activity.getColor(R.color.white))
        view.isSelected = true
    }

    fun setPage(activity: Activity, page: Int, totalPages: Int) {
        val info = activity.findViewById<TextView>(R.id.shellPageInfo) ?: return
        info.text = "第 ${page.coerceAtLeast(1)}/${totalPages.coerceAtLeast(1)} 页"
        activity.findViewById<View>(R.id.shellPrev).isEnabled = page > 1
        activity.findViewById<View>(R.id.shellNext).isEnabled = page < totalPages
    }

    /** 分类栏胶囊统一视觉：bg_pill 自带 state_focused 白色描边，聚焦时白字加粗、选中分类保持粉色加粗。 */
    fun bindTabPill(pill: TextView, onPick: () -> Unit) {
        if (pill.id == View.NO_ID) pill.id = View.generateViewId()
        pill.setBackgroundResource(R.drawable.bg_pill)
        pill.isFocusable = true
        pill.isFocusableInTouchMode = true
        pill.setPadding(dp(pill, 18), pill.paddingTop, dp(pill, 18), pill.paddingBottom)
        pill.setOnClickListener { onPick() }
        pill.setOnFocusChangeListener { v, _ -> applyTabPillColor(v as TextView) }
    }

    fun renderTabPill(pill: TextView, active: Boolean) {
        pill.isSelected = active
        applyTabPillColor(pill)
        pill.invalidate()
    }

    private fun applyTabPillColor(pill: TextView) {
        val ctx = pill.context
        when {
            pill.isSelected && pill.hasFocus() -> {
                // 已选中且光标停在当前标签：紫底白框 + 白粗体，区别于未选中的灰底白框
                pill.setTextColor(ctx.getColor(R.color.text_primary))
                pill.typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            pill.isSelected -> {
                pill.setTextColor(ctx.getColor(R.color.ice))
                pill.typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            pill.hasFocus() -> {
                pill.setTextColor(ctx.getColor(R.color.text_primary))
                pill.typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            else -> {
                pill.setTextColor(ctx.getColor(R.color.text_secondary))
                pill.typeface = android.graphics.Typeface.DEFAULT
            }
        }
    }

    fun setTitle(activity: Activity, title: String) {
        activity.findViewById<TextView>(R.id.shellCrumbTitle)?.text = title
    }

    private fun dp(v: View, value: Int): Int = (value * v.resources.displayMetrics.density).toInt()
}
