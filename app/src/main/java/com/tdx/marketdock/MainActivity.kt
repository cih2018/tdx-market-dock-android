package com.tdx.marketdock

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.tdx.marketdock.engine.MarketEngine
import com.tdx.marketdock.engine.StateStore
import com.tdx.marketdock.engine.MarketEngine.CollectResult
import com.tdx.marketdock.engine.WatchlistCache
import com.tdx.marketdock.engine.WatchlistEngine
import com.tdx.marketdock.engine.WatchlistStore
import com.tdx.marketdock.model.WatchItem
import com.tdx.marketdock.service.MarketService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), CoroutineScope by MainScope() {

    private lateinit var dockView: DockView
    private lateinit var watchlistView: WatchlistView
    private lateinit var btnToggle: Button
    private lateinit var btnAddWatch: Button
    private lateinit var btnDelWatch: Button
    private lateinit var store: StateStore
    private lateinit var engine: MarketEngine
    private lateinit var watchStore: WatchlistStore
    private lateinit var watchEngine: WatchlistEngine
    private lateinit var watchCache: WatchlistCache
    private var refreshJob: Job? = null
    private var watchItems: List<WatchItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = StateStore(this)
        engine = MarketEngine(store)
        watchStore = WatchlistStore(this)
        watchEngine = WatchlistEngine()
        watchCache = WatchlistCache(this)

        dockView = findViewById(R.id.dockView)
        watchlistView = findViewById(R.id.watchlistView)
        btnToggle = findViewById(R.id.btnToggle)
        btnAddWatch = findViewById(R.id.btnAddWatch)
        btnDelWatch = findViewById(R.id.btnDelWatch)

        requestNotificationsIfNeeded()
        requestBatteryOptimizationIfNeeded()
        updateButtonLabel()

        btnToggle.setOnClickListener {
            if (store.monitorEnabled) stopMonitor() else startMonitor()
        }
        btnAddWatch.setOnClickListener { showAddWatchDialog() }
        btnDelWatch.setOnClickListener { showDelWatchDialog() }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    /**
     * v27 方案3：电池优化白名单引导。
     * 未加入白名单时，深度 Doze 会冻结前台服务协程，导致息屏预警延迟/漏报；
     * 引导用户忽略电池优化，配合 WakeLock + AlarmManager 心跳实现可靠息屏提醒。
     * 只在首次（或尚未加白）时弹一次；用户拒绝后下次进入仍可再提示，不强迫。
     */
    private fun requestBatteryOptimizationIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        AlertDialog.Builder(this)
            .setTitle("息屏预警需要后台权限")
            .setMessage("为确保锁屏/息屏后仍能收到声音与震动预警，请把本 App 加入电池优化白名单（不影响正常使用，仅让预警更可靠）。若不加入，深度省电时预警可能延迟。")
            .setPositiveButton("去设置") { _, _ ->
                try {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(i)
                } catch (_: Exception) {
                    // 部分 ROM 不支持直接请求，降级到电池优化设置列表让用户手动加白
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this, "请在系统设置中手动关闭本 App 的电池优化", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("暂不", null)
            .show()
    }

    private fun startMonitor() {
        store.monitorEnabled = true
        MarketService.start(this)
        updateButtonLabel()
        Toast.makeText(this, "监测已启动（通知栏常驻）", Toast.LENGTH_SHORT).show()
    }

    private fun stopMonitor() {
        store.monitorEnabled = false
        MarketService.stop(this)
        updateButtonLabel()
        Toast.makeText(this, "监测已停止", Toast.LENGTH_SHORT).show()
    }

    private fun updateButtonLabel() {
        btnToggle.text = if (store.monitorEnabled) "停止监测" else "启动监测"
    }

    // 自选股增删：只改持久化列表，下一次刷新循环自动重新取数渲染。
    private fun showAddWatchDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "代码，如 600519 / 510300 / 113050"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("添加自选标的")
            .setMessage("支持股票 / ETF / 可转债，6 位数字或 sh510300 这种格式；最多 3 个，指标与四指数一致（15m 紫/黄柱 + 16 格）")
            .setView(input)
            .setPositiveButton("添加") { _, _ ->
                val (ok, msg) = watchStore.add(input.text?.toString() ?: "")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                if (ok) launch { refreshWatchlist() }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDelWatchDialog() {
        val codes = watchStore.codes
        if (codes.isEmpty()) {
            Toast.makeText(this, "当前没有自选股", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = codes.map { code ->
            val it = watchItems.firstOrNull { it.code == code }
            val name = it?.name?.takeIf { n -> n.isNotBlank() && n != code } ?: code
            "$name  ($code)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("删除自选股")
            .setItems(labels) { _, which ->
                val (ok, msg) = watchStore.remove(codes[which])
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                if (ok) launch { refreshWatchlist() }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // 前台自动刷新：只读后台服务落盘的最新快照并渲染面板，绝不调用 collectOnce。
    // 关键：前台与后台不能各自推进状态机——否则谁先跑到方向反转就会消费掉 lastAlerted，
    // 后台服务随后因 active==lastAlerted 判定为"已提示过"，导致通知栏与声音完全不触发。
    // 预警的唯一采集者是 MarketService（后台常驻服务），前台只负责显示。
    private suspend fun refreshOnceSuspend() {
        val snap = withContext(Dispatchers.IO) { engine.peekSnapshot() }
        render(CollectResult(snap, null, if (snap == null) "等待监测服务写入数据" else null))
        // v24：自选股刷新单独兜底，任何一次取数异常都不能终止 15s 刷新循环导致指标永久冻结。
        try {
            refreshWatchlist()
        } catch (_: Exception) {
            // 保留上一次渲染结果，下一轮重试
        }
    }

    // 自选股只读展示，不写 MarketEngine 状态机、不触发预警。
    // v24：优先读常驻服务每 15s 落盘的最新缓存（切后台/息屏也持续更新，不再冻结）；
    // 缓存缺失/过期/代码列表变化（刚增删）时前台兜底直采一次，保证即时可见。
    private suspend fun refreshWatchlist() {
        val codes = watchStore.codes
        val cached = withContext(Dispatchers.IO) { watchCache.items }
        val cacheMatchesCodes = cached.isNotEmpty() && cached.map { it.code } == codes
        val list = if (watchCache.isFresh() && cacheMatchesCodes) {
            cached
        } else {
            val fetched = withContext(Dispatchers.IO) { watchEngine.collect(codes) }
            withContext(Dispatchers.IO) { watchCache.items = fetched }
            fetched
        }
        watchItems = list
        val failed = list.count { it.error != null }
        watchlistView.update(list, if (failed > 0) "$failed 只取数失败" else "15m")
    }

    // 先取消旧循环再启动，避免 onStart 重复调用时叠加多个刷新协程。
    private fun startAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = launch {
            while (isActive) {
                refreshOnceSuspend()
                delay(15_000L)
            }
        }
    }

    private fun render(result: CollectResult) {
        val snap = result.snapshot
        val status = if (result.error != null) "数据异常：${result.error}"
                     else "共同 bar ${snap?.barTime?.takeLast(8) ?: "--"} · ${snap?.period ?: 15}m"
        dockView.update(snap, status, result.newAlert)
    }

    override fun onStart() {
        super.onStart()
        startAutoRefresh()
    }

    override fun onStop() {
        super.onStop()
        refreshJob?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancel()
    }
}
