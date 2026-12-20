package com.tdx.marketdock.engine

import android.content.Context
import com.google.gson.Gson
import com.tdx.marketdock.model.CollectState

/** 防抖状态持久化：重启后 active/last_bar/miss_streak/pending 不丢（对应桌面 collector_state.json）。 */
class StateStore(private val context: Context) {
    private val sp = context.getSharedPreferences("tdx_market_state", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun load(): CollectState {
        val json = sp.getString("state", null) ?: return CollectState()
        return try {
            gson.fromJson(json, CollectState::class.java) ?: CollectState()
        } catch (_: Exception) {
            CollectState()
        }
    }

    fun save(state: CollectState) {
        sp.edit().putString("state", gson.toJson(state)).apply()
    }

    /** 最后一次提示过的方向（用于声光去重，与桌面 last_active 语义一致：None 不重置） */
    var lastAlerted: String?
        get() = sp.getString("last_alerted", null)
        set(value) { sp.edit().putString("last_alerted", value).apply() }

    /** 监测开关：用户手动启停，重启保持 */
    var monitorEnabled: Boolean
        get() = sp.getBoolean("monitor_enabled", false)
        set(value) { sp.edit().putBoolean("monitor_enabled", value).apply() }
}
