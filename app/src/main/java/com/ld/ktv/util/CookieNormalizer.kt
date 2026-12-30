package com.ld.ktv.util

/**
 * Cookie 规范化：把用户从电脑浏览器各种姿势复制来的 Cookie 统一解析成
 * 标准 "k=v; k2=v2" 形式，同名键保留最后一次出现的值。
 *
 * 支持的输入形态：
 *  1. 请求头整串：k1=v1; k2=v2; k3=v3
 *  2. 带 "Cookie:" 前缀的请求头：Cookie: k1=v1; k2=v2
 *  3. DevTools → Application → Cookies 全选复制（一行一条、Tab 分隔）
 *  4. 一行一条的 k=v（无分号）
 *  5. 整段被引号（英文/中文）包住
 */
object CookieNormalizer {

    fun normalize(raw: String): String {
        var text = raw.trim().replace("\uFEFF", "")
        if (text.isBlank()) return ""

        // 剥掉 "Cookie:" 请求头前缀（可能出现在整串开头）
        val m = Regex("(?i)^\\s*cookie\\s*:").find(text)
        if (m != null) text = text.substring(m.value.length).trim()

        // 剥掉整段包裹引号
        if (text.length >= 2) {
            val f = text.first()
            val l = text.last()
            if ((f == '"' && l == '"') || (f == '“' && l == '”') || (f == '\'' && l == '\'')) {
                text = text.substring(1, text.length - 1).trim()
            }
        }
        if (text.isBlank()) return ""

        val pairs = linkedMapOf<String, String>()
        val lines = text.split('\n', '\r')
        for (line0 in lines) {
            val line = line0.trim()
            if (line.isEmpty()) continue
            when {
                // 标准整串：一行里带分号
                line.contains(';') -> {
                    for (seg in line.split(';')) {
                        val s = seg.trim()
                        if (s.isEmpty()) continue
                        val i = s.indexOf('=')
                        if (i <= 0) continue
                        val k = s.substring(0, i).trim()
                        val v = s.substring(i + 1).trim().trim('"')
                        if (k.isNotEmpty() && v.isNotEmpty()) pairs[k] = v
                    }
                }
                // 一行一条 k=v
                line.contains('=') && !line.contains('\t') -> {
                    val i = line.indexOf('=')
                    val k = line.substring(0, i).trim()
                    val v = line.substring(i + 1).trim().trim('"')
                    if (k.isNotEmpty() && v.isNotEmpty()) pairs[k] = v
                }
                // DevTools 表格复制：k<TAB>v[<TAB>domain<TAB>path...]（只取前两列，避免把 Domain/Path 粘进值里）
                line.contains('\t') -> {
                    val parts = line.split('\t').map { it.trim() }
                    if (parts.size >= 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                        pairs[parts[0]] = parts[1].trim('"')
                    }
                }
            }
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 取指定键的值（大小写不敏感）。 */
    fun valueOf(cookie: String, key: String): String? =
        cookie.split(";").map { it.trim() }
            .firstOrNull { it.substringBefore('=').equals(key, ignoreCase = true) && it.contains('=') }
            ?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() }

    fun hasAny(cookie: String, vararg keys: String): Boolean = keys.any { valueOf(cookie, it) != null }

    /** 列出 Cookie 里出现过的键名（去重、小写），仅用于失败时回显，不回显值。 */
    fun keys(cookie: String): List<String> =
        cookie.split(";").map { it.trim().substringBefore('=').trim() }
            .filter { it.isNotEmpty() }
            .map { it.lowercase() }
            .distinct()
}
