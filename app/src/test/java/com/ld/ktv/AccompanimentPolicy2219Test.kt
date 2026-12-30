package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.player.AccompanimentBlocklist
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.player.LyricsView
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.AccompanimentAdFilter
import com.ld.ktv.source.KugouSource
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.2.19 用户定制规则验收：取消长按拉黑/黑名单连坐、拒选鸟声与含人声残留伴奏、逐字像素精确高亮。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AccompanimentPolicy2219Test {

    @Test
    fun birdSoundAndVocalResidueAreRejectedWithoutHurtingCleanTracks() {
        // 明确拒选鸟声/白噪音音效版
        assertTrue(AccompanimentAdFilter.isUnwantedSound("泡沫 伴奏（含鸟鸣声）", baseName = "泡沫"))
        assertTrue(AccompanimentAdFilter.isUnwantedSound("晴天 鸟叫声 伴奏", baseName = "晴天"))
        assertTrue(AccompanimentAdFilter.isUnwantedSound("白噪音版 平凡之路 伴奏", baseName = "平凡之路"))
        assertTrue(AccompanimentAdFilter.isUnwantedSound("自然音效伴奏 后来", baseName = "后来"))
        // 人声/原声没消干净的版本也不选
        assertTrue(AccompanimentAdFilter.isUnwantedSound("晴天 含人声伴奏", baseName = "晴天"))
        assertTrue(AccompanimentAdFilter.isUnwantedSound("泡沫 人声残留 半消音伴奏", baseName = "泡沫"))
        assertTrue(AccompanimentAdFilter.isAdPartName("泡沫 鸟叫版伴奏"))

        // 不误伤正常纯伴奏/无人声/无和声版，以及歌名本身就带「鸟鸣」的歌
        assertFalse(AccompanimentAdFilter.isUnwantedSound("泡沫 原版纯伴奏 无人声", baseName = "泡沫"))
        assertFalse(AccompanimentAdFilter.isUnwantedSound("晴天 高品质立体声伴奏（无和声）", baseName = "晴天"))
        assertFalse(AccompanimentAdFilter.isUnwantedSound("鸟鸣（伴奏）", baseName = "鸟鸣"))
        assertFalse(AccompanimentAdFilter.isUnwantedSound("白噪音（伴奏）", baseName = "白噪音"))

        // B 站打分器同步拦截
        fun scoreBili(title: String, desc: String = "-") = BilibiliAccompaniment.scoreCandidate(
            JsonParser.parseString(org.json.JSONObject().apply {
                put("bvid", "BV1xx411c7mD"); put("title", title); put("duration", "4:13")
                put("author", "普通UP主"); put("description", desc); put("tag", "伴奏")
                put("play", 10000)
            }.toString()).asJsonObject,
            "泡沫", "邓紫棋", 253_000L, "泡沫"
        )
        assertNotNull(scoreBili("邓紫棋 泡沫 原版伴奏"))
        assertNull(scoreBili("邓紫棋 泡沫 伴奏 含鸟鸣声"))
        assertNull(scoreBili("邓紫棋 泡沫 含人声伴奏"))
        assertNull(scoreBili("邓紫棋 泡沫 伴奏", desc = "带人声残留，介意勿拍"))

        // 酷狗伴奏打分器同步拦截
        val kg = KugouSource { _, _ -> "{}" }
        fun kgScore(title: String): Int? = kg.kugouAccompCandidateScore(
            KugouSource.KgSearchItem("abcdef0123456789", title, "邓紫棋", "", 253L, 0, "", ""),
            "泡沫", "邓紫棋", 253_000L, "泡沫"
        )
        assertNotNull(kgScore("泡沫 原版伴奏"))
        assertNull(kgScore("泡沫 原版伴奏（含鸟鸣声）"))
        assertNull(kgScore("泡沫 含人声伴奏"))
        assertNull(kgScore("泡沫 带原唱 微原声伴奏"))
    }

    @Test
    fun liveAccompanimentRejectedForStudioTargetRound3() {
        // 第 3 轮实测：光年之外（录音室版）被配到 196s 的「光年之外 (Live|伴奏)」Live 合唱伴奏
        val kg = KugouSource { _, _ -> "{}" }
        fun score(title: String, targetVer: String, durSec: Long = 235L): Int? = kg.kugouAccompCandidateScore(
            KugouSource.KgSearchItem("abcdef0123456789", title, "邓紫棋", "", durSec, 0, title, ""),
            "光年之外", "邓紫棋", 235_000L, targetVer
        )
        assertNotNull(score("光年之外 (伴奏)", "光年之外"))
        assertNull(score("光年之外 (Live|伴奏)", "光年之外"))
        assertNull(score("光年之外 Live 伴奏", "光年之外"))
        // 目标本身是 Live 版本时，Live 伴奏仍可入选
        assertNotNull(score("光年之外 (Live|伴奏)", "光年之外 Live 中国好声音"))
    }

    @Test
    fun lyricScopeAndCachePrefixesBumpedAndResolverIgnoresPersistedBlocklist() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        AccompanimentBlocklist.clearAll(ctx)
        // 清一次升级标记位，模拟刚覆盖安装 2.2.19 的设备
        ctx.getSharedPreferences("ldktv_cleanup_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("cleared_v2219_legacy_blacklist", false).commit()
        AccompanimentBlocklist.blockKey(ctx, "bilibili:BV_LEGACY_AD")
        assertTrue("bilibili:BV_LEGACY_AD" in AccompanimentBlocklist.blockedKeys(ctx))

        TrackResolver.clearLegacyBlocklistOnce(ctx)
        assertFalse("2.2.19 首次解析前应清掉旧版本误拉黑的持久黑名单", "bilibili:BV_LEGACY_AD" in AccompanimentBlocklist.blockedKeys(ctx))
        AccompanimentBlocklist.clearAll(ctx)
    }

    @Test
    fun preciseCharPixelWidthUsesPerCharAdvancesNotLinearLineRatio() {
        val view = LyricsView(ApplicationProvider.getApplicationContext())
        // 4 个字宽分别为 10, 20, 30, 40 像素（总宽 100）：累计宽 [0,10,30,60,100]
        val cum = floatArrayOf(0f, 10f, 30f, 60f, 100f)
        // 第 2 个字（下标 1，宽 20px）唱到一半：x 应落在 10 + 0.5*20 = 20px，而不是线性比例的 25px
        val w = view.fillWidthForProgress(cum, 4, progress = 0.375f, totalWidth = 100f)
        assertEquals(20f, w, 0.01f)
        assertEquals(0f, view.fillWidthForProgress(cum, 4, 0f, 100f), 0.01f)
        assertEquals(100f, view.fillWidthForProgress(cum, 4, 1f, 100f), 0.01f)
    }
}
