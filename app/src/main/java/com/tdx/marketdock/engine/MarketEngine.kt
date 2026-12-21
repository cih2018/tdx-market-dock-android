package com.tdx.marketdock.engine

import com.tdx.marketdock.data.SinaClient
import com.tdx.marketdock.formula.TdxFormula
import com.tdx.marketdock.model.*
import kotlin.math.max
import kotlin.math.min

/**
 * 共振状态机 —— **逐字复刻** 桌面 market_collector.collect_once()。
 *
 * 硬约束（与桌面一致）：
 * 1. 共同 bar = 四指数最新已完成 bar 的最小值（容忍晚更新），按共同 bar 索引不截断重算
 * 2. bar 未变不推进防抖、不刷新 ts
 * 3. 防抖按 bar 计（miss_streak），不按轮询轮次计
 * 4. 开盘价二次确认：信号挂起 pending，下一根 open 验证 4/4 才确认 active
 * 5. 首帧建基线不推送；方向反转才预警
 * 6. 16 格 history 按共同 bar 对齐，紫优先显示
 */
class MarketEngine(private val store: StateStore) {

    companion object {
        val INDICES = listOf(
            "sh000001" to "上证指数",
            "sz399001" to "深证成指",
            "sz399006" to "创业板指",
            "sh000680" to "科创综指",
        )
        const val MIN_VOTES = 4
        const val RELEASE_BARS = 2
        const val HISTORY_BARS = 16
        const val MIN_BARS = 120
        const val CONFIRM_MAX_ROUNDS = 10
        const val CONFIRM_OPEN = true   // 与桌面 MARKET_CONFIRM_OPEN=1 默认一致

        /** 单指数原始状态（purple, yellow, noYellow, close） */
        data class Quartet(
            val purple: Boolean, val yellow: Boolean, val noYellow: Boolean,
            val close: Double, val prevClose: Double? = null,
            val liveClose: Double? = null, val livePrevClose: Double? = null,
        )
    }

    /** 一轮采集结果 */
    data class CollectResult(
        val snapshot: Snapshot?,
        val newAlert: String?,      // 本轮新触发的方向（bullish/bearish），null=无
        val error: String? = null,
    )

    /**
     * 只读最新快照（供前台面板渲染，不推进状态机、不消费 lastAlerted）。
     * 关键：前台与后台必须只有一个采集者，否则先跑的那个会把预警事件吃掉，
     * 导致后台服务看不到方向反转、不弹通知不响铃。
     */
    fun peekSnapshot(): Snapshot? = store.load().lastSnapshot

