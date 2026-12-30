package com.ld.ktv.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.ld.ktv.R

/**
 * 应用内自绘键盘：只保留字母 + 删除 / 清空 / 搜索，无数字行、无空格。
 * 按键为正方形，遥控器方向键移动焦点、OK 输入；手机可直接点。
 */
class TvKeyboard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var onChar: ((String) -> Unit)? = null
    var onBackspace: (() -> Unit)? = null
    var onClear: (() -> Unit)? = null
    var onSearch: (() -> Unit)? = null

    private val letterRows = listOf(
        "qwertyuiop".toList().map { it.toString() },
        "asdfghjkl".toList().map { it.toString() },
        "zxcvbnm".toList().map { it.toString() }
    )
    private val actionKeys = listOf("删除", "清空", "搜索")

    private val keySize: Int = resources.getDimensionPixelSize(R.dimen.key_h)

    init {
        orientation = VERTICAL
        setPadding(0, dp(2), 0, dp(2))
        letterRows.forEach { addView(buildRow(it, action = false)) }
        addView(buildRow(actionKeys, action = true))
    }

    private fun buildRow(keys: List<String>, action: Boolean): LinearLayout {
        val row = LinearLayout(context)
        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER
        row.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, keySize).apply {
            topMargin = dp(4)
        }

        keys.forEach { key ->
            val tv = TextView(context)
            tv.text = key
            tv.gravity = Gravity.CENTER
            tv.setTextColor(context.getColor(R.color.text_primary))
            tv.textSize = if (action) 13f else 15f
            tv.background = context.getDrawable(R.drawable.bg_key)
            tv.isFocusable = true
            tv.isClickable = true
            tv.maxLines = 1
            val lp = if (action) {
                LayoutParams(LayoutParams.WRAP_CONTENT, keySize)
            } else {
                LayoutParams(0, keySize, 1f)
            }
            lp.marginStart = dp(3)
            lp.marginEnd = dp(3)
            if (action) tv.setPadding(dp(14), 0, dp(14), 0)
            tv.layoutParams = lp
            tv.setOnClickListener { handle(key) }
            row.addView(tv)
        }
        return row
    }

    private fun handle(key: String) {
        when (key) {
            "删除" -> onBackspace?.invoke()
            "清空" -> onClear?.invoke()
            "搜索" -> onSearch?.invoke()
            else -> onChar?.invoke(key)
        }
    }

    fun focusFirst() {
        (getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private var initialVisibleHandled = false

    override fun setVisibility(visibility: Int) {
        val wasVisible = getVisibility() == View.VISIBLE
        super.setVisibility(visibility)
        if (visibility == View.VISIBLE && !wasVisible) {
            if (!initialVisibleHandled) {
                // 首次随页面初始化展示时不抢焦点（保留在输入框，方便方向键直达右侧分类栏）
                initialVisibleHandled = true
            } else {
                post { focusFirst() }
            }
        }
    }

    /** 让键盘每行最右侧按键按 RIGHT 一键跳到右侧分类栏/内容首个按钮。 */
    fun setRightEdgeFocusTarget(targetId: Int) {
        for (r in 0 until childCount) {
            val row = getChildAt(r) as? LinearLayout ?: continue
            if (row.childCount > 0) {
                val last = row.getChildAt(row.childCount - 1)
                last.nextFocusRightId = targetId
            }
        }
    }
}
