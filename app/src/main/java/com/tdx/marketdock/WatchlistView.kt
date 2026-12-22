package com.tdx.marketdock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.tdx.marketdock.engine.WatchlistStore
import com.tdx.marketdock.model.WatchItem
import kotlin.math.min

/**
 * 自选股窗口 —— 每只自选股两行（v21）：
 *   上行：股票名称 + 6 位代码（左），实时价与涨跌幅（右，A 股涨红跌绿）；
 *   下行：16 格色块（紫优先 / 触发红绿），与 DockView 四指数同一套口径。
 * 名称/代码与色块分两行，避免一列塞不下导致字号被压缩；字号与四指数行一致
 * （名称 17f、价格 15f）。设计坐标 480 宽，高度固定 3 行（v25，与最多 3 个标的一致）。
 */
class WatchlistView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var items: List<WatchItem> = emptyList()
    private var statusText = ""
    private var measuredCount = -1

    private val DW = 480f
    private val HEAD = 28f
    private val ROW_H = 48f   // v21 两行：名称+代码 / 16 格色块
    private val BOTTOM = 8f

    private val C_BG = Color.parseColor("#12151B")
    private val C_PANEL = Color.parseColor("#1C2028")
    private val C_FG = Color.parseColor("#ECEFF4")
    private val C_MUTED = Color.parseColor("#A0A8B5")
    private val C_PURPLE = Color.parseColor("#A874E0")
    private val C_YELLOW = Color.parseColor("#F2C14E")
    private val C_BULL = Color.parseColor("#FF0000")
    private val C_BEAR = Color.parseColor("#00FF00")
    // v41：文字沿用原默认红/绿，色块高亮（C_BULL/C_BEAR）保持通达信鲜色
    private val C_BULL_TEXT = Color.parseColor("#EF5350")
    private val C_BEAR_TEXT = Color.parseColor("#4CAF50")
    private val C_BORDER = Color.parseColor("#343B47")
    private val C_ACCENT = Color.parseColor("#6E9BFF")

    fun update(list: List<WatchItem>, status: String = "") {
        items = list
        statusText = status
        // v25：高度已固定不再随行数变化；保留首次 requestLayout 确保按固定高度测量一次。
        if (measuredCount != list.size) {
            measuredCount = list.size
            requestLayout()
        }
        invalidate()
    }

    /** v25：窗口高度固定为 3 行（与 WatchlistStore.MAX_ITEMS 一致），不随标的数量伸缩。 */
    private fun designHeight(): Float = HEAD + WatchlistStore.MAX_ITEMS * ROW_H + BOTTOM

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

        // v23：先用深色底铺满整块 View，盖住 XML background 在 0..8 / 472..480 两条边
        // 露出的面板色（否则视觉上面板铺满 0..480，比结论框宽，边框还会变成"内嵌线条"）。
        // 与 DockView.onDraw 的处理完全一致。
        fill(canvas, 0f, 0f, DW, designHeight(), C_BG)
        // v28：面板底色改为 C_BG(#12151B 纯黑)，与四指数面板底色一致——
        // 原先 8..472 用 C_PANEL(#1C2028 灰蓝) 铺满，看起来像"磨玻璃发白"。
        // 现在整块同为纯黑，无外框/无强调条，只留行间分隔线（行内分隔，非面板外框）。
        // 左右边界仍与 DockView 结论框对齐（x=8..472），宽度口径不变。
        fill(canvas, 8f, 0f, 472f, designHeight(), C_BG)
        // v28：标题字号 15f→18f；精修版 18f→19f；字体放大 19f→22f，始终明显大于股票名称 17f，突出面板标题层级。
        text(canvas, "自选股", 16f, 20f, 22f, C_FG, bold = true)
        textRight(canvas, "${items.size} 只 · ${statusText}", 465f, 20f, 15f, C_MUTED)

        if (items.isEmpty()) {
            text(canvas, "暂无自选股，点下方「+ 添加」加入", 16f, HEAD + 24f, 16f, C_MUTED)
            canvas.restore()
            return
        }

        // v21 两行布局：上行名称+代码 / 实时价，下行 16 格色块。
        // 字号与 DockView 四指数行放大后口径一致（名称 17f、价格 15f），不再压缩。
        val blockW = 10f
        val blockGap = 2f
        val blockX0 = 16f
        val blockYOffset = 27f
        val blockH = 11f
        for (i in items.indices) {
            val item = items[i]
            val y0 = HEAD + i * ROW_H
            val topY = y0 + 19f
            // 上行左：股票名称（实时行情中文名，代码兜底）+ 6 位代码
            val name = if (item.name.isNotBlank() && item.name != item.code) item.name else item.code
            text(canvas, name, 16f, topY, 17f, C_FG)
            if (name != item.code) {
                val codeLabel = item.code.removePrefix("sh").removePrefix("sz").removePrefix("bj")
                // 测量字号跟随名称字号同步放大到 17f，保证代码紧跟名称不重叠
                text(canvas, codeLabel, 16f + measure(name, 17f) + 8f, topY, 13f, C_MUTED)
            }
            // 上行右：实时价与涨跌幅（复用指数行口径：涨红跌绿平白）
            if (item.error != null) {
                textRight(canvas, "取数失败", 465f, topY, 16f, C_MUTED)
            } else {
                val dispClose = item.liveClose ?: item.close
                val dispPrev = item.livePrevClose ?: item.prevClose
                val close = dispClose?.let { String.format("%.2f", it) } ?: "--"
                val closeColor = when {
                    dispClose == null || dispPrev == null -> C_FG
                    dispClose - dispPrev > 0.005 -> C_BULL_TEXT
                    dispClose - dispPrev < -0.005 -> C_BEAR_TEXT
                    else -> C_FG
                }
                val pct = if (dispClose != null && dispPrev != null && dispPrev != 0.0) {
                    val v = (dispClose - dispPrev) / dispPrev * 100.0
                    if (kotlin.math.abs(v) < 0.005) "0.00%"
                    else String.format("%+.2f%%", v)
                } else ""
                // v24：股价与涨幅之间留固定间距，避免两者挤在一起（原仅一个半角空格）。
                val priceText = if (pct.isNotEmpty()) "$close      $pct" else close
                textRight(canvas, priceText, 465f, topY, 15f, closeColor)
            }
            // 下行：16 格色块，整行铺开，不与名称/价格争同一列
            val history = item.history
            val n = history.size.coerceAtMost(16)
            for (k in 0 until 16) {
                val bx = blockX0 + k * (blockW + blockGap)
                val by = y0 + blockYOffset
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
                // 精修版：色块 2f 圆角，靠 gap 分隔；紫优先/触发红绿配色口径不变
                paint.style = Paint.Style.FILL
                paint.color = color
                canvas.drawRoundRect(RectF(bx, by, bx + blockW, by + blockH), 2f, 2f, paint)
            }
            fill(canvas, 8f, y0 + ROW_H - 2f, 472f, y0 + ROW_H - 1f, C_BORDER)
        }
        // v23：左侧强调条已剔除（用户反馈自选股左侧有线条），与结论框保持一致的干净边界。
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

    /** 以给定字号测量文本宽度，用于把代码紧跟在名称后而不重叠。 */
    private fun measure(s: String, size: Float): Float {
        paint.textSize = size
        paint.isFakeBoldText = false
        return paint.measureText(s)
    }
}