    suspend fun collectOnce(period: Int = 15): CollectResult {
        val state = store.load()
        var lastBar = state.lastBar
        val threshold = min(INDICES.size, max(1, MIN_VOTES))

        // 实时行情只供显示层；取数失败静默降级，不影响 15m 信号判定
        val liveQuotes = SinaClient.fetchRealtime(INDICES.map { it.first })

        // 1) 逐指数取数 + 全历史 compute（不截断）
        data class Series(val res: TdxFormula.ComputeResult, val raw: List<Bar>)
        val series = mutableMapOf<String, Series>()
        for ((code, name) in INDICES) {
            try {
                val raw = SinaClient.fetchBars(code, period)
                val rows = SinaClient.completedBars(raw)
                if (rows.size < MIN_BARS) throw RuntimeException("已完成 bar 不足 $MIN_BARS 根（${rows.size}）")
                series[code] = Series(TdxFormula.compute(rows), raw)
            } catch (e: Exception) {
                return CollectResult(null, null, "$name($code) 取数/计算失败：${e.message}")
            }
        }

        // 2) 共同 bar = 四指数最新已完成 bar 的最小值
        val commonBar = series.values.map { it.res.time.last() }.minOrNull()
            ?: return CollectResult(null, null, "无法确定共同 bar")
        val latestSet = series.values.map { it.res.time.last() }.toSet()

        // 3) 逐指数按共同 bar 索引，取状态与 16 格历史
        val perIndex = mutableMapOf<String, Triple<String, Boolean, Boolean>>() // code -> (bar, buy, sell)
        val rawStates = mutableMapOf<String, Quartet>() // purple, yellow, noYellow, close
        val histories = mutableMapOf<String, MutableList<BlockCell>>()
        val commonIdxByCode = mutableMapOf<String, Int>()  // code -> 共同 bar 下标（signal 标注用）

        for ((code, name) in INDICES) {
            val s = series[code]!!
            val idx = indexAtOrBefore(s.res.time, commonBar)
                ?: return CollectResult(null, null, "$name($code) 无法对齐共同 bar")
            commonIdxByCode[code] = idx
            val buy = TdxFormula.b(s.res.purple, idx)   // buy_key=purple
            val sell = TdxFormula.b(s.res.noYellow, idx) // sell_key=no_yellow (state 口径)
            perIndex[code] = Triple(s.res.time[idx], buy, sell)
            rawStates[code] = Quartet(
                TdxFormula.b(s.res.purple, idx),
                TdxFormula.b(s.res.yellow, idx),
                TdxFormula.b(s.res.noYellow, idx),
                s.res.close[idx],
                prevDayClose(s.res.time, s.res.close, idx),
                liveQuotes[code]?.close,
                liveQuotes[code]?.prevClose,
            )
            histories[code] = colorHistory(s.res, idx).toMutableList()
        }

        // 逐根历史 bar 标注客观共振触发方向（写进 cell.signal，随窗口滚动锁定颜色）
        val winTrigger = annotateHistorySignals(series.mapValues { it.value.res }, commonIdxByCode, threshold, histories)
        // 最近一次触发：本轮窗口有触发就更新（与红/绿格严格同步），否则沿用持久化值，
        // 触发格滚出 16 格窗口后仍能显示"最近一次触发"的时间。
        val lastSignal = winTrigger ?: state.lastSignal

        val buyVotes = perIndex.values.count { it.second }
        val sellVotes = perIndex.values.count { it.third }
        val curSignal = when {
            buyVotes >= threshold -> "bullish"
            sellVotes >= threshold -> "bearish"
            else -> null
        }

        var active = state.active ?: state.signal
        var missStreak = state.missStreak
        var pending = state.pending
        val firstRun = lastBar == null
        var confirmed = true
        var newAlert: String? = null

        // 4a) 先处理挂起信号（放在 bar 级去重之前）
        var confirmEvent = false
        pending?.let { p ->
            val rounds = p.rounds + 1
            val (passed, votes) = confirmOpenVotes(p, series.mapValues { it.value.raw }, threshold)
            if (passed) {
                active = p.signal
                missStreak = 0
                pending = null
                confirmEvent = true
            } else if (rounds >= CONFIRM_MAX_ROUNDS) {
                pending = null
                confirmEvent = true
            } else {
                pending = p.copy(rounds = rounds)
                confirmEvent = true
            }
        }

        // 4b) bar 未变：不推进防抖、不刷新 ts（确认状态变化仍落盘）
        if (lastBar == commonBar) {
            if (confirmEvent) {
                confirmed = (curSignal == null) || (curSignal == active)
                val snap = buildSnapshot(
                    commonBar, rawStates, buyVotes, sellVotes, threshold, active,
                    histories, confirmed, pending, period,
                    keepTs = state.lastSnapshot?.ts, lastSignal = lastSignal,
                )
                // active 反转确认 → 触发预警（只有方向真的变了才提示）
                if (active != null && active != store.lastAlerted) {
                    newAlert = active
                    store.lastAlerted = active
                }
                store.save(state.copy(active = active, signal = active, pending = pending,
                    missStreak = missStreak, lastSnapshot = snap, lastSignal = lastSignal))
                return CollectResult(snap, newAlert)
            }
            // 无确认事件：回写上次一致数据（保留旧 ts），不触发预警
            val snap = (state.lastSnapshot ?: buildSnapshot(
                commonBar, rawStates, buyVotes, sellVotes, threshold, active,
                histories, true, pending, period, keepTs = null, lastSignal = lastSignal,
            )).let { if (it.lastSignal == null && lastSignal != null) it.copy(lastSignal = lastSignal) else it }
            return CollectResult(snap, null)
        }

        // 4c) 新 bar：上一根 pending 过期作废
        if (pending != null && pending!!.bar != commonBar) pending = null

        if (firstRun) {
            active = curSignal
            missStreak = 0
        } else if (curSignal != null) {
            missStreak = 0
            if (CONFIRM_OPEN && curSignal != active && pending == null) {
                pending = PendingSignal(
                    signal = curSignal,
                    bar = commonBar,
                    closes = perIndex.mapValues { rawStates[it.key]!!.close },
                    rounds = 0,
                )
            } else if (!CONFIRM_OPEN) {
                active = curSignal
            }
        } else {
            missStreak += 1
            if (missStreak >= RELEASE_BARS) {
                active = null
                missStreak = 0
            }
        }

        // 5) 构造快照（ts 推进到当前）
        confirmed = !CONFIRM_OPEN || curSignal == null || curSignal == active
        val snap = buildSnapshot(
            commonBar, rawStates, buyVotes, sellVotes, threshold, active,
            histories, confirmed, pending, period, keepTs = null, lastSignal = lastSignal,
        )
        // 只有确认通过且 active 反转才预警（首帧基线不推送）
        if (!firstRun && active != null && active != store.lastAlerted) {
            newAlert = active
            store.lastAlerted = active
        }
        store.save(state.copy(
            lastBar = commonBar, active = active, signal = active,
            pending = pending, missStreak = missStreak, lastSnapshot = snap,
            lastSignal = lastSignal, failStreak = 0,
        ))
        return CollectResult(snap, newAlert)
    }

