package com.tdx.marketdock.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import com.tdx.marketdock.engine.MarketEngine
import com.tdx.marketdock.engine.StateStore
import com.tdx.marketdock.engine.WatchlistCache
import com.tdx.marketdock.engine.WatchlistEngine
import com.tdx.marketdock.engine.WatchlistStore
import com.tdx.marketdock.notify.AlertNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前台常驻轮询服务：周期性采集 + 预警（本 App 唯一的采集者）。
 * 与桌面/飞牛版 MARKET_POLL_SEC=15 对齐，切后台不被杀（前台通知常驻）。
 * 前台 MainActivity 只读本服务落盘的快照，绝不另行 collectOnce，避免抢消费预警事件。
 */
class MarketService : Service() {
    private lateinit var store: StateStore
    private lateinit var engine: MarketEngine
    private lateinit var notifier: AlertNotifier
    // v24：自选股也由常驻服务采集，与四指数同一 15s 节奏，切后台/息屏仍实时更新。
    private lateinit var watchStore: WatchlistStore
    private lateinit var watchEngine: WatchlistEngine
    private lateinit var watchCache: WatchlistCache
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private var pollJob: Job? = null
    private val POLL_SEC = 15L

    companion object {
        const val ACTION_STOP = "com.tdx.marketdock.STOP"
        fun start(context: Context) {
            val i = Intent(context, MarketService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }
        fun stop(context: Context) {
            context.stopService(Intent(context, MarketService::class.java))
        }
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP) stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = StateStore(this)
        engine = MarketEngine(store)
        notifier = AlertNotifier(this)
        watchStore = WatchlistStore(this)
        watchEngine = WatchlistEngine()
        watchCache = WatchlistCache(this)
        registerReceiver(stopReceiver, IntentFilter(ACTION_STOP))
        startForeground(AlertNotifier.NOTIFY_ID_STATUS, notifier.buildStatusNotification("正在初始化…"))
        startPolling()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                val result = engine.collectOnce()
                val text = result.snapshot?.let { snap ->
                    val c = when (snap.conclusion) {
                        "bullish" -> "看多"; "bearish" -> "看空"; else -> "中性"
                    }
                    "$c ${snap.votes.buy}/${snap.votes.sell} · ${snap.barTime.takeLast(8)}"
                } ?: (result.error ?: "等待数据")
                notifier.notifyStatusOnly(text)

                // v24：自选股与四指数同一 15s 节奏采集落盘。只读展示、不写 MarketEngine
                // 状态机、不触发预警；单只失败由 WatchlistEngine 降级为带 error 的占位项。
                // 全程 try/catch 兜底，任何异常都不影响四指数预警链路。
                try {
                    val codes = watchStore.codes
                    if (codes.isNotEmpty()) {
                        watchCache.items = watchEngine.collect(codes)
                    }
                } catch (_: Exception) {
                    // 保留上一轮缓存，下一轮重试
                }

                if (result.newAlert != null) {
                    val snap = result.snapshot
                    notifier.notifyAlert(
                        kind = result.newAlert!!,
                        barTime = snap?.barTime ?: "",
                        votes = snap?.let { "${it.votes.buy}/${it.votes.total}" } ?: "",
                    )
                }
                delay(POLL_SEC * 1000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}

/** 开机自启：BOOT_COMPLETED / 应用升级后恢复监测（仅在用户此前开启时） */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = StateStore(context)
        if (store.monitorEnabled) MarketService.start(context)
    }
}
