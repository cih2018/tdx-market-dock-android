package com.tdx.marketdock

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import com.tdx.marketdock.notify.AlertNotifier
import com.tdx.marketdock.service.MarketService
import com.tdx.marketdock.util.PermissionDiag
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
    private lateinit var btnTestAlert: Button
    private lateinit var btnCheckPerms: Button
    private lateinit var testNotifier: AlertNotifier
    private lateinit var store: StateStore
    private lateinit var engine: MarketEngine
    private lateinit var watchStore: WatchlistStore
    private lateinit var watchEngine: WatchlistEngine
    private lateinit var watchCache: WatchlistCache
    private var refreshJob: Job? = null
    private var watchItems: List<WatchItem> = emptyList()
    // v33：彻底移除电池优化弹窗与一切 startActivity 跳转路径。
    // 根因：点击"启动监测"后 800ms 弹出的电池对话框，用户点"去设置"即跳系统设置页，
    // 返回后 App 落到后台，表现为"窗口退出、通知栏常驻"。v33 起不再弹窗、不再跳转。

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = StateStore(this)
        engine = MarketEngine(store)
        watchStore = WatchlistStore(this)
        watchEngine = WatchlistEngine()
        watchCache = WatchlistCache(this)
        testNotifier = AlertNotifier(this)

        dockView = findViewById(R.id.dockView)
        watchlistView = findViewById(R.id.watchlistView)
        btnToggle = findViewById(R.id.btnToggle)
        btnAddWatch = findViewById(R.id.btnAddWatch)
        btnDelWatch = findViewById(R.id.btnDelWatch)
        btnTestAlert = findViewById(R.id.btnTestAlert)
        btnCheckPerms = findViewById(R.id.btnCheckPerms)

        requestNotificationsIfNeeded()
        // v33：不再弹电池优化对话框，也不再有任何 startActivity 跳转系统设置。
        updateButtonLabel()

        btnToggle.setOnClickListener {
            if (store.monitorEnabled) stopMonitor() else startMonitor()
        }
        btnAddWatch.setOnClickListener { showAddWatchDialog() }
        btnDelWatch.setOnClickListener { showDelWatchDialog() }
        // 测试预警：复用真实预警同源的声音（媒体音量）+ 强震动，不触碰监测/自选股业务逻辑
        btnTestAlert.setOnClickListener {
            testNotifier.testAlert()
            Toast.makeText(this, "正在测试预警：声音（媒体音量）+ 强震动，请感受大小", Toast.LENGTH_SHORT).show()
        }
        // v34：权限自检——只读检测 + 路径指引，不 startActivity、不跳系统页
        btnCheckPerms.setOnClickListener { showPermissionDialog() }
    }

    /** v34：显示权限自检报告。纯展示，不申请权限、不 startActivity 跳转。 */
    private fun showPermissionDialog() {
        try {
            val report = PermissionDiag.buildReportText(this)
            AlertDialog.Builder(this)
                .setTitle("权限自检（排查窗口退出）")
                .setMessage(report)
                .setPositiveButton("知道了", null)
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, "权限检测失败：${e.message}", Toast.LENGTH_LONG).show()
        }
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

    private fun startMonitor() {
        try {
            store.monitorEnabled = true
            MarketService.start(this)
            updateButtonLabel()
            Toast.makeText(this, "监测已启动（通知栏常驻）", Toast.LENGTH_SHORT).show()
            // v33：启动后立即刷新一次状态条，不等 15s 轮询；用户能看到"监测运行中"与四指数窗口。
            launch { refreshOnceSuspend() }
            // v33：主动把自己带回前台并对抗 ROM 在启动前台服务时把界面切后台的行为。
            // 这是纯 Activity 栈操作，不 startActivity、不跳系统页，不会让窗口离开。
            bringSelfToFront()
        } catch (e: Exception) {
            // 启动失败回滚开关并同步按钮文案，避免按钮状态与实际服务状态错乱；异常不再冒泡导致 Activity 退出
            store.monitorEnabled = false
            updateButtonLabel()
            Toast.makeText(this, "启动失败：${e.message}，请检查通知/自启动权限后重试", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * v34：把本任务带回前台，修复 vivo/部分 ROM 在启动前台服务时把 Activity 切后台的问题。
     * 仅操作自身任务栈，不 startActivity、不跳任何页面。
     * v34 加固：appTasks[0].moveToFront 无需 REAL_GET_TASKS 权限，优先使用；
     * 再用 ActivityManager.moveTaskToFront 兜底；并延迟 400ms 二次拉回，
     * 对抗 ROM 在 startForeground 完成后才把窗口切后台的时序。
     */
    private fun bringSelfToFront() {
        tryPullFront()
        // 延迟二次拉回：部分 ROM 在 startForeground 异步完成后才切后台，立即拉回会被覆盖。
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tryPullFront() }, 400L)
        } catch (_: Exception) {
        }
    }

    private fun tryPullFront() {
        // 方式1：AppTask.moveToFront（API 21+，操作自身任务栈，无需 REAL_GET_TASKS 权限）
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val task = am?.appTasks?.firstOrNull()
            if (task != null) {
                task.moveToFront()
                return
            }
        } catch (_: Exception) {
            // 部分 ROM 不支持，继续兜底
        }
        // 方式2：ActivityManager.moveTaskToFront（旧方式兜底）
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            @Suppress("DEPRECATION")
            am.moveTaskToFront(taskId, 0)
        } catch (_: Exception) {
            // 全部失败也静默降级，不影响监测与界面
        }
    }

    private fun stopMonitor() {
        try {
            store.monitorEnabled = false
            MarketService.stop(this)
            updateButtonLabel()
            Toast.makeText(this, "监测已停止", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "停止失败：${e.message}", Toast.LENGTH_LONG).show()
        }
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
        // v32：首帧未到属于"等待数据"而非"数据异常"，状态条由 render 按 monitorEnabled 明确显示监测状态
        render(CollectResult(snap, null, null))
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
        // v32：状态条明确显示监测状态，避免用户启动后仍停留在"等待监测服务写入数据"而误判未启动
        val status = when {
            result.error != null -> "数据异常：${result.error}"
            snap == null && store.monitorEnabled -> "监测运行中 · 等待首帧数据"
            snap == null -> "等待监测服务写入数据"
            else -> "监测运行中 · 共同 bar ${snap.barTime.takeLast(8)} · ${snap.period}m"
        }
        dockView.update(snap, status, result.newAlert)
    }

    // v32：singleTop 下从通知栏点击回到窗口走 onNewIntent（不重建），
    // 立即重渲染一次，确保回到前台时四指数/状态条是最新的，不受 onStop 取消协程影响。
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        launch { refreshOnceSuspend() }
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
