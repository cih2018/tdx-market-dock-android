package com.tdx.marketdock

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.tdx.marketdock.engine.MarketEngine
import com.tdx.marketdock.engine.StateStore
import com.tdx.marketdock.engine.MarketEngine.CollectResult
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
    private lateinit var tvInfo: TextView
    private lateinit var btnToggle: Button
    private lateinit var store: StateStore
    private lateinit var engine: MarketEngine
    private var refreshJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = StateStore(this)
        engine = MarketEngine(store)

        dockView = findViewById(R.id.dockView)
        tvInfo = findViewById(R.id.tvInfo)
        btnToggle = findViewById(R.id.btnToggle)

        requestNotificationsIfNeeded()
        updateButtonLabel()

        btnToggle.setOnClickListener {
            if (store.monitorEnabled) stopMonitor() else startMonitor()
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

    // 前台自动刷新：App 在前台时每 60 秒拉取一轮并渲染面板。
    // 后台监测（MarketService）独立负责通知栏与声音预警，二者互不依赖。
    private suspend fun refreshOnceSuspend() {
        tvInfo.text = "正在拉取四指数 15m K 线…"
        val result = withContext(Dispatchers.IO) { engine.collectOnce() }
        render(result)
    }

    // 先取消旧循环再启动，避免 onStart 重复调用时叠加多个刷新协程。
    private fun startAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = launch {
            while (isActive) {
                refreshOnceSuspend()
                delay(60_000L)
            }
        }
    }

    private fun render(result: CollectResult) {
        val snap = result.snapshot
        val status = if (result.error != null) "数据异常：${result.error}"
                     else "共同 bar ${snap?.barTime?.takeLast(8) ?: "--"} · ${snap?.period ?: 15}m"
        dockView.update(snap, status, result.newAlert)
        tvInfo.text = if (result.error != null) {
            "取数失败：${result.error}"
        } else {
            "买 ${snap?.votes?.buy ?: 0}/${snap?.votes?.total ?: 4} · " +
            "卖 ${snap?.votes?.sell ?: 0}/${snap?.votes?.total ?: 4} · " +
            "结论 ${when (snap?.conclusion) { "bullish" -> "看多"; "bearish" -> "看空"; else -> "中性" }}"
        }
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
