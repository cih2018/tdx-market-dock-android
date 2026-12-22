package com.tdx.marketdock.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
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
 *
 * v27 息屏加固（三方案）：
 *  1) Partial WakeLock：每轮采集/预警期间持唤醒锁，确保息屏/Doze 时 CPU 醒着、声音震动能落地；
 *  2) AlarmManager setAndAllowWhileIdle：每 15 分钟兜底心跳唤醒进程，对抗深度 Doze 冻结（无需精确闹钟权限）；
 *  3) 电池优化白名单引导：见 MainActivity（忽略电池优化后可免 Doze 冻结）。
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

    // v27：Partial WakeLock —— 每轮采集/预警期间持有，带超时防泄漏，finally 释放。
    private var wakeLock: PowerManager.WakeLock? = null
    private val WAKELOCK_TAG = "tdx:MarketPoll"
    private val WAKELOCK_TIMEOUT_MS = 70_000L   // 略大于 15s 轮询 + 网络超时，防泄漏兜底

    companion object {
        const val ACTION_STOP = "com.tdx.marketdock.STOP"
        const val ACTION_TICK = "com.tdx.marketdock.TICK"   // v27：AlarmManager 兜底心跳/强制一轮
        fun start(context: Context) {
            val i = Intent(context, MarketService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (e: Exception) {
                // 后台/部分 ROM 下启动前台服务受限（ForegroundServiceStartNotAllowedException / SecurityException）
                // 降级为普通服务；仍失败则静默，绝不让异常冒泡导致调用方（Activity/Receiver）崩溃
                android.util.Log.w("MarketService", "startForegroundService failed, fallback to startService: ${e.message}")
                try {
                    context.startService(i)
                } catch (e2: Exception) {
                    android.util.Log.w("MarketService", "startService failed: ${e2.message}")
                }
            }
        }
        /** v27：向已运行的服务发送强制一轮采集（心跳用），服务未运行时退回普通启动。 */
        fun tick(context: Context) {
            val i = Intent(context, MarketService::class.java).setAction(ACTION_TICK)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (e: Exception) {
                android.util.Log.w("MarketService", "tick startForegroundService failed, fallback to startService: ${e.message}")
                try {
                    context.startService(i)
                } catch (e2: Exception) {
                    android.util.Log.w("MarketService", "tick startService failed: ${e2.message}")
                }
            }
        }
        fun stop(context: Context) {
            context.stopService(Intent(context, MarketService::class.java))
        }

        // v27：兜底心跳周期 15 分钟（Doze 维护窗口约 15 分钟，setAndAllowWhileIdle 可穿越）
        private const val ALARM_INTERVAL_MS = 15L * 60L * 1000L
        private const val ALARM_REQ_CODE = 2001

        /** v27：排下一次兜底心跳（companion 公共，供 onCreate / onStartCommand / AlarmReceiver / BootReceiver 复用）。 */
        fun scheduleAlarm(context: Context) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = PendingIntent.getBroadcast(
                    context, ALARM_REQ_CODE, Intent(context, AlarmReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val next = SystemClock.elapsedRealtime() + ALARM_INTERVAL_MS
                // setAndAllowWhileIdle：API 23+ 可用（minSdk 24 满足），无需 SCHEDULE_EXACT_ALARM 权限；
                // 代替 setExactAndAllowWhileIdle，避免 Android 12+ 未声明权限时抛 SecurityException。
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, pi)
            } catch (e: Exception) {
                // 闹钟不可用不影响主监测循环
                android.util.Log.w("MarketService", "scheduleAlarm failed: ${e.message}")
            }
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
        // v27：初始化 Partial WakeLock（非引用计数，acquire/release 显式配对）
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
            setReferenceCounted(false)
        }
        registerReceiver(stopReceiver, IntentFilter(ACTION_STOP))
        // 前台通知失败不能阻断采集链路（部分 ROM/后台场景 startForeground 受限）
        try {
            startForeground(AlertNotifier.NOTIFY_ID_STATUS, notifier.buildStatusNotification("正在初始化…"))
        } catch (e: Exception) {
            android.util.Log.w("MarketService", "startForeground failed: ${e.message}")
        }
        // v27：服务一起来就排上兜底心跳；闹钟失败也不影响主监测循环
        try {
            scheduleAlarm(this)
        } catch (e: Exception) {
            android.util.Log.w("MarketService", "scheduleAlarm failed: ${e.message}")
        }
        // 无条件启动采集循环：这是快照写入 SharedPreferences 的唯一入口，任何前置异常都不能跳过。
        startPolling()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                // v27 方案1：采集/预警期间持 Partial WakeLock，确保息屏 CPU 不睡、声音震动能落地。
                // 带超时 acquire 防泄漏；finally 中 isHeld 判断后 release，任何异常都不影响下一轮。
                try { wakeLock?.acquire(WAKELOCK_TIMEOUT_MS) } catch (_: Exception) {}
                try {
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
                } finally {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock?.release()
                    } catch (_: Exception) {}
                }
                delay(POLL_SEC * 1000L)
            }
        }
    }

    // v27 方案2：AlarmManager 兜底心跳由 companion.scheduleAlarm(context) 统一实现，
    // 在 onCreate / onStartCommand(ACTION_TICK) / AlarmReceiver 中复用，避免重复排闹钟代码。

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v27：心跳到达时强制采集一轮并重新排闹钟（若 service 被 Doze 冻结导致协程暂停，可借此唤醒续命）。
        if (intent?.action == ACTION_TICK) {
            scheduleAlarm(this)
            startPolling()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        try { unregisterReceiver(stopReceiver) } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}

/**
 * v27：兜底心跳接收器。即使进程被冻结，setAndAllowWhileIdle 也会唤醒它；
 * 收到后重排下一次，并在用户监测开启时 tick 服务采集一轮。
 * 状态机沿用 v17 方向交替门控 + 去重，重复采集不会重复预警/染色。
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = StateStore(context)
        if (!store.monitorEnabled) return
        // 重新排下一次，保证心跳链不断（即使本次 tick 因进程冷启动稍慢）
        MarketService.scheduleAlarm(context)
        MarketService.tick(context)
    }
}

/** 开机自启：BOOT_COMPLETED / 应用升级后恢复监测（仅在用户此前开启时） */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = StateStore(context)
        if (store.monitorEnabled) {
            MarketService.scheduleAlarm(context)
            MarketService.start(context)
        }
    }
}
