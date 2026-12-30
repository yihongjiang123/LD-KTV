package com.ld.ktv.util

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/** 轻量提示：贴底显示，不再出现系统居中大白胶囊。 */
fun Context.toast(msg: String) {
    Toast.makeText(this, msg, Toast.LENGTH_SHORT).apply {
        setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, dp(96))
    }.show()
}

/**
 * 应用内底部轻提示条：一行、深色、小圆角，约 2 秒自动消失。
 * 用于设置页等需要明确反馈的位置，替代系统 Toast。
 */
object Snack {

    private const val TAG_ID = 0x7F0E0F01

    fun show(activity: Activity, message: String) {
        val root = activity.window?.decorView as? ViewGroup ?: return
        root.findViewById<View>(TAG_ID)?.let { runCatching { root.removeView(it) } }

        val density = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            id = TAG_ID
            text = message
            setTextColor(activity.getColor(com.ld.ktv.R.color.text_primary))
            textSize = 13f
            maxLines = 2
            gravity = Gravity.CENTER
            setPadding(
                (16 * density).toInt(), (10 * density).toInt(),
                (16 * density).toInt(), (10 * density).toInt()
            )
            background = GradientDrawable().apply {
                cornerRadius = 6 * density
                setColor(activity.getColor(com.ld.ktv.R.color.bg_elevated))
                setStroke((1 * density).toInt(), activity.getColor(com.ld.ktv.R.color.divider))
            }
            alpha = 0f
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = (72 * density).toInt()
        root.addView(tv, lp)
        tv.animate().alpha(1f).setDuration(120).start()
        tv.postDelayed({
            tv.animate().alpha(0f).setDuration(160).withEndAction {
                (tv.parent as? ViewGroup)?.removeView(tv)
            }.start()
        }, 1900)
    }
}

/** 页面切换：缩放过渡（进入放大淡入，退出缩小淡出）。 */
object Transitions {

    fun apply(context: Context) {
        val activity = context as? Activity ?: return
        activity.overridePendingTransition(
            com.ld.ktv.R.anim.page_enter,
            com.ld.ktv.R.anim.page_exit
        )
    }
}

fun View.show(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}
