package com.tdx.marketdock.model

/**
 * 数据模型 —— 与桌面独立版快照契约逐字对齐（架构 2.2.4）。
 * 用 Gson 序列化到 SharedPreferences，字段名保持不变以便与桌面快照互认。
 */

/** 一根 15m K 线（新浪返回） */
data class Bar(
    val day: String,      // "2026-12-18 15:00:00"（bar 结束时间）
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double = 0.0,
)

/** 单个指数的展示状态 */
data class IndexState(
    val code: String,
    val name: String,
    val purple: Boolean,
    val yellow: Boolean,
    val noYellow: Boolean,
    val close: Double?,                          // 信号 bar 收盘价（算法/回测口径）
    val prevClose: Double? = null,              // 上一交易日收盘价（昨收，点数着色用）
    val liveClose: Double? = null,              // 实时行情当前价（仅显示点数/涨跌幅）
    val livePrevClose: Double? = null,          // 实时行情昨收（仅显示涨跌幅着色）
    val history: List<BlockCell> = emptyList(),  // 16 格，最早 -> 最新
)

/** 色块历史一格 */
data class BlockCell(
    val purple: Boolean,
    val yellow: Boolean,
    // 该 bar 四指数客观共振触发方向：bullish(看多红)/bearish(看空绿)/null(未触发)。
    // 是 bar 的历史属性，随 16 格窗口滚动保持颜色，不随轮询/确认状态变化。
    // 默认 null 保证旧快照（无此字段）Gson 反序列化兼容。
    val signal: String? = null,
)

/** 最近一次触发（方向 + bar 时间）：与红/绿格严格同步，供提示框顶部行显示 */
data class LastSignal(
    val side: String,   // bullish / bearish
    val bar: String,    // "YYYY-MM-DD HH:MM:SS"
)

/** 自选股展示项：与指数行同构的指标（16 格色块 + 实时价/涨跌幅） */
data class WatchItem(
    val code: String,
    val name: String,
    val purple: Boolean = false,
    val yellow: Boolean = false,
    val noYellow: Boolean = false,
    val close: Double? = null,
    val prevClose: Double? = null,
    val liveClose: Double? = null,
    val livePrevClose: Double? = null,
    val history: List<BlockCell> = emptyList(),
    val barTime: String = "",
    val error: String? = null,
)

/** 票数 */
data class Votes(
    val buy: Int,
    val sell: Int,
    val total: Int,
    val threshold: Int,
)

/** 完整快照（与桌面 market_snapshot.json 同构） */
data class Snapshot(
    val type: String = "market_snapshot",
    val barTime: String = "",
    val period: Int = 15,
    val signalMode: String = "purple",
    val bearMode: String = "state",
    val conclusion: String = "neutral",   // bullish / bearish / neutral
    val active: String? = null,           // 防抖后已确认段方向
    val lastSignal: LastSignal? = null,   // 最近一次触发（方向+bar时间），旧快照缺字段时为 null
    val votes: Votes = Votes(0, 0, 4, 4),
    val indices: List<IndexState> = emptyList(),
    val ts: Long = 0L,
    // 开盘确认字段（与桌面一致）
    val confirmOpen: Boolean = true,
    val confirmed: Boolean = true,
    val pending: PendingSignal? = null,
)

/** 挂起信号（下一根开盘价确认） */
data class PendingSignal(
    val signal: String,              // bullish / bearish
    val bar: String,                 // 信号 bar
    val closes: Map<String, Double>, // 信号 bar 四指数收盘价
    val rounds: Int = 0,
)

/** 持久化状态机（重启不丢） */
data class CollectState(
    val lastBar: String? = null,
    val active: String? = null,
    val signal: String? = null,
    val missStreak: Int = 0,
    val pending: PendingSignal? = null,
    val lastSnapshot: Snapshot? = null,
    val lastSignal: LastSignal? = null,  // 最近一次触发（触发格滚出窗口后仍保留）
    val failStreak: Int = 0,
)

/** 预先声明 Gson 需要的无参构造兼容（Kotlin data class 默认参数已覆盖） */
