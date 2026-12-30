package com.ld.ktv

import android.graphics.Canvas
import android.graphics.Paint
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.ui.BaseActivity
import com.ld.ktv.ui.MarqueeTextView
import com.ld.ktv.ui.ShellController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 跑马灯整句不截断 + 分类栏胶囊焦点可见/可选中回归。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class MarqueeAndCategoryFixTest {

    private class RecordingCanvas : Canvas() {
        val drawn = mutableListOf<Triple<String, Float, Float>>()
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            drawn.add(Triple(text, x, y))
        }
    }

    @Test
    fun marqueeDrawsEntireLongStringEvenBeyondViewWidth() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val v = MarqueeTextView(ctx)
        val longText = "当前：贝加尔湖畔 - 李健　下一首：远走高飞 - 金志文（Live 演唱会现场版）"
        v.text = longText
        v.measure(
            View.MeasureSpec.makeMeasureSpec(471, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(44, View.MeasureSpec.EXACTLY)
        )
        v.layout(0, 0, 471, 44)

        // 中间及末尾任意位置滚屏：绘制的字符串始终是完整全文，不出现被 Layout 截断的 35 字残句
        for (sx in intArrayOf(-400, 0, 120, 350)) {
            v.scrollX = sx
            val rc = RecordingCanvas()
            v.draw(rc)
            assertEquals(1, rc.drawn.size)
            assertEquals(longText, rc.drawn.single().first)
            assertEquals("自定义 onDraw 必须同步文字颜色，不能画成默认黑色", v.currentTextColor, v.paint.color)
        }
    }

    @Test
    fun categoryTabPillHasFocusRingBackgroundAndVisibleFocusState() {
        val activity = Robolectric.buildActivity(BaseActivity::class.java).setup().get()
        val pill = TextView(activity)
        pill.text = "港台男"
        pill.textSize = 14f
        activity.setContentView(pill)
        ShellController.bindTabPill(pill) {}

        assertTrue(pill.isFocusable)
        assertTrue(pill.isFocusableInTouchMode)
        assertNotNull("分类胶囊必须有背景（bg_pill 带焦点白框）", pill.background)

        ShellController.renderTabPill(pill, false)
        val unfocusedColor = pill.currentTextColor
        assertTrue(pill.requestFocus())
        assertTrue("聚焦后文字颜色应切换为高亮白", pill.currentTextColor != unfocusedColor)

        ShellController.renderTabPill(pill, true)
        pill.clearFocus()
        assertEquals(true, pill.isSelected)
    }

    @Test
    fun baseActivityKeepsFocusAfterRemoteNavigationOnTouchFirstDevices() {
        val activity = Robolectric.buildActivity(BaseActivity::class.java).setup().get()
        val tv = TextView(activity)
        tv.id = View.generateViewId()
        tv.text = "分类项"
        ShellController.bindTabPill(tv) {}
        activity.setContentView(tv)
        tv.requestFocus()
        assertTrue(tv.hasFocus())

        // 模拟遥控器方向键后再触发 onResume（返回子页场景）
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        org.robolectric.shadows.ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue("遥控器操作后焦点不应被 touchFirst 清掉", tv.hasFocus())
    }
}
