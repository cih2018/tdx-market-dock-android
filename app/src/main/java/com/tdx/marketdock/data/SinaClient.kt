package com.tdx.marketdock.data

import com.google.gson.JsonParser
import com.tdx.marketdock.model.Bar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 实时行情（只用于显示点数/涨跌幅，不参与 15m 信号判定） */
data class LiveQuote(
    val close: Double,
    val prevClose: Double?,
    val open: Double?,
    val date: String,
    val time: String,
    val name: String = "",   // 字段 0：股票名称（自选股显示用，指数可为空）
)

/**
 * 新浪公开 15m K 线取数 —— 与桌面 market_collector.fetch_bars 同源同参。
 * 主源纯 JSON，备用 JSONP；失败按指数退避重试。
 */
object SinaClient {
    private const val URL_JSON = "https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/CN_MarketData.getKLineData"
    private const val URL_JSONP = "https://quotes.sina.cn/cn/api/jsonp_v2.php/var%20_t=/CN_MarketDataService.getKLineData"
    private const val MIN_BARS = 120

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun fetchBars(code: String, period: Int = 15, retries: Int = 2): List<Bar> = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        for (attempt in 0..retries) {
            for ((url, jsonp) in listOf(URL_JSON to false, URL_JSONP to true)) {
                try {
                    return@withContext fetchSource(url, code, period, jsonp)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (attempt < retries) {
                // 退避：10s * 3^attempt（与桌面一致），协程可取消
                kotlinx.coroutines.delay((10L * Math.pow(3.0, attempt.toDouble())).toLong() * 1000L)
            }
        }
        throw lastError ?: RuntimeException("$code 取数失败")
    }

    /** 新浪实时行情：字段 0名称 1今开 2昨收 3当前价 4最高 5最低 ... 30日期 31时间。
     *  失败返回空 map，显示层自动回退到已完成 bar 的 close/prev_close。 */
    suspend fun fetchRealtime(codes: List<String>): Map<String, LiveQuote> = withContext(Dispatchers.IO) {
        if (codes.isEmpty()) return@withContext emptyMap()
        val req = Request.Builder()
            .url("https://hq.sinajs.cn/list=" + codes.joinToString(","))
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://finance.sina.com.cn/")
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyMap()
                val bytes = resp.body?.bytes() ?: return@withContext emptyMap()
                val txt = String(bytes, java.nio.charset.Charset.forName("GBK"))
                val out = mutableMapOf<String, LiveQuote>()
                val re = Regex("""hq_str_([a-z]{2}\d{6})="([^"]*)"""")
                for (m in re.findAll(txt)) {
                    val code = m.groupValues[1]
                    val f = m.groupValues[2].split(",")
                    if (f.size < 6) continue
                    fun num(i: Int): Double? = try {
                        val v = f[i].toDouble()
                        if (v > 0 && v.isFinite()) v else null
                    } catch (_: Exception) { null }
                    val cur = num(3) ?: num(1) ?: continue
                    out[code] = LiveQuote(cur, num(2), num(1),
                        f.getOrNull(30) ?: "", f.getOrNull(31) ?: "",
                        f.getOrNull(0)?.trim() ?: "")
                }
                return@withContext out
            }
        } catch (_: Exception) {
            return@withContext emptyMap()
        }
    }

    private fun fetchSource(url: String, code: String, period: Int, jsonp: Boolean): List<Bar> {
        val scale = if (period == 5) "5" else "15"
        val httpUrl = "$url?symbol=$code&scale=$scale&ma=no&datalen=600"
        val req = Request.Builder()
            .url(httpUrl)
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://finance.sina.com.cn/")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw RuntimeException("空响应")
            val json = if (jsonp) {
                val l = body.indexOf('(')
                val r = body.lastIndexOf(')')
                if (l < 0 || r <= l) throw RuntimeException("jsonp 格式异常")
                body.substring(l + 1, r)
            } else body

            val arr = JsonParser.parseString(json).asJsonArray
            if (arr.size() < MIN_BARS) throw RuntimeException("K线不足 $MIN_BARS 根，实际 ${arr.size()}")
            return arr.map { el ->
                val o = el.asJsonObject
                Bar(
                    day = o.get("day").asString,
                    open = o.get("open").asDouble,
                    high = o.get("high").asDouble,
                    low = o.get("low").asDouble,
                    close = o.get("close").asDouble,
                    volume = try { o.get("volume").asDouble } catch (_: Exception) { 0.0 },
                )
            }
        }
    }

    /** 已完成 bar：day <= now（新浪 day 是 bar 结束时间） */
    fun completedBars(rows: List<Bar>, nowMs: Long = System.currentTimeMillis()): List<Bar> {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
        val now = nowMs / 1000L * 1000L // 秒级对齐
        return rows.filter { bar ->
            try { fmt.parse(bar.day)!!.time <= now } catch (_: Exception) { false }
        }
    }

    /** 取 day 严格大于 afterDay 的最早一根 open（下一根开盘价确认用） */
    fun nextBarOpen(rows: List<Bar>, afterDay: String): Double? {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
        val target = try { fmt.parse(afterDay)?.time ?: return null } catch (_: Exception) { return null }
        for (r in rows) {
            val t = try { fmt.parse(r.day)?.time ?: continue } catch (_: Exception) { continue }
            if (t > target) {
                return if (r.open > 0) r.open else null
            }
        }
        return null
    }
}
