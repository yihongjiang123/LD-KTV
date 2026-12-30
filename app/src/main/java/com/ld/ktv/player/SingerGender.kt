package com.ld.ktv.player

import android.graphics.Color
import com.ld.ktv.source.LyricLine

/**
 * 歌词渐变配色策略（零网络请求、零延迟，全部本地确定判定）：
 *  - 男歌手独唱：深蓝色渐变；
 *  - 女歌手独唱：粉色渐变；
 *  - 男女对唱：男声句深蓝、女声句红色渐变（角色来自行首 男:/女: 标签，或歌手名多艺人分隔）；
 *  - 未知性别且非对唱：保持原紫蓝色，不乱猜。
 */
object SingerGender {

    const val MODE_UNKNOWN = 0
    const val MODE_MALE_SOLO = 1
    const val MODE_FEMALE_SOLO = 2
    const val MODE_DUET = 3

    val COLOR_DEFAULT: Int = Color.parseColor("#6E5BE8")
    val COLOR_MALE: Int = Color.parseColor("#1E88E5")
    val COLOR_FEMALE_SOLO: Int = Color.parseColor("#FF7EB6")
    val COLOR_DUET_FEMALE: Int = Color.parseColor("#FF3B4E")

    private val ARTIST_SPLIT = Regex("""[/、,&＆,，|]+""")
    private val NORM = Regex("""[\s·・•\p{Punct}]+""")

    private val FEMALE_NAMES = setOf(
        "蔡依林", "邓紫棋", "王菲", "那英", "孙燕姿", "梁静茹", "张惠妹", "张韶涵", "张靓颖", "李宇春",
        "周笔畅", "谭维维", "郁可唯", "张靓颖", "王心凌", "田馥甄", "陈嘉桦", "任家萱", "刘惜君", "黄丽玲",
        "alin", "容祖儿", "杨千嬅", "Twins", "蔡卓妍", "钟欣潼", "薛凯琪", "卫兰", "陈慧琳", "郑秀文",
        "萧亚轩", "范玮琪", "郭静", "戴佩妮", "蔡健雅", "莫文蔚", "林忆莲", "陈绮贞", "张碧晨", "单依纯",
        "黄霄雲", "希林娜依高", "吉克隽逸", "尚雯婕", "谭晶", "韩红", "毛阿敏", "那英", "梅艳芳", "陈慧娴",
        "叶倩文", "林忆莲", "彭羚", "许茹芸", "孟庭苇", "陈淑桦", "齐豫", "潘越云", "蔡琴", "甄妮",
        "邓丽君", "徐佳莹", "A-Lin", "李佳薇", "丁当", "温岚", "弦子", "郭美美", "阿桑", "本兮",
        "林忆莲"
    ).map { it.lowercase().replace(NORM, "") }.toSet()

    private val MALE_NAMES = setOf(
        "林俊杰", "周杰伦", "陈奕迅", "薛之谦", "张杰", "华晨宇", "王力宏", "陶喆", "汪峰", "许嵩",
        "李荣浩", "毛不易", "周深", "张敬轩", "张学友", "刘德华", "郭富城", "黎明", "谢霆锋", "陈冠希",
        "五月天", "阿信", "信", "萧敬腾", "杨宗纬", "林宥嘉", "方大同", "胡夏", "汪苏泷", "徐良",
        "后弦", "许巍", "朴树", "李健", "刀郎", "伍佰", "任贤齐", "周华健", "张信哲", "游鸿明",
        "陈晓东", "光良", "品冠", "无印良品", "飞轮海", "吴尊", "炎亚纶", "汪东城", "辰亦儒", "韩庚",
        "鹿晗", "张艺兴", "吴亦凡", "黄子韬", "蔡徐坤", "刘宇宁", "摩登兄弟", "王赫野", "海来阿木", "杨坤",
        "沙宝亮", "孙楠", "韩磊", "屠洪刚", "腾格尔", "刘欢", "费玉清", "齐秦", "童安格", "姜育恒",
        "王杰", "张宇", "巫启贤", "陈百强", "张国荣", "谭咏麟", "李克勤", "林子祥", "罗文", "郑少秋",
        "Beyond", "黄家驹", "黄贯中", "阿杜", "刀郎", "阿杜", "杨坤", "满江", "胡彦斌", "苏醒"
    ).map { it.lowercase().replace(NORM, "") }.toSet()

    /** 渐变两端颜色：起始深饱和色 → 走秒前沿亮色，兼顾深蓝质感与暗背景可读性。 */
    fun gradientColorsForLine(mode: Int, lineRole: Char): Pair<Int, Int> = when (colorForLine(mode, lineRole)) {
        COLOR_MALE -> Color.parseColor("#1565C0") to Color.parseColor("#42A5F5")
        COLOR_FEMALE_SOLO -> Color.parseColor("#FF69B4") to Color.parseColor("#FFD1E8")
        COLOR_DUET_FEMALE -> Color.parseColor("#D32F2F") to Color.parseColor("#FF6B6B")
        else -> COLOR_DEFAULT to Color.parseColor("#9B8CFF")
    }

    fun colorForLine(mode: Int, lineRole: Char): Int = when (mode) {
        MODE_DUET -> if (lineRole == 'F') COLOR_DUET_FEMALE else COLOR_MALE
        MODE_MALE_SOLO -> COLOR_MALE
        MODE_FEMALE_SOLO -> COLOR_FEMALE_SOLO
        else -> COLOR_DEFAULT
    }

    fun modeFor(singerRaw: String?, titleRaw: String?, lines: List<LyricLine>): Int {
        // 1. 歌词内存在 男:/女: 角色标签 → 男女对唱（最高优先级，逐句精准）
        if (lines.any { it.role == 'M' || it.role == 'F' }) return MODE_DUET

        val singer = singerRaw.orEmpty().trim()
        val title = titleRaw.orEmpty()
        // 2. 歌手名多艺人并列（如 A/B、A& B、A、B）→ 男女对唱配色（男蓝女红）
        val tokens = singer.split(ARTIST_SPLIT).map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (tokens.size >= 2) return MODE_DUET

        // 3. 标题明确写男声/女声版提示
        if (Regex("女声|女生版|女版|少女音").containsMatchIn(title)) return MODE_FEMALE_SOLO
        if (Regex("男声|男生版|男版|男嗓").containsMatchIn(title)) return MODE_MALE_SOLO

        // 4. 内置主流歌手词库匹配（先女后男无冲突，全名子串包含）
        val whole = singer.lowercase().replace(NORM, "")
        val candidates = (tokens + listOf(whole)).map { it.lowercase().replace(NORM, "") }.filter { it.length >= 2 }
        for (c in candidates) {
            if (FEMALE_NAMES.any { it.length >= 2 && (c == it || c.contains(it)) }) return MODE_FEMALE_SOLO
            if (MALE_NAMES.any { it.length >= 2 && (c == it || c.contains(it)) }) return MODE_MALE_SOLO
        }
        return MODE_UNKNOWN
    }
}
