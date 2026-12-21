package com.tdx.marketdock.engine

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tdx.marketdock.model.WatchItem

/**
 * 自选股快照缓存（v24）——与四指数 StateStore.lastSnapshot 同一模式。
 *
 * 背景：自选股原先只在 MainActivity 的刷新协程里取数，而该协程在 onStop 被取消，
 * 一旦 App 切后台/息屏，股价与 16 格指标就冻结。现改为前台常驻服务 MarketService
 * 与四指数同一 15s 节奏采集并落盘，Activity 只读本缓存展示，切后台仍持续更新。
 */
class WatchlistCache(context: Context) {
    private val sp = context.getSharedPreferences("tdx_watchlist_cache", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val listType = object : TypeToken<List<WatchItem>>() {}.type

    /** 最近一次落盘的自选股数据（读失败降级为空，不影响指数主链路）。 */
    var items: List<WatchItem>
        get() {
            val json = sp.getString("items", null) ?: return emptyList()
            return try {
                gson.fromJson<List<WatchItem>>(json, listType) ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }
        set(value) {
            sp.edit()
                .putString("items", gson.toJson(value))
                .putLong("ts", System.currentTimeMillis())
                .apply()
        }

    /** 最近一次落盘时间戳（0 表示从未采集）。 */
    val ts: Long get() = sp.getLong("ts", 0L)

    /** 缓存是否新鲜；服务 15s 一轮，45s 容忍两次漏采，超时则由 Activity 兜底直采。 */
    fun isFresh(maxAgeMs: Long = 45_000L): Boolean =
        ts > 0L && System.currentTimeMillis() - ts <= maxAgeMs
}
