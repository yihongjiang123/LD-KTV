package com.ld.ktv

import com.ld.ktv.source.AccompanimentAdFilter
import org.junit.Assert.*
import org.junit.Test

/** 用户实测反馈的 4 个卖伴奏口播广告 UP 主封禁测试（2.2.20）。 */
class BannedAdUp2220Test {

    private val four = listOf(
        Triple("442995591", "伴奏珈2929589162", "A Lin 天若有情 高品质 伴奏"),
        Triple("1991018995", "精品音源伴奏制作", "卓尕拉毛 - 仁慈的雪儿 伴奏(5D音质)"),
        Triple("3546978606647967", "零七音乐伴奏", "静静的看你 - 萧亚轩_高质量 和声伴奏"),
        Triple("333687353", "音乐视频伴奏", "许嵩-天龙八部之宿敌-z和声伴奏"),
        Triple("3706934565800786", "山丘音乐伴奏", "张杰 - 月亮之上 时光音乐会_高质量 和声伴奏"),
        Triple("1303880905", "伴奏交给2929589162", "月亮之上（张杰带和声原版伴奏）"),
        Triple("1806655939", "百度一下伴奏之家", "张杰 月亮之上伴奏")
    )

    @Test
    fun bannedByUidEvenWithCleanTitleDescAndDifferentAlias() {
        for ((mid, _, cleanTitle) in four) {
            assertTrue("mid=$mid 应被封禁", AccompanimentAdFilter.isAdBiliCandidate(cleanTitle, "某个普通UP名", "", "伴奏", mid))
            assertTrue("字符串 mid=$mid 应被封禁", AccompanimentAdFilter.isBannedBiliUp(" $mid ", null))
        }
    }

    @Test
    fun bannedByExactUnameWhenMidMissingOrRenamedAlias() {
        for ((_, uname, cleanTitle) in four) {
            assertTrue("昵称 $uname 应被封禁", AccompanimentAdFilter.isAdBiliCandidate(cleanTitle, uname, "", "伴奏", ""))
            assertTrue(AccompanimentAdFilter.isAdAuthor(uname))
        }
    }

    @Test
    fun bareQqInAuthorNameAndAdContactTokensAreRejected() {
        assertTrue(AccompanimentAdFilter.isAdAuthor("伴奏珈9999999999"))
        assertTrue(AccompanimentAdFilter.isAdAuthor("某伴奏8888888888"))
        assertTrue(AccompanimentAdFilter.isAdDescription("伴奏联系 M_733139 获取"))
        assertTrue(AccompanimentAdFilter.isAdDescription("音乐视频伴奏❤️bzmp34"))
        assertTrue(AccompanimentAdFilter.isAdDescription("V同Q 1063885343"))
        assertTrue(AccompanimentAdFilter.isAdDescription("音乐伴奏联系:1063885343（VX,QQ同步）"))
        assertTrue(AccompanimentAdFilter.isAdDescription("承接伴奏制作，有需要请联系"))
        assertTrue(AccompanimentAdFilter.isAdAuthor("百度一下伴奏之家"))
    }

    @Test
    fun normalAuthorsNotHarmed() {
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("孙燕姿-我怀念的（伴奏）", "伴奏丫头", "-", "歌词,伴奏"))
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("刘若英《后来》高品质立体声原版伴奏", "霞起雲飛音樂", "视频来源网络，音频自制", "伴奏"))
        assertFalse(AccompanimentAdFilter.isBannedBiliUp("65580211", "霞起雲飛音樂"))
        assertFalse(AccompanimentAdFilter.isAdAuthor("音乐视频小制作"))
    }
}
