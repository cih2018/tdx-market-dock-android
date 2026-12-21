package com.tdx.marketdock.engine

import android.content.Context

/**
 * 自选股列表持久化：代码列表存 SharedPreferences，增删立即落盘，重启不丢。
 * 代码统一规范为新浪口径 sh/sz + 6 位数字（如 sh600519）。
 */
class WatchlistStore(context: Context) {
    private val sp = context.getSharedPreferences("tdx_watchlist", Context.MODE_PRIVATE)

    companion object {
        private const val KEY = "codes"
        const val MAX_ITEMS = 20
        // 首次启动的默认自选股：用户可自由增删
        private val DEFAULT_CODES = listOf("sh600519", "sz000001", "sz300750")

        /** 规范化用户输入：支持 600519 / sh600519 / 600519.SH 等，返回 null 表示非法。 */
        fun normalize(raw: String): String? {
            var s = raw.trim().lowercase()
            if (s.isEmpty()) return null
            // 去掉常见后缀
            s = s.replace(Regex("\\.(sh|sz|bj)$"), "")
            // 已有前缀
            val m = Regex("^(sh|sz|bj)(\\d{6})$").find(s)
            if (m != null) return m.groupValues[1] + m.groupValues[2]
            // 纯 6 位数字，按首位补前缀
            if (Regex("^\\d{6}$").matches(s)) {
                val p = when (s[0]) {
                    '6', '9' -> "sh"
                    '0', '3' -> "sz"
                    '4', '8' -> "bj"
                    else -> return null
                }
                return p + s
            }
            return null
        }
    }

    /** 当前自选股代码（首次启动返回默认列表）。 */
    var codes: List<String>
        get() {
            if (!sp.contains(KEY)) return DEFAULT_CODES
            val raw = sp.getString(KEY, "") ?: ""
            return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_ITEMS)
        }
        set(value) {
            sp.edit().putString(KEY, value.take(MAX_ITEMS).joinToString(",")).apply()
        }

    /** 添加一只，返回 (是否成功, 提示文案)。 */
    fun add(rawCode: String): Pair<Boolean, String> {
        val code = normalize(rawCode) ?: return false to "代码格式不对，请输入 6 位数字或 sh600519 这种格式"
        val cur = codes.toMutableList()
        if (code in cur) return false to "$code 已在自选股里了"
        if (cur.size >= MAX_ITEMS) return false to "最多只能加 $MAX_ITEMS 只自选股"
        cur.add(code)
        codes = cur
        return true to "已添加 $code"
    }

    /** 删除一只，返回 (是否成功, 提示文案)。 */
    fun remove(code: String): Pair<Boolean, String> {
        val cur = codes.toMutableList()
        if (code !in cur) return false to "$code 不在自选股里"
        cur.remove(code)
        codes = cur
        return true to "已删除 $code"
    }
}
