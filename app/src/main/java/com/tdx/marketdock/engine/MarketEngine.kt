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
 * 6. 12 格 history 按共同 bar 对齐，紫优先显示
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
        const val HISTORY_BARS = 12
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

        // 3) 逐指数按共同 bar 索引，取状态与 12 格历史
        val perIndex = mutableMapOf<String, Triple<String, Boolean, Boolean>>() // code -> (bar, buy, sell)
        val rawStates = mutableMapOf<String, Quartet>() // purple, yellow, noYellow, close
        val histories = mutableMapOf<String, List<BlockCell>>()

        for ((code, name) in INDICES) {
            val s = series[code]!!
            val idx = indexAtOrBefore(s.res.time, commonBar)
                ?: return CollectResult(null, null, "$name($code) 无法对齐共同 bar")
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
            histories[code] = colorHistory(s.res, idx)
        }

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
                    keepTs = state.lastSnapshot?.ts,
                )
                // active 反转确认 → 触发预警（只有方向真的变了才提示）
                if (active != null && active != store.lastAlerted) {
                    newAlert = active
                    store.lastAlerted = active
                }
                store.save(state.copy(active = active, signal = active, pending = pending,
                    missStreak = missStreak, lastSnapshot = snap))
                return CollectResult(snap, newAlert)
            }
            // 无确认事件：回写上次一致数据（保留旧 ts），不触发预警
            val snap = state.lastSnapshot ?: buildSnapshot(
                commonBar, rawStates, buyVotes, sellVotes, threshold, active,
                histories, true, pending, period, keepTs = null,
            )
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
            histories, confirmed, pending, period, keepTs = null,
        )
        // 只有确认通过且 active 反转才预警（首帧基线不推送）
        if (!firstRun && active != null && active != store.lastAlerted) {
            newAlert = active
            store.lastAlerted = active
        }
        store.save(state.copy(
            lastBar = commonBar, active = active, signal = active,
            pending = pending, missStreak = missStreak, lastSnapshot = snap,
            failStreak = 0,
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
            // 防御性对齐：末格必须等于顶层状态
            hist[hist.size - 1] = BlockCell(q.purple, q.yellow)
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
            votes = Votes(buyVotes, sellVotes, INDICES.size, threshold),
            indices = indices,
            ts = keepTs ?: System.currentTimeMillis(),
            confirmOpen = CONFIRM_OPEN,
            confirmed = confirmed,
            pending = pending,
        )
    }
}
