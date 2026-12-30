package com.ld.ktv.ui

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity

/**
 * 所有页面的基类：处理「手机 / 电视」输入差异。
 *
 * - 电视（leanback / 无触摸）：保留焦点框，方向键导航；
 * - 手机（触摸优先）：触摸时清掉焦点，避免出现电视那种橙色焦点框。
 */
open class BaseActivity : AppCompatActivity() {

    /** 触摸优先设备（手机/平板）：不显示遥控器焦点框。 */
    val touchFirst: Boolean by lazy {
        val pm = packageManager
        pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    // 杂牌电视盒常带空中鼠标/触屏特征：一旦用户用过遥控器方向键，就不再在 onResume/鼠标点击时清掉焦点框
    @Volatile private var remoteKeyActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (touchFirst) {
            window.decorView.isFocusableInTouchMode = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (touchFirst && !remoteKeyActive) {
            window.decorView.post { if (touchFirst && !remoteKeyActive) currentFocus?.clearFocus() }
        }
    }

    // 部分杂牌电视盒遥控器 OK 键发 BUTTON_A / BUTTON_SELECT / NUMPAD_ENTER，或 ACTION_UP 被系统输入法吞掉导致只有焦点框不触发 click
    private var okDownConsumed = false

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP,
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> remoteKeyActive = true
        }
        // 播放页有自有的 OK 键状态机（暂停/队列面板），不在此拦截
        if (this !is PlayerActivity && isOkKey(event.keyCode)) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                if (okDownConsumed || event.repeatCount > 0) return true
                val f = currentFocus ?: window.decorView.findFocus()
                if (f != null && f.isClickable && f.isShown && f.visibility == android.view.View.VISIBLE) {
                    okDownConsumed = true
                    f.performClick()
                    return true
                }
            } else if (event.action == android.view.KeyEvent.ACTION_UP && okDownConsumed) {
                okDownConsumed = false
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isOkKey(keyCode: Int): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_CENTER,
        android.view.KeyEvent.KEYCODE_ENTER,
        android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
        android.view.KeyEvent.KEYCODE_BUTTON_A,
        android.view.KeyEvent.KEYCODE_BUTTON_SELECT -> true
        else -> false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val tool = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_FINGER
        // 仅手指触摸清焦点；鼠标/空中鼠标点击保留选中焦点框，遥控器切换页面也不丢焦点
        if (touchFirst && ev.actionMasked == MotionEvent.ACTION_DOWN && tool != MotionEvent.TOOL_TYPE_MOUSE) {
            remoteKeyActive = false
            currentFocus?.clearFocus()
        }
        return super.dispatchTouchEvent(ev)
    }
}
