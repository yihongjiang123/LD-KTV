package com.ld.ktv.source

import java.util.Locale

/**
 * 伴奏广告/引流严筛（纯函数，四家音源统一调用）：
 *  - 剔除标题/标签/专辑里带 U盘定制、微信/QQ 引流、网店店铺、wo99/伴奏网水印、视频素材背景等推广特征；
 *  - 剔除 UP 主/上传者为「伴奏看简介、车载音乐U盘、卖伴奏、视频素材」等推广号；
 *  - 剔除简介含「付费私信、看简介获取、加群、公众号引流、联系方式」等带货引导的条目；
 *  - 剔除取链 URL 中明显的广告/试听片段路径。
 * 不做宽词误伤：不使用「推广曲」「音乐」「传媒」等正常歌曲可能带有的词作为单独封禁理由。
 */
object AccompanimentAdFilter {

    private val COMMON_BAN = listOf(
        "广告", "u盘", "优盘", "usb盘", "定制u盘", "移动硬盘",
        "微信", "wechat", "加微", "v信", "薇信",
        "扣扣", "qq群", "qq号", "qq:", "qq：", "q群",
        "淘宝", "天猫", "拼多多", "闲鱼", "网店", "店铺", "橱窗", "小黄车", "微店",
        "招商", "加盟", "招代理", "代理费",
        "wo99", "久久伴奏", "伴奏网", "久久音乐网",
        "伴奏定制", "定制伴奏服务",
        "视频素材", "背景素材", "led背景", "素材定制", "大屏素材", "屏幕素材",
        "led动画素材", "舞台大屏幕", "mp4舞台", "动画素材", "大屏背景", "动态背景",
        "有偿", "绿泡", "dy号",
        "bzmp34", "m_733139", "2929589162", "1063885343",
        "伴奏之家", "音乐伴奏联系", "伴奏联系", "承接伴奏制作"
    )

    private val DESC_BAN = listOf(
        "付费提供", "付费获取", "付费定制", "付费完整", "购买完整", "完整版购买", "购买请",
        "下单", "拍前", "拍下", "联系客服", "私信联系", "私信获取", "私信购买", "私聊获取",
        "看简介", "加群", "群号", "群:", "群：", "q群",
        "公众号", "加q", "加v", "联系v", "联系电话", "手机号", "咨询热线", "来电",
        "批发", "货源", "诚招", "包月下载",
        "无水印", "出售", "定做伴奏", "定制音频", "承接伴奏", "制作联系", "微信同号", "电话同号",
        "获取完整伴奏", "购买伴奏", "伴奏出售"
    )

    private val AUTHOR_BAN = listOf(
        "u盘", "优盘", "车载音乐", "伴奏定制", "定制伴奏", "卖伴奏", "伴奏批发",
        "视频素材", "素材定制", "动态谱", "乐谱", "简谱", "广告", "看简介", "淘宝",
        "账号已注销", "绿泡", "有偿定制"
    )

    private val PART_AD_BAN = listOf("广告", "推广", "宣传片", "片头广告", "贴片", "引流", "试听版广告")

    private val MOBILE_RE = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val QQ_RE = Regex("""(?i)(?:qq|扣扣)\s*[:：\-]?\s*\d{5,12}""")
    private val WECHAT_ID_RE = Regex("""(?i)(?:vx|wx|v信|wechat)\s*[:：\-]\s*[a-z0-9_\-]{5,20}""")
    private val WECHAT_BARE_RE = Regex("""(?i)\b(?:vx|wx)[a-z]*\d{5,}\b""")
    private val AUTHOR_CONTACT_RE = Regex("""(?i)(?:vx|wx|v信|威信|绿泡|qq)\s*[:：\-]?\s*[a-z0-9_\-]{5,20}|v星\s*[a-z0-9_\-]{3,20}""")
    private val COMMENT_CONTACT_RE = Regex("""(?i)(?:加\s*[vV微薇]|vx|wx|威信|v信|绿泡)\s*[:：\-—]?\s*[a-z0-9_\-]{4,20}""")
    private val PRICE_RE = Regex("""(?i)\d+(?:\.\d+)?\s*(?:元|rmb|块)\s*(?:/|一|每|包|首|条)""")

