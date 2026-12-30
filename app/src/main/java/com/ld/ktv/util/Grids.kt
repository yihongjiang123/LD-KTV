package com.ld.ktv.util

import android.app.Activity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * 自适应网格：电视保持原来的列数，窄屏（手机竖屏等）按最小卡宽压缩列数。
 * span = min(基准列数, 屏宽能放下的列数)，最少保 2 列。
 */
object Grids {

    /** base：电视端原列数；minItemDp：单个卡片允许的最小宽度。 */
    fun span(activity: Activity, base: Int, minItemDp: Int): Int {
        val dm = activity.resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        val fit = (widthDp / minItemDp).toInt().coerceAtLeast(1)
        return base.coerceAtMost(fit).coerceAtLeast(2)
    }

    /** 直接套用到 RecyclerView。 */
    fun apply(activity: Activity, list: RecyclerView, base: Int, minItemDp: Int) {
        list.layoutManager = GridLayoutManager(activity, span(activity, base, minItemDp))
    }
}
