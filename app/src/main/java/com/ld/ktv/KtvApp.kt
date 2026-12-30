package com.ld.ktv

import android.app.Application
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.SongStore
import com.ld.ktv.source.SourceManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.util.Prefs

class KtvApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        Prefs.init(this)
        SongStore.init(this)
        CacheManager.init(this)
        com.ld.ktv.util.DiagLog.init(this)
        SourceManager.init(this)
        com.ld.ktv.util.MemoryMonitor.start(this)
        // 网页端 / 队列在没有播放页时也能拉起播放
        PlaybackHub.appContext = this
        registerAppVisibilityStopGuard()
        PlaybackHub.launcher = { song ->
            Handler(Looper.getMainLooper()).post {
                startActivity(
                    PlayerActivity.intentOf(this, song).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    private fun registerAppVisibilityStopGuard() {
        val mainHandler = Handler(Looper.getMainLooper())
        var visibleActivities = 0
        val stopWhenHidden = object : Runnable {
            override fun run() {
                if (visibleActivities == 0) {
                    com.ld.ktv.play.MiniPlaybackService.stopAllPlaybackNow(applicationContext)
                }
            }
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                mainHandler.removeCallbacks(stopWhenHidden)
                visibleActivities++
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                visibleActivities = (visibleActivities - 1).coerceAtLeast(0)
                if (visibleActivities == 0) {
                    // 延迟 800ms 二次确认：页面跳转（播放页↔首页/子页/公益广告）会先 start 新页再 stop 旧页，不会误伤
                    mainHandler.postDelayed(stopWhenHidden, 800L)
                }
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    companion object {
        lateinit var instance: KtvApp
            private set
    }
}