    // 置顶/热评专用引流词：避开「看简介自取」「免费网盘分享」「歌词含来电二字」等正常分享评论
    private val COMMENT_AD_BAN = listOf(
        "有偿", "付费", "购买", "拍下", "下单", "淘宝", "闲鱼", "微信", "威信", "绿泡",
        "qq群", "q群", "群号", "手机号", "联系电话", "私信购买", "私信获取", "私聊", "出售伴奏", "定制伴奏"
    )

    // 用户明确不要的鸟声/自然音效版伴奏，以及人声/原声没消干净的伴奏特征
    private val SOUND_EFFECT_BAN = listOf(
        "鸟鸣声", "鸟叫声", "鸟叫版", "鸟鸣版", "鸟声版", "带鸟鸣", "带鸟叫", "有鸟鸣", "有鸟叫",
        "白噪音", "环境音效", "自然音效", "自然白噪", "环境音版", "鸟啭", "鸟啼声"
    )
    private val VOCAL_RESIDUE_BAN = listOf(
        "含人声", "带人声", "有人声", "留人声", "人声残留", "原声残留", "人声未消",
        "半伴奏", "半消音", "残留人声", "人声伴奏", "未消干净", "人声没消"
    )

    /**
     * 伴奏非广告但听感不合格拒选：鸟叫/白噪音/环境音效版，或带人声/原声残留。
     * baseName（歌名本体）先从标题中剔除，避免《鸟鸣》《白噪音》等歌名本身含这些词被误杀；
     * 「无人声」不含「有人声/含人声/带人声」子串，纯伴奏/无和声正常版本不受影响。
     */
    fun isUnwantedSound(vararg parts: String?, baseName: String = ""): Boolean {
        val raw = parts.filterNotNull().joinToString(" ").lowercase(Locale.ROOT)
        if (raw.isBlank()) return false
        val lower = if (baseName.isNotBlank()) raw.replace(baseName.lowercase(Locale.ROOT), " ") else raw
        if (SOUND_EFFECT_BAN.any { lower.contains(it) }) return true
        // 未识别完整短语的独立「鸟声」标记（如「伴奏 鸟声」），歌名本体已剔除
        if (Regex("""(^|[\s（(\[【,，、_-])鸟声($|[\s）)\]】,，、_-])""").containsMatchIn(lower)) return true
        if (VOCAL_RESIDUE_BAN.any { lower.contains(it) }) return true
        return false
    }

    /** 标题/歌手/专辑/标签/分P名任一命中广告特征即判为广告候选。 */
    fun isAdText(vararg parts: String?): Boolean {
        val combined = parts.filterNotNull().joinToString(" ").trim()
        if (combined.isEmpty()) return false
        val lower = combined.lowercase(Locale.ROOT)
        if (COMMON_BAN.any { lower.contains(it) }) return true
        if (MOBILE_RE.containsMatchIn(combined)) return true
        if (BARE_QQ_AUTHOR_RE.containsMatchIn(lower)) return true
        if (QQ_RE.containsMatchIn(lower)) return true
        if (WECHAT_ID_RE.containsMatchIn(lower)) return true
        if (WECHAT_BARE_RE.containsMatchIn(lower)) return true
        return false
    }

    /** 用户实测反馈的 4 个卖伴奏夹带口播广告 UP 主的 B站 UID（mid），永久硬封，改名也无效。 */
    private val BANNED_BILI_MIDS = setOf(
        "442995591",          // 伴奏珈2929589162
        "1991018995",         // 精品音源伴奏制作
        "3546978606647967",   // 零七音乐伴奏
        "333687353",          // 音乐视频伴奏
        "3706934565800786",   // 山丘音乐伴奏（与零七同一 QQ 1063885343 的马甲号）
        "1303880905",         // 伴奏交给2929589162（与伴奏珈同一 QQ）
        "1806655939"          // 百度一下伴奏之家
    )

