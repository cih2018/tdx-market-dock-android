package com.tdx.marketdock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.tdx.marketdock.model.WatchItem
import kotlin.math.min

/**
 * 自选股窗口 —— 每只自选股一行，指标与 DockView 四指数行完全同构：
 *   名称 + 16 格色块（紫优先 / 触发红绿）+ 实时价与涨跌幅（A 股涨红跌绿）。
 * 设计坐标 480 宽，高度按行数自适应（表头 28 + 每行 34 + 底 8）。
 */
class WatchlistView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var items: List<WatchItem> = emptyList()
    private var statusText = ""

    private val DW = 480f
    private val HEAD = 28f
    private val ROW_H = 34f
    private val BOTTOM = 8f

    private val C_PANEL = Color.parseColor("#1C2028")
    private val C_FG = Color.parseColor("#ECEFF4")
    private val C_MUTED = Color.parseColor("#A0A8B5")
    private val C_PURPLE = Color.parseColor("#A874E0")
    private val C_YELLOW = Color.parseColor("#F2C14E")
    private val C_BULL = Color.parseColor("#EF5350")
    private val C_BEAR = Color.parseColor("#4CAF50")
    private val C_BORDER = Color.parseColor("#343B47")
    private val C_ACCENT = Color.parseColor("#6E9BFF")

    fun update(list: List<WatchItem>, status: String = "") {
        items = list
        statusText = status
        invalidate()
    }

    private fun designHeight(): Float = HEAD + maxOf(1, items.size) * ROW_H + BOTTOM

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        setMeasuredDimension(w, (w * designHeight() / DW).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = min(width / DW, height / designHeight())
        canvas.save()
        canvas.scale(scale, scale)

        fill(canvas, 0f, 0f, DW, designHeight(), C_PANEL)
        text(canvas, "自选股", 10f, 20f, 15f, C_FG, bold = true)
        textRight(canvas, "${items.size} 只 · ${statusText}", 470f, 20f, 12f, C_MUTED)

        if (items.isEmpty()) {
            text(canvas, "暂无自选股，点下方「+ 添加」加入", 10f, HEAD + 22f, 13f, C_MUTED)
            canvas.restore()
            return
        }

        // 与 DockView 指数行同一三段分区常量（避免色块与价格重叠）
        val blockW = 10f
        val blockGap = 1f
        val blockX0 = 91f
        val blockH = 10f
        for (i in items.indices) {
            val item = items[i]
            val y0 = HEAD + i * ROW_H
            // 名称：优先实时行情中文名，代码兜底
            val name = if (item.name.isNotBlank() && item.name != item.code) item.name else item.code
            text(canvas, name, 10f, y0 + 24f, 14f, C_FG)

            // 16 格色块带
            val history = item.history
            val n = history.size.coerceAtMost(16)
            for (k in 0 until 16) {
                val bx = blockX0 + k * (blockW + blockGap)
                val by = y0 + 10f
                val cell = if (k < 16 - n || n == 0) null
                           else history[k - (16 - n)]
                val color = when (cell?.signal) {
                    "bullish" -> C_BULL
                    "bearish" -> C_BEAR
                    else -> when {
                        cell?.purple == true -> C_PURPLE
                        cell?.yellow == true -> C_YELLOW
                        else -> C_BORDER
                    }
                }
                fill(canvas, bx, by, bx + blockW, by + blockH, color)
            }

            // 实时价与涨跌幅（复用指数行口径：涨红跌绿平白）
            if (item.error != null) {
                textRight(canvas, "取数失败", 470f, y0 + 24f, 13f, C_MUTED)
            } else {
                val dispClose = item.liveClose ?: item.close
                val dispPrev = item.livePrevClose ?: item.prevClose
                val close = dispClose?.let { String.format("%.2f", it) } ?: "--"
                val closeColor = when {
                    dispClose == null || dispPrev == null -> C_FG
                    dispClose - dispPrev > 0.005 -> C_BULL
                    dispClose - dispPrev < -0.005 -> C_BEAR
                    else -> C_FG
                }
                val pct = if (dispClose != null && dispPrev != null && dispPrev != 0.0) {
                    val v = (dispClose - dispPrev) / dispPrev * 100.0
                    if (kotlin.math.abs(v) < 0.005) "0.00%"
                    else String.format("%+.2f%%", v)
                } else ""
                val priceText = if (pct.isNotEmpty()) "$close $pct" else close
                textRight(canvas, priceText, 470f, y0 + 24f, 13f, closeColor)
            }
            fill(canvas, 8f, y0 + ROW_H - 2f, 472f, y0 + ROW_H - 1f, C_BORDER)
        }
        // 左侧强调条：与状态条同一视觉语言
        fill(canvas, 0f, 0f, 3f, designHeight(), C_ACCENT)
        canvas.restore()
    }

    private fun fill(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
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
