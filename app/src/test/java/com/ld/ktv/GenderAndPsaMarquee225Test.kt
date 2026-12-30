package com.ld.ktv

import android.graphics.Color
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.SingerGender
import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.LrcParser
import com.ld.ktv.ui.EndingVideoActivity
import com.ld.ktv.ui.MarqueeTextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GenderAndPsaMarquee225Test {

    @Test
    fun duetRolePrefixLinesAreNotBlockedAndRolesExtracted() {
        val raw = """
            [00:10.00]男:男声唱这一句
            [00:15.00]女：女声唱下一句
            [00:20.00]合唱不带角色句
            [00:25.00]男: 含书名号《不该出现》仍屏蔽
            [00:30.00]作词：某人
        """.trimIndent()
        val lines = LrcParser.parse(raw).lines
        assertEquals(3, lines.size)
        assertEquals("男声唱这一句", lines[0].text)
        assertEquals('M', lines[0].role)
        assertEquals("女声唱下一句", lines[1].text)
        assertEquals('F', lines[1].role)
        assertEquals(' ', lines[2].role)
        assertTrue(LrcParser.isSingable("男: 风到这里就是黏"))
        assertFalse(LrcParser.isSingable("男: 副标题：不该放行"))
    }

    @Test
    fun krcRolePrefixesGiveRoleAndCorrectProgressPositions() {
        val text = """
            [10000,2000]<0,500,0>男:<500,500,0>我<1000,500,0>们<1500,500,0>唱
            [20000,2000]<0,1000,0>女:一<1000,1000,0>起
        """.trimIndent()
        val ly = KugouKrc.parseText(text)!!
        assertEquals(2, ly.lines.size)
        assertEquals('M', ly.lines[0].role)
        assertEquals("我们唱", ly.lines[0].text)
        assertEquals('F', ly.lines[1].role)
        assertEquals("一起", ly.lines[1].text)
        // 第一字唱到一半（10000+750ms）→ 1.5 个角色外字符 / 3 个正文字符 = 0.5 位置的比例检查
        val p = LyricsFlow.progressForLine(ly.lines[0], 10_750L, 10_000L)
        assertTrue(p in 0.15f..0.45f)
    }

    @Test
    fun genderPaletteModesAndColorsMatchRequirement() {
        val blue = Color.parseColor("#1E88E5")
        val pink = Color.parseColor("#FF7EB6")
        val red = Color.parseColor("#FF3B4E")

        // 独唱男歌手
        val mMode = SingerGender.modeFor("林俊杰", "江南", emptyList())
        assertEquals(SingerGender.MODE_MALE_SOLO, mMode)
        assertEquals(blue, SingerGender.colorForLine(mMode, ' '))

        // 独唱女歌手
        val fMode = SingerGender.modeFor("蔡依林", "日不落", emptyList())
        assertEquals(SingerGender.MODE_FEMALE_SOLO, fMode)
        assertEquals(pink, SingerGender.colorForLine(fMode, ' '))

        // 男女对唱：靠 男:/女: 行标签
        val roleLines = listOf(
            com.ld.ktv.source.LyricLine(1000L, "男词", role = 'M'),
            com.ld.ktv.source.LyricLine(4000L, "女词", role = 'F')
        )
        val dMode = SingerGender.modeFor("林俊杰 / 蔡依林", "合唱", roleLines)
        assertEquals(SingerGender.MODE_DUET, dMode)
        assertEquals(blue, SingerGender.colorForLine(dMode, 'M'))
        assertEquals(red, SingerGender.colorForLine(dMode, 'F'))

        // 男女对唱：靠歌手分隔名
        assertEquals(SingerGender.MODE_DUET, SingerGender.modeFor("张学友、王菲", "约定", emptyList()))
        assertEquals(blue, SingerGender.colorForLine(SingerGender.MODE_DUET, 'M'))
        assertEquals(red, SingerGender.colorForLine(SingerGender.MODE_DUET, 'F'))

        // 未知歌手回落原色
        assertEquals(SingerGender.MODE_UNKNOWN, SingerGender.modeFor("未知独立乐队XYZ", "某歌", emptyList()))
    }

    @Test
    fun endingVideoPsaScreenHasTopMarqueeAboveVideoAndStillOnlyBackWorks() {
        val activity = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        val root = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
        val found = findMarquee(root)
        assertNotNull("公益广告播放页顶部必须有 MarqueeTextView 跑马灯", found)
        assertTrue(found!!.text.toString().contains("公益广告"))
        assertFalse(found.isFocusable)
        // 跑马灯在 root 中排在最后（z 序最高，压在视频上层）
        val parent = found.parent as ViewGroup
        assertEquals(parent.childCount - 1, parent.indexOfChild(found))
        // 返回键以外的键仍被吞掉
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))
    }

    private fun findMarquee(group: ViewGroup): MarqueeTextView? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is MarqueeTextView) return child
            if (child is ViewGroup) findMarquee(child)?.let { return it }
        }
        return null
    }
}
