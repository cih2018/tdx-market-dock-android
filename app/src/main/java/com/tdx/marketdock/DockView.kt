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
 * 四指数 + 12 格色块带（紫优先）+ 结论票数区 + 合规文案。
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

    // 设计坐标（与桌面一致）
    private val DW = 480f
    private val DH = 350f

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

        // 四指数区
        val y0Base = 56f
        val rowH = 34f
        val blockW = 12f
        val blockGap = 2f
        val blockX0 = 130f
        val blockH = 14f
        for (i in 0 until 4) {
            val y0 = y0Base + i * rowH
            val item = snapshot?.indices?.getOrNull(i)
            // 名称
            val name = item?.name ?: MarketEngine.INDICES[i].second
            text(canvas, name, 10f, y0 + 24f, 15f, C_FG)
            // 12 格色块带
            val history = item?.history ?: emptyList()
            val n = history.size.coerceAtMost(MarketEngine.HISTORY_BARS)
            for (k in 0 until MarketEngine.HISTORY_BARS) {
                val bx = blockX0 + k * (blockW + blockGap)
                val by = y0 + 10f
                val cell = if (k < MarketEngine.HISTORY_BARS - n || n == 0) null
                           else history[k - (MarketEngine.HISTORY_BARS - n)]
                // 触发信号色优先：该 bar 曾触发共振看多→红、看空→绿；
                // signal 绑定在 bar 上，随 12 格滚动保持触发时颜色，其他格维持原紫/黄/空。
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
            // 信号标签：紫优先；无信号时不画文字（色块带全灰已表达该状态）
            if (item?.purple == true || item?.yellow == true) {
                val label = if (item.purple == true) "紫" else "黄"
                text(canvas, label, 312f, y0 + 24f, 14f, C_FG, bold = true)
            }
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
            // 数值与涨幅拆开右对齐画：涨幅贴右缘 470，数值退到 404，留出约 20px 间距
            if (pct.isNotEmpty()) {
                textRight(canvas, pct, 470f, y0 + 24f, 14f, closeColor)
                textRight(canvas, close, 404f, y0 + 24f, 14f, closeColor)
            } else {
                textRight(canvas, close, 470f, y0 + 24f, 14f, closeColor)
            }
            // 分隔线
            fill(canvas, 8f, y0 + rowH - 2f, 472f, y0 + rowH - 1f, C_BORDER)
        }

        // 结论与票数区
        val cy0 = y0Base + 4 * rowH + 4f
        fill(canvas, 8f, cy0, 472f, cy0 + 78f, C_PANEL)
        border(canvas, 8f, cy0, 472f, cy0 + 78f,
            if (flashOn && flashKind == "bullish") C_BULL
            else if (flashOn && flashKind == "bearish") C_BEAR
            else C_BORDER)

        text(canvas, "整体结论", 16f, cy0 + 20f, 13f, C_MUTED)
        val conclusion = snapshot?.conclusion ?: "neutral"
        val (word, wcolor) = when (conclusion) {
            "bullish" -> "看多" to C_BULL
            "bearish" -> "看空" to C_BEAR
            else -> "中性" to C_MUTED
        }
        text(canvas, word, 16f, cy0 + 52f, 30f, wcolor, bold = true)

        val votes = snapshot?.votes
        if (votes != null) {
            textRight(canvas, "买 ${votes.buy}/${votes.total}", 300f, cy0 + 34f, 15f, C_BULL)
            textRight(canvas, "卖 ${votes.sell}/${votes.total}", 300f, cy0 + 56f, 15f, C_BEAR)
        }
        val active = snapshot?.active?.let {
            if (it == "bullish") "已确认看多" else if (it == "bearish") "已确认看空" else ""
        } ?: ""
        textRight(canvas, active, 465f, cy0 + 56f, 12f, C_MUTED)

        // 合规文案
        text(canvas, "仅为技术信号提示，不构成投资建议 · 行情可能延迟", 10f, DH - 8f, 12f, C_MUTED)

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
}
