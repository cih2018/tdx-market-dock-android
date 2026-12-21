package com.tdx.marketdock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.tdx.marketdock.engine.MarketEngine
import com.tdx.marketdock.model.Snapshot
import kotlin.math.min

/**
 * 自绘面板 —— 与桌面 market_dock.py 画布同构（480×350 设计坐标 → 等比缩放）。
 * 四指数 + 16 格色块带（紫优先）+ 结论票数区 + 合规文案。
 * 深色主题 token 与桌面 theme.json dark 一致。
 */
class DockView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var snapshot: Snapshot? = null
    private var statusText = "等待数据"
    private var flashKind: String? = null   // 触发闪烁方向
    private var flashOn = false

    // 设计坐标：宽与桌面一致；高从 350f 收到 288f —— 结论框底 284f + 4f，
    // 与「指数末行→结论框」的 5f 间距同量级，消除 v20 删图二后残留的 66f 空白。
    private val DW = 480f
    private val DH = 288f

    // 深色 token（theme.json dark）
    private val C_BG = Color.parseColor("#12151B")
    private val C_PANEL = Color.parseColor("#1C2028")
    private val C_FG = Color.parseColor("#ECEFF4")
    private val C_MUTED = Color.parseColor("#A0A8B5")
    private val C_PURPLE = Color.parseColor("#A874E0")
    private val C_YELLOW = Color.parseColor("#F2C14E")
    private val C_BULL = Color.parseColor("#EF5350")
    private val C_BEAR = Color.parseColor("#4CAF50")
    private val C_BORDER = Color.parseColor("#343B47")
    private val C_ACCENT = Color.parseColor("#6E9BFF")

    fun update(snap: Snapshot?, status: String, newAlert: String? = null) {
        snapshot = snap
        statusText = status
        if (newAlert != null) {
            flashKind = newAlert
            flashOn = true
            postDelayed({ flashOn = false; invalidate() }, 3000)
        }
        invalidate()
    }

    // 等比自适应：宽按父容器，高按 480:350 设计比自动算，避免非等比拉伸变形
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val h = (w * DH / DW).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 统一缩放 + 居中：设计坐标等比映射到实际画布，不留形变
        val scale = min(width / DW, height / DH)
        val dx = (width - DW * scale) / 2f
        val dy = (height - DH * scale) / 2f
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        // 背景
        fill(canvas, 0f, 0f, DW, DH, C_BG)

        // 标题栏
        text(canvas, "大盘共振指示窗", 8f, 20f, 17f, C_FG, bold = true)
        val bar = snapshot?.barTime?.takeLast(8) ?: "--:--:--"
        textRight(canvas, "15m · $bar", 465f, 20f, 13f, C_MUTED)

        // 状态条
        fill(canvas, 8f, 28f, 472f, 50f, C_PANEL)
        fill(canvas, 14f, 35f, 22f, 43f, C_ACCENT)
        text(canvas, statusText, 28f, 47f, 14f, C_FG)

        // 四指数区：与桌面 market_dock.py 同一套三段分区，避免色块与实时价重叠。
        // 名称 x=10..91；16 格 x=91..270（格子末端 270）；点数/涨幅右对齐到 470。
        val y0Base = 56f
        val rowH = 34f
        val blockW = 10f
        val blockGap = 1f
        val blockX0 = 91f
        val blockH = 10f
        for (i in 0 until 4) {
            val y0 = y0Base + i * rowH
            val item = snapshot?.indices?.getOrNull(i)
            // 名称
            val name = item?.name ?: MarketEngine.INDICES[i].second
            text(canvas, name, 10f, y0 + 24f, 15f, C_FG)
            // 16 格色块带
            val history = item?.history ?: emptyList()
            val n = history.size.coerceAtMost(MarketEngine.HISTORY_BARS)
            for (k in 0 until MarketEngine.HISTORY_BARS) {
                val bx = blockX0 + k * (blockW + blockGap)
                val by = y0 + 10f
                val cell = if (k < MarketEngine.HISTORY_BARS - n || n == 0) null
                           else history[k - (MarketEngine.HISTORY_BARS - n)]
                // 触发信号色优先：该 bar 曾触发共振看多→红、看空→绿；
                // signal 绑定在 bar 上，随 16 格滚动保持触发时颜色，其他格维持原紫/黄/空。
                val color = when (cell?.signal) {
                    "bullish" -> C_BULL
                    "bearish" -> C_BEAR
                    else -> when {
                        cell?.purple == true -> C_PURPLE   // 紫优先：紫黄共存只画紫
                        cell?.yellow == true -> C_YELLOW
                        else -> C_PANEL
                    }
                }
                fill(canvas, bx, by, bx + blockW, by + blockH, color)
                border(canvas, bx, by, bx + blockW, by + blockH, C_BORDER)
            }
            // 用户要求：色块即信息载体，去掉"紫/黄"等状态汉字；腾出的空间并入 16 格色块带。
            // 实时价优先：开盘后点数/涨跌幅取当前价；信号/色块/结论仍取已完成 bar
            val dispClose = item?.liveClose ?: item?.close
            val dispPrev = item?.livePrevClose ?: item?.prevClose
            val closeVal = dispClose
            val close = closeVal?.let { String.format("%.2f", it) } ?: "--"
            // A股惯例：涨红跌绿平白；昨收缺失或平盘用中性色
            val closeColor = when {
                closeVal == null || dispPrev == null -> C_FG
                closeVal - dispPrev > 0.005 -> C_BULL
                closeVal - dispPrev < -0.005 -> C_BEAR
                else -> C_FG
            }
            // 涨幅百分比：与点数同色，拼在点数后（昨收缺失/为0则不显示）
            val pct = if (closeVal != null && dispPrev != null && dispPrev != 0.0) {
                val v = (closeVal - dispPrev) / dispPrev * 100.0
                if (kotlin.math.abs(v) < 0.005) "0.00%"
                else String.format("%+.2f%%", v)
            } else ""
            // 数值与涨幅统一右对齐到 470：点数在前、涨幅在后，整段避开色块带末端。
            // v24：股价与涨幅之间留固定间距，避免两者挤在一起（与自选股行同一口径）。
            val priceText = if (pct.isNotEmpty()) "$close      $pct" else close
            textRight(canvas, priceText, 470f, y0 + 24f, 14f, closeColor)
            // 分隔线
            fill(canvas, 8f, y0 + rowH - 2f, 472f, y0 + rowH - 1f, C_BORDER)
        }

        // 结论与票数区
        val cy0 = y0Base + 4 * rowH + 4f
        fill(canvas, 8f, cy0, 472f, cy0 + 88f, C_PANEL)
        border(canvas, 8f, cy0, 472f, cy0 + 88f,
            if (flashOn && flashKind == "bullish") C_BULL
            else if (flashOn && flashKind == "bearish") C_BEAR
            else C_BORDER)

        text(canvas, "整体结论", 16f, cy0 + 20f, 13f, C_MUTED)
        // 最近一次触发时间：移到结论框右上角（右对齐 465，与左侧"整体结论"不再争同一行中段）。
        // v21 剔除原 purple/state/15m 英文口径行，时间独占右上角；看多红/看空绿，取 bar 的 HH:MM。
        val lastSig = snapshot?.lastSignal
        if (lastSig != null) {
            val hm = if (lastSig.bar.length >= 16) lastSig.bar.substring(11, 16) else lastSig.bar
            val lsText = (if (lastSig.side == "bullish") "看多 " else "看空 ") + hm
            val lsColor = if (lastSig.side == "bullish") C_BULL else C_BEAR
            textRight(canvas, lsText, 465f, cy0 + 20f, 13f, lsColor)
        }
        val conclusion = snapshot?.conclusion ?: "neutral"
        // 中性态按最近一次触发方向显示持仓提示（用户 2026-12-21 15:55）：
        // 看多后、下次看空前 → 持股待涨（红）；看空后、下次看多前 → 持币观望（绿）。
        // lastSignal 与顶部触发时间、红/绿格严格同源；无触发或占位态仍为中性灰。
        val lastSide = snapshot?.lastSignal?.side
        val (word, wcolor) = when (conclusion) {
            "bullish" -> "看多" to C_BULL
            "bearish" -> "看空" to C_BEAR
            else -> when (lastSide) {
                "bullish" -> "持股待涨" to C_BULL
                "bearish" -> "持币观望" to C_BEAR
                else -> "中性" to C_MUTED
            }
        }
        // 与桌面端一致：结论词整框居中，大字旁不再放置票数/阈值说明。
        drawCentered(canvas, word, 8f, cy0 + 28f, 472f, cy0 + 68f, 30f, wcolor, bold = true)

        val votes = snapshot?.votes
        if (votes != null) {
            text(canvas, "买 ${votes.buy}/${votes.total} · 卖 ${votes.sell}/${votes.total}",
                16f, cy0 + 76f, 13f, C_FG)
        }
        val active = snapshot?.active?.let {
            if (it == "bullish") "已确认看多" else if (it == "bearish") "已确认看空" else ""
        } ?: ""
        textRight(canvas, active, 465f, cy0 + 76f, 12f, C_MUTED)
        // v21：原 mode 英文行（purple/state/15m）与触发时间重叠，已剔除；口径仍由快照字段承载，不再绘制。

        // 图二两行（底部合规文案 + 票数结论行）已按用户要求剔除，
        // 原位置改为下方的自选股窗口；合规声明保留在页面最底部提示文字中。

        canvas.restore()
    }

    private fun fill(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        c.drawRect(RectF(l, t, r, b), paint)
    }

    private fun border(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = 1f
        c.drawRect(RectF(l, t, r, b), paint)
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.textSize = size
        paint.isFakeBoldText = bold
        paint.textAlign = Paint.Align.LEFT
        c.drawText(s, x, y, paint)
    }

    private fun textRight(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.textSize = size
        paint.isFakeBoldText = false
        paint.textAlign = Paint.Align.RIGHT
        c.drawText(s, x, y, paint)
    }

    /** 在给定矩形内水平、垂直居中绘制文本（基线按 FontMetrics 校正）。 */
    private fun drawCentered(
        c: Canvas, s: String, l: Float, t: Float, r: Float, b: Float,
        size: Float, color: Int, bold: Boolean = false,
    ) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.textSize = size
        paint.isFakeBoldText = bold
        paint.textAlign = Paint.Align.CENTER
        val fm = paint.fontMetrics
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(s, cx, cy, paint)
    }
}
