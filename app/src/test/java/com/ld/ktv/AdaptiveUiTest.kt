package com.ld.ktv

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.ld.ktv.ui.LoginActivity
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.QueueActivity
import com.ld.ktv.ui.ScanActivity
import com.ld.ktv.ui.SettingsActivity
import com.ld.ktv.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 双端适配验收：
 *  - 同一 APK 同时声明 LAUNCHER / LEANBACK_LAUNCHER
 *  - 全部页面锁定横屏，不允许竖屏
 *  - 扫码点歌、待唱队列页已注册
 *  - 缓存上限单位统一 500 MB / 1 GB / 2 GB / 4 GB
 *  - 键盘整体高度不超过屏幕可用高度（不被裁切）
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class AdaptiveUiTest {

    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()

    @Test
    fun apkDeclaresBothLauncherAndLeanbackEntry() {
        val pm = context.packageManager
        val launcher = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName),
            PackageManager.MATCH_ALL
        )
        val leanback = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.LEANBACK_LAUNCHER")
                .setPackage(context.packageName),
            PackageManager.MATCH_ALL
        )
        assertTrue("手机桌面入口必须存在", launcher.any { it.activityInfo.name == MainActivity::class.java.name })
        assertTrue("电视 Leanback 入口必须存在", leanback.any { it.activityInfo.name == MainActivity::class.java.name })
    }

    @Test
    fun activitiesLockLandscapeOrientation() {
        listOf(
            MainActivity::class.java.name,
            com.ld.ktv.ui.SearchActivity::class.java.name,
            com.ld.ktv.ui.SongListActivity::class.java.name,
            com.ld.ktv.ui.PlayerActivity::class.java.name,
            SettingsActivity::class.java.name,
            LoginActivity::class.java.name,
            ScanActivity::class.java.name,
            QueueActivity::class.java.name,
            com.ld.ktv.ui.RankActivity::class.java.name,
            com.ld.ktv.ui.ArtistActivity::class.java.name,
            com.ld.ktv.ui.CategoryActivity::class.java.name,
            com.ld.ktv.ui.LocalActivity::class.java.name
        ).forEach { name ->
            val info: ActivityInfo = context.packageManager.getActivityInfo(
                android.content.ComponentName(context.packageName, name), 0
            )
            assertEquals("$name 必须锁定横屏", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, info.screenOrientation)
        }
    }

    @Test
    fun scanAndQueuePagesExist() {
        val scan = Robolectric.buildActivity(ScanActivity::class.java).setup().get()
        assertNotNull(scan.findViewById<View>(R.id.ivScanQr))
        assertNotNull(scan.findViewById<View>(R.id.tvScanUrl))

        val queue = Robolectric.buildActivity(QueueActivity::class.java).setup().get()
        assertNotNull(queue.findViewById<View>(R.id.queueList))
        assertNotNull(queue.findViewById<View>(R.id.queueEmpty))
    }

    @Test
    fun cacheLimitShowsUnifiedUnits() {
        Prefs.setCacheLimitMb(500)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val label = activity.findViewById<TextView>(R.id.tvCacheLimit)
        val seen = mutableListOf<String>()
        repeat(5) {
            seen.add(label.text.toString())
            activity.findViewById<View>(R.id.rowCacheLimit).performClick()
        }
        assertEquals(
            listOf("500 MB", "1 GB", "2 GB", "4 GB", "500 MB"),
            seen
        )
        Prefs.setCacheLimitMb(500)
    }

    @Test
    fun keyboardFitsInsideScreenHeight() {
        val activity = Robolectric.buildActivity(com.ld.ktv.ui.SearchActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.inputBox).performClick()
        val host = activity.findViewById<FrameLayout>(R.id.keyboardHost)
        val keyboard = host.getChildAt(0) as View
        val metrics = activity.resources.displayMetrics
        keyboard.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.AT_MOST)
        )
        assertTrue("键盘必须有高度", keyboard.measuredHeight > 0)
        assertTrue(
            "键盘高度不能超过屏幕高度（${keyboard.measuredHeight} > ${metrics.heightPixels}）",
            keyboard.measuredHeight <= metrics.heightPixels
        )
        // 底行动作键必须真实存在且可点
        assertEquals(4, (keyboard as android.view.ViewGroup).childCount)
    }
}
