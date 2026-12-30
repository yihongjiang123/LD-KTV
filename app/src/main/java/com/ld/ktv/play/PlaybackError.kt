package com.ld.ktv.play

import android.content.Context
import com.ld.ktv.net.HttpError
import com.ld.ktv.source.SourceManager
import com.ld.ktv.util.Network

/**
 * 播放失败原因分类。每一类都对应一句明确的用户提示，
 * 避免把"未登录 / 断网 / 被风控 / 没这首歌的伴奏"混成一句"加载失败"。
 */
enum class PlaybackError(val title: String, val detail: String) {

    NOT_LOGGED_IN(
        "这首歌需要登录后才能播放",
        "该音源要登录后才能取播放地址；5sing 免登录可直接唱。可以在设置里扫码登录，切换到 5sing 音源，或换一首免费歌"
    ),
    COOKIE_EXPIRED("登录状态已失效", "Cookie 过期了，请重新登录该音源"),
    NETWORK("网络已断开", "请检查 WiFi 或移动网络后重试"),
    RISK_CONTROL("音源接口暂不可用", "可能被风控或接口已变更，请稍后再试"),
    NO_TRACK(
        "这首暂时唱不了",
        "这首暂时没取到伴奏或原曲，可以换一首，或重试一次"
    ),
    PARSE_FAILED("音源解析失败", "解析播放地址时出错，可以重试一次");

    val needLogin: Boolean get() = this == NOT_LOGGED_IN || this == COOKIE_EXPIRED
}

object PlaybackErrors {

    /**
     * @param cause 解析/播放过程中抛出的异常，可为 null（例如音源直接返回 null）
     */
    fun classify(context: Context, sourceId: String, cause: Throwable?): PlaybackError =
        classify(Network.isOnline(context), sourceId, cause)

    /** 纯逻辑版本：把联网状态显式传入，便于单测覆盖每种失败归类。 */
    fun classify(online: Boolean, sourceId: String, cause: Throwable?): PlaybackError {
        if (!online) return PlaybackError.NETWORK

        val source = runCatching { SourceManager.get(sourceId) }.getOrNull()
        val loggedIn = source?.isLoggedIn() == true

        if (cause is HttpError) {
            return when (cause.code) {
                401, 403 -> if (loggedIn) PlaybackError.COOKIE_EXPIRED else PlaybackError.NOT_LOGGED_IN
                412, 429 -> PlaybackError.RISK_CONTROL
                in 500..599 -> PlaybackError.RISK_CONTROL
                else -> PlaybackError.PARSE_FAILED
            }
        }
        if (cause != null) return PlaybackError.PARSE_FAILED
        if (!loggedIn) return PlaybackError.NOT_LOGGED_IN
        return PlaybackError.NO_TRACK
    }
}