    private val BANNED_BILI_UNAMES = setOf(
        "伴奏珈2929589162", "精品音源伴奏制作", "零七音乐伴奏", "音乐视频伴奏",
        "山丘音乐伴奏", "伴奏交给2929589162", "百度一下伴奏之家"
    )
    // 昵称里直接带 10~12 位裸 QQ 号（无 qq 前缀也能识别），或「伴奏珈」系批量马甲号
    private val BARE_QQ_AUTHOR_RE = Regex("""(?<!\d)\d{10,12}(?!\d)""")

    fun isAdAuthor(author: String?): Boolean {
        val raw = author.orEmpty().trim()
        val a = raw.lowercase(Locale.ROOT)
        if (a.isEmpty()) return false
        if (a in BANNED_BILI_UNAMES || a.contains("伴奏珈") || BARE_QQ_AUTHOR_RE.containsMatchIn(a)) return true
        return AUTHOR_BAN.any { a.contains(it) } || MOBILE_RE.containsMatchIn(a) ||
            AUTHOR_CONTACT_RE.containsMatchIn(a) || QQ_RE.containsMatchIn(a) || WECHAT_ID_RE.containsMatchIn(a)
    }

    /** 按 B站 mid 或昵称判断是否属于被封禁的广告 UP 主。 */
    fun isBannedBiliUp(mid: String?, uname: String?): Boolean {
        val m = mid.orEmpty().trim().removeSuffix(".0")
        if (m.isNotEmpty() && m in BANNED_BILI_MIDS) return true
        return isAdAuthor(uname)
    }

    fun isAdDescription(desc: String?): Boolean {
        val d = desc.orEmpty().trim().lowercase(Locale.ROOT)
        if (d.isEmpty() || d == "-") return false
        return COMMON_BAN.any { d.contains(it) } ||
            DESC_BAN.any { d.contains(it) } ||
            MOBILE_RE.containsMatchIn(d) ||
            QQ_RE.containsMatchIn(d) ||
            WECHAT_ID_RE.containsMatchIn(d) ||
            WECHAT_BARE_RE.containsMatchIn(d)
    }

    /** B 站伴奏候选一站式判断：标题 + 作者 + 简介 + 标签。 */
    fun isAdBiliCandidate(title: String, author: String, desc: String, tags: String, mid: String = ""): Boolean =
        isBannedBiliUp(mid, author) || isAdText(title, tags) || isAdAuthor(author) || isAdDescription(desc)

    /**
     * 判断置顶/热评是否属于卖伴奏/收费引流（免费网盘分享链接本身不判广告，防止误杀良心免费分享 UP 主）。
     */
    fun isAdComment(text: String?): Boolean {
        val t = text.orEmpty().trim()
        if (t.length < 4) return false
        val lower = t.lowercase(Locale.ROOT)
        if (COMMENT_AD_BAN.any { lower.contains(it) }) return true
        if (MOBILE_RE.containsMatchIn(t) || QQ_RE.containsMatchIn(lower)) return true
        if (WECHAT_ID_RE.containsMatchIn(lower) || COMMENT_CONTACT_RE.containsMatchIn(lower) || PRICE_RE.containsMatchIn(lower)) return true
        return false
    }

    /** 分 P 标题是否为广告分片。 */
    fun isAdPartName(part: String?): Boolean {
        val p = part.orEmpty().lowercase(Locale.ROOT)
        if (p.isBlank()) return false
        return PART_AD_BAN.any { p.contains(it) } || isAdText(part) || isUnwantedSound(part)
    }

    /** 音频流地址是否疑似广告或试听片段。 */
    fun isAdUrl(url: String?): Boolean {
        val u = url.orEmpty().substringBefore('#').lowercase(Locale.ROOT)
        if (u.isBlank()) return false
        return u.contains("/yp/clip/") || u.contains("/yp/preview/") ||
            u.contains("/ad/") || u.contains("/ads/") || u.contains("/advert") ||
            u.contains("ad_audio") || u.contains("audio_ad") || u.contains("/promo/") ||
            u.contains("is_ad=1") || u.contains("ad_type=") || u.contains("/trial/")
    }
}
