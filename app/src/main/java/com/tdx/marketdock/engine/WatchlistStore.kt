package com.tdx.marketdock.engine

import android.content.Context

/**
 * 自选股列表持久化：代码列表存 SharedPreferences，增删立即落盘，重启不丢。
 * 代码统一规范为新浪口径 sh/sz/bj + 6 位数字（如 sh600519）。
 * v25：支持股票 / ETF / LOF / 可转债 / 北交所；最多 3 个标的。
 */
class WatchlistStore(context: Context) {
    private val sp = context.getSharedPreferences("tdx_watchlist", Context.MODE_PRIVATE)

    companion object {
        private const val KEY = "codes"
        /** v25：自选股窗口固定 3 行，最多 3 个标的。 */
        const val MAX_ITEMS = 3
        // 首次启动的默认自选股：用户可自由增删
        private val DEFAULT_CODES = listOf("sh600519", "sz000001", "sz300750")

        /**
         * 纯 6 位数字 → 新浪市场前缀。v25 扩展覆盖基金与债券：
         *   沪市 sh：6/9（股票/沪B）、5（ETF/LOF 基金 50/51/52/56/58）、10/11（国债/可转债 110/111/113/118）
         *   深市 sz：0/3（股票/创业板）、2（深B）、12（可转债 123/127/128）、13（逆回购）、15/16/17/18（ETF/LOF 基金）
         *   北交所 bj：4/8（43/83/87）、920（新代码段）
         */
        private fun prefixOf(s: String): String? = when {
            s.startsWith("920") -> "bj"
            s[0] in "48" -> "bj"
            s[0] in "69" -> "sh"
            s[0] == '5' -> "sh"
            s[0] in "03" -> "sz"
            s[0] == '2' -> "sz"
            s[0] == '1' -> when (s.substring(0, 2)) {
                "10", "11" -> "sh"
                "12", "13", "15", "16", "17", "18" -> "sz"
                else -> null
            }
            else -> null
        }

        /**
         * 规范化用户输入：支持 600519 / sh600519 / 600519.SH / 510300(ETF)
         * / 113050(沪转债) / 123456(深转债) 等，返回 null 表示非法。
         */
        fun normalize(raw: String): String? {
            var s = raw.trim().lowercase()
            if (s.isEmpty()) return null
            // 去掉常见后缀
            s = s.replace(Regex("\\.(sh|sz|bj)$"), "")
            // 已有前缀
            val m = Regex("^(sh|sz|bj)(\\d{6})$").find(s)
            if (m != null) return m.groupValues[1] + m.groupValues[2]
            // 纯 6 位数字，按首位/前两位补前缀（v25：含 ETF/LOF/可转债/北交所）
            if (Regex("^\\d{6}$").matches(s)) {
                val p = prefixOf(s) ?: return null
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
        val code = normalize(rawCode) ?: return false to "代码格式不对，请输入 6 位数字或 sh510300 这种格式"
        val cur = codes.toMutableList()
        if (code in cur) return false to "$code 已在自选列表里了"
        if (cur.size >= MAX_ITEMS) return false to "最多只能加 $MAX_ITEMS 个标的"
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
