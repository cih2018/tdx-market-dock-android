package com.tdx.marketdock.engine

import com.tdx.marketdock.data.SinaClient
import com.tdx.marketdock.formula.TdxFormula
import com.tdx.marketdock.model.BlockCell
import com.tdx.marketdock.model.WatchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 自选股取数引擎 —— 与指数同一套指标（TdxFormula.compute 逐字共用），
 * 只读展示，不写 MarketEngine 状态机、不参与四指数共振/预警去重。
 *
 * 单股红绿口径（与四指数同语义，票数=1）：
 *   看多 = purple 上升沿（本根紫且前根不紫）→ bullish 红；
 *   看空 = no_yellow 上升沿（本根无黄且前根有黄）→ bearish 绿；
 *   方向交替门控：同方向只首次标色，反转后才重新允许。
 * 与四指数的差别仅在"共振票数"退化为单股自身（1/1），上升沿与门控逐字一致。
 */
class WatchlistEngine {

    /** 采集全部自选股；单只失败降级为带 error 的占位项，不影响其他。 */
    suspend fun collect(codes: List<String>): List<WatchItem> = withContext(Dispatchers.IO) {
        if (codes.isEmpty()) return@withContext emptyList()
        // 实时行情一次批量取（名称 + 现价 + 昨收），失败返回空 map 后回退 bar 收盘价
        val quotes = try { SinaClient.fetchRealtime(codes) } catch (_: Exception) { emptyMap() }
        codes.map { code ->
            try {
                val bars = SinaClient.completedBars(SinaClient.fetchBars(code, 15, retries = 0))
                if (bars.size < 40) throw RuntimeException("K线不足 ${bars.size} 根")
                val res = TdxFormula.compute(bars)
                val idx = bars.lastIndex
                val hist = colorHistory(res, idx, MarketEngine.HISTORY_BARS).toMutableList()
                annotateSignals(hist, res, idx, MarketEngine.HISTORY_BARS)

                val q = quotes[code]
                WatchItem(
                    code = code,
                    name = q?.name?.takeIf { it.isNotBlank() } ?: code,
                    purple = TdxFormula.b(res.purple, idx),
                    yellow = TdxFormula.b(res.yellow, idx),
                    noYellow = TdxFormula.b(res.noYellow, idx),
                    close = res.close[idx].takeIf { it.isFinite() },
                    prevClose = prevDayClose(res.time, res.close, idx),
                    liveClose = q?.close,
                    livePrevClose = q?.prevClose ?: q?.open,
                    history = hist,
                    barTime = res.time.getOrNull(idx) ?: "",
                )
            } catch (e: Exception) {
                val q = quotes[code]
                WatchItem(
                    code = code,
                    name = q?.name?.takeIf { it.isNotBlank() } ?: code,
                    liveClose = q?.close,
                    livePrevClose = q?.prevClose ?: q?.open,
                    error = e.message ?: "取数失败",
                )
            }
        }
    }

    /** 取当前 bar 及前 n-1 根的历史色块（时间升序，末尾=当前 bar）。 */
    private fun colorHistory(res: TdxFormula.ComputeResult, idx: Int, n: Int): List<BlockCell> {
        val start = maxOf(0, idx - n + 1)
        return (start..idx).map { i ->
            BlockCell(TdxFormula.b(res.purple, i), TdxFormula.b(res.yellow, i))
        }
    }

    /**
     * 逐根标注单股触发方向（写进 hist[j].signal）。
     * 票数退化为单股自身后，"共振全票上升沿"即：
     *   buyEdge  = purple[i]    && (i==0 || !purple[i-1])
     *   sellEdge = noYellow[i]  && (i==0 || !noYellow[i-1])
     * 方向交替门控 lastMarkedDirection 与四指数 annotateHistorySignals 一致。
     */
    private fun annotateSignals(
        hist: MutableList<BlockCell>,
        res: TdxFormula.ComputeResult,
        idx: Int,
        n: Int,
    ) {
        var lastMarkedDirection: String? = null
        val start = maxOf(0, idx - n + 1)
        for (j in hist.indices) {
            val i = start + j
            if (i < 0 || i >= res.time.size) continue
            val buyEdge = TdxFormula.b(res.purple, i) && (i == 0 || !TdxFormula.b(res.purple, i - 1))
            val sellEdge = TdxFormula.b(res.noYellow, i) && (i == 0 || !TdxFormula.b(res.noYellow, i - 1))
            val sig = when {
                buyEdge && lastMarkedDirection != "bullish" -> "bullish"
                sellEdge && lastMarkedDirection != "bearish" -> "bearish"
                else -> null
            }
            if (sig != null) lastMarkedDirection = sig
            hist[j] = hist[j].copy(signal = sig)
        }
    }

    /** 上一交易日最后一根已完成 bar 的收盘价（昨收，点数着色用）。 */
    private fun prevDayClose(times: List<String>, closes: DoubleArray, idx: Int): Double? {
        if (idx <= 0 || idx >= times.size) return null
        val curDay = times[idx].take(10)
        for (j in idx - 1 downTo 0) {
            if (times[j].take(10) < curDay) {
                val v = closes[j]
                return if (v.isFinite()) v else null
            }
        }
        return null
    }
}