    /** 用四指数下一根 open 验证挂起信号 */
    private fun confirmOpenVotes(
        pending: PendingSignal,
        rawByCode: Map<String, List<Bar>>,
        threshold: Int,
    ): Pair<Boolean, Int> {
        var votes = 0
        for ((code, _name) in INDICES) {
            val op = SinaClient.nextBarOpen(rawByCode[code] ?: emptyList(), pending.bar)
            val ref = pending.closes[code]
            if (op != null && ref != null) {
                val ok = if (pending.signal == "bullish") op >= ref
                         else if (pending.signal == "bearish") op <= ref
                         else false
                if (ok) votes++
            }
        }
        return (votes >= threshold) to votes
    }

    /** 上一交易日最后一根已完成 bar 的收盘价（昨收，点数着色用）。
     *  times 升序、元素形如 'YYYY-MM-DD HH:MM:SS'；向前找首个日期 < 当前 bar 日期者。
     *  不足两天返回 null，显示层降级为白色。 */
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

    private fun indexAtOrBefore(times: List<String>, target: String): Int? {
        var idx: Int? = null
        for (i in times.indices) {
            if (times[i] <= target) idx = i else break
        }
        return idx
    }

    /** 取共同 bar 及前 n-1 根的历史色块，时间升序、末尾=当前 bar */
    private fun colorHistory(res: TdxFormula.ComputeResult, idx: Int, n: Int = HISTORY_BARS): List<BlockCell> {
        val start = max(0, idx - n + 1)
        return (start..idx).map { i ->
            BlockCell(TdxFormula.b(res.purple, i), TdxFormula.b(res.yellow, i))
        }
    }

