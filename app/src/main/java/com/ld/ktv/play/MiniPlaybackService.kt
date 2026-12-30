package com.ld.ktv.play

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ld.ktv.ui.MainActivity

/**
 * 后台续播保活前台服务：只负责持有前台通知让进程不被系统回收；
 * 真正的音频/MV/歌词播放由应用级 [MiniPlayerEngine] 统一管理，避免持有任何 Activity。
 */
class MiniPlaybackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseAndStopService()
            return START_NOT_STICKY
        }
        runCatching { startForegroundInternal() }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务划掉应用：必须连同前台服务和播放器一起停掉（默认行为会继续播放）
        runCatching { MiniPlayerEngine.stopForFullPlayer() }
        runCatching { PlaybackHub.host?.hostExit() }
        releaseAndStopService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { MiniPlayerEngine.stopForFullPlayer() }
        runCatching { stopForeground(true) }
        super.onDestroy()
    }

    private fun releaseAndStopService() {
        runCatching { MiniPlayerEngine.stopForFullPlayer() }
        runCatching { PlaybackHub.host?.hostExit() }
        runCatching { stopForeground(true) }
        stopSelf()
    }

    private fun startForegroundInternal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "后台演唱", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val song = PlaybackHub.state.song
        val title = song?.let { "正在播放：${it.name}" } ?: "LD KTV 正在后台演唱"
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("音乐仍在播放，打开 LD KTV 可回到播放页")
            .setOngoing(true)
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, 0)
        }
    }

    companion object {
        const val ACTION_STOP = "com.ld.ktv.action.STOP_MINI_PLAYBACK"
        private const val CHANNEL_ID = "ld_mini_playback"
        private const val NOTIF_ID = 2231

        fun start(ctx: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    ctx.applicationContext ?: ctx,
                    Intent(ctx.applicationContext ?: ctx, MiniPlaybackService::class.java)
                )
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                val c = ctx.applicationContext ?: ctx
                c.stopService(Intent(c, MiniPlaybackService::class.java))
            }
        }

        /** 立即停掉后台续播引擎、通知与前台服务（在主线程执行可同步释放 ExoPlayer）。 */
        fun stopAllPlaybackNow(ctx: Context) {
            val appCtx = ctx.applicationContext ?: ctx
            val r: () -> Unit = {
                runCatching { MiniPlayerEngine.stopForFullPlayer() }
                runCatching { PlaybackHub.host?.hostExit() }
                PlaybackHub.report(phase = PlaybackHub.Phase.IDLE, playing = false, note = "", error = null)
                runCatching { stop(appCtx) }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r() else android.os.Handler(android.os.Looper.getMainLooper()).post(r)
            // 双保险：异步广播 ACTION_STOP，即使引擎对象已被重建系统也会停止前台服务并清理播放器
            runCatching { appCtx.startService(Intent(appCtx, MiniPlaybackService::class.java).setAction(ACTION_STOP)) }
        }
    }
}