    /**
     * 逐根历史 bar 标注"客观共振触发方向"signal（bullish/bearish/null）。
     * 与桌面 market_collector._annotate_history_signals / NAS 同名函数口径一致：
     * 看多=共振全票上升沿（用户 2026-12-21 口径）：本根买(purple)票>=threshold 且
     * 前一根买票<threshold 才 bullish(红)；前一根已达标（持续全紫）本根不标红、
     * signal 为 null，渲染自然落到紫色；窗口起点 j==0 视为触发（兼容旧行为）。
     * signal 是 bar 历史属性，随窗口滚动保持颜色，与轮询/确认/提示去重解耦。
     *
     * 【看空口径=noYellow 共振全票上升沿，与看多完全对称】用户 2026-12-21 确认：
     * 卖票用 noYellow（无黄柱状态，与桌面 sell_key=no_yellow 对齐），判定"共振全票
     * 上升沿"——本根 noYellow 票数>=threshold 且前一根票数<threshold 才 bearish(绿)；
     * 持续全无黄（前根已达标）不重复标绿，signal=null，渲染维持原色；窗口起点
     * j==0 视为触发（兼容旧行为，与看多 j==0 处理一致）。与看多用同一个上升沿机制：
     * 既让最新格正确标绿（sellRaw 黄柱消失是渐进的，四指数永远凑不到同根 4/4），
     * 也避免开头大段"无信号空白"被误染绿。与当前 bar 共振判定/防抖的口径解耦。
     *
     * 方向交替门控（用户 2026-12-21 14:56）：lastMarkedDirection 记录最近一次
     * 已染色方向；同方向重复上升沿不再染色（看多维持紫、看空维持空白），只有
     * 相反方向的上升沿才重新标色。与桌面/NAS 四端一致。
     */
    private fun annotateHistorySignals(
        series: Map<String, TdxFormula.ComputeResult>,
        commonIdxByCode: Map<String, Int>,
        threshold: Int,
        histories: MutableMap<String, MutableList<BlockCell>>,
        n: Int = HISTORY_BARS,
    ): LastSignal? {
        val m = histories.values.map { it.size }.minOrNull() ?: 0
        if (m <= 0) return null
        // 预扫每根 bar 的四指数买票数/卖票数，用于"共振全票上升沿"判定
        val buyVotes = IntArray(m)
        val sellVotes = IntArray(m)
        for (j in 0 until m) {
            var b = 0
            var s = 0
            for ((code, _name) in INDICES) {
                val res = series[code] ?: continue
                val start = max(0, (commonIdxByCode[code] ?: 0) - n + 1)
                val i = start + j
                if (i < 0 || i >= res.time.size) continue
                if (TdxFormula.b(res.purple, i)) b += 1
                if (TdxFormula.b(res.noYellow, i)) s += 1   // noYellow = no_yellow（看空状态口径）
            }
            buyVotes[j] = b
            sellVotes[j] = s
        }
        // 方向交替门控：同方向只首次触发染色，直到相反方向触发才重新允许。
        var lastMarkedDirection: String? = null
        // 最近一次触发（与红/绿格严格同步）：记录最后一次门控放行的方向与其 bar 时间。
        var lastTrigger: LastSignal? = null
        val refTimes = series[INDICES[0].first]?.time ?: emptyList()
        val refStart = maxOf(0, (commonIdxByCode[INDICES[0].first] ?: 0) - n + 1)
        for (j in 0 until m) {
            val buy = buyVotes[j]
            val sell = sellVotes[j]
            // 看多=共振全票上升沿；看空=noYellow 共振全票上升沿（与看多对称，用户 2026-12-21 口径）
            // 本根达阈值且前一根未达才标色；前根已达标（持续状态）不重复标，维持原色
            val buyEdge = buy >= threshold && (j == 0 || buyVotes[j - 1] < threshold)
            val sellEdge = sell >= threshold && (j == 0 || sellVotes[j - 1] < threshold)
            val sig = when {
                buyEdge && lastMarkedDirection != "bullish" -> "bullish"
                sellEdge && lastMarkedDirection != "bearish" -> "bearish"
                else -> null
            }
            if (sig != null) {
                lastMarkedDirection = sig
                val ti = refStart + j
                if (ti in refTimes.indices) lastTrigger = LastSignal(sig, refTimes[ti])
            }
            for ((code, _name) in INDICES) {
                val hist = histories[code] ?: continue
                if (j < hist.size) hist[j] = hist[j].copy(signal = sig)
            }
        }
        return lastTrigger
    }

    private fun buildSnapshot(
        barTime: String,
        rawStates: Map<String, Quartet>,
        buyVotes: Int,
        sellVotes: Int,
        threshold: Int,
        active: String?,
        histories: Map<String, List<BlockCell>>,
        confirmed: Boolean,
        pending: PendingSignal?,
        period: Int,
        keepTs: Long?,
        lastSignal: LastSignal? = null,
    ): Snapshot {
        val conclusion = when {
            buyVotes >= threshold -> "bullish"
            sellVotes >= threshold -> "bearish"
            else -> "neutral"
        }
        val indices = INDICES.map { (code, name) ->
            val q = rawStates[code] ?: Quartet(false, false, true, Double.NaN, null)
            var hist = (histories[code] ?: emptyList()).takeLast(HISTORY_BARS).toMutableList()
            if (hist.isEmpty()) hist.add(BlockCell(q.purple, q.yellow))
            // 防御性对齐：末格的 purple/yellow 必须等于顶层状态；signal 是 bar 客观属性，保留
            val last = hist[hist.size - 1]
            hist[hist.size - 1] = BlockCell(q.purple, q.yellow, last.signal)
            IndexState(
                code = code, name = name,
                purple = q.purple, yellow = q.yellow, noYellow = q.noYellow,
                close = if (q.close.isFinite()) q.close else null,
                prevClose = q.prevClose?.takeIf { it.isFinite() },
                liveClose = q.liveClose?.takeIf { it.isFinite() },
                livePrevClose = q.livePrevClose?.takeIf { it.isFinite() },
                history = hist,
            )
        }
        return Snapshot(
            barTime = barTime,
            period = period,
            conclusion = conclusion,
            active = active,
            lastSignal = lastSignal,
            votes = Votes(buyVotes, sellVotes, INDICES.size, threshold),
            indices = indices,
            ts = keepTs ?: System.currentTimeMillis(),
            confirmOpen = CONFIRM_OPEN,
            confirmed = confirmed,
            pending = pending,
        )
    }
}
