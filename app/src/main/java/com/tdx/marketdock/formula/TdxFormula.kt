package com.tdx.marketdock.formula

import com.tdx.marketdock.model.Bar
import kotlin.math.abs
import kotlin.math.max

/**
 * 通达信公式引擎 —— **逐字复刻** 桌面 market_collector.py 的纯 numpy 实现。
 *
 * 任何修改都必须跑 FormulaGoldenTest 与桌面 compute() 的金标准逐值比对，
 * 保证四指数 purple/yellow/no_yellow/buy/sell 与桌面完全一致。
 *
 * 对应 Python 函数：_init / EMA / SMA / MA / HHV / LLV / REF / DIV / B /
 *                   alternating_gate / compute
 */
object TdxFormula {

    fun init(x: DoubleArray): DoubleArray {
        val out = DoubleArray(x.size)
        if (x.isNotEmpty() && x[0].isFinite()) out[0] = x[0]
        return out
    }

    fun ema(x: DoubleArray, n: Int): DoubleArray {
        val a = 2.0 / (n + 1.0)
        val out = init(x)
        for (i in 1 until x.size) {
            val v = if (x[i].isFinite()) x[i] else out[i - 1]
            out[i] = a * v + (1.0 - a) * out[i - 1]
        }
        return out
    }

    fun sma(x: DoubleArray, n: Int, m: Int): DoubleArray {
        val out = init(x)
        for (i in 1 until x.size) {
            val v = if (x[i].isFinite()) x[i] else out[i - 1]
            out[i] = (m * v + (n - m) * out[i - 1]) / n
        }
        return out
    }

    fun ma(x: DoubleArray, n: Int): DoubleArray {
        // **必须与 numpy 的 np.mean(x[i-n+1:i+1]) 同求和顺序**：
        // 桌面用切片求和，滚动累加在精确相等处会有 ~1e-12 差异，
        // 导致 c2=(ma_prev<=ma_now) 在临界 bar 翻转（sz399006 218 实测）。逐段重算保证逐值一致。
        val out = DoubleArray(x.size) { Double.NaN }
        for (i in x.indices) {
            if (i >= n - 1) {
                var sum = 0.0
                for (j in i - n + 1..i) sum += x[j]
                out[i] = sum / n
            }
        }
        return out
    }

    fun hhv(x: DoubleArray, n: Int): DoubleArray {
        val out = DoubleArray(x.size)
        for (i in x.indices) {
            var mx = Double.NEGATIVE_INFINITY
            for (j in max(0, i - n + 1)..i) if (x[j] > mx) mx = x[j]
            out[i] = mx
        }
        return out
    }

    fun llv(x: DoubleArray, n: Int): DoubleArray {
        val out = DoubleArray(x.size)
        for (i in x.indices) {
            var mn = Double.POSITIVE_INFINITY
            for (j in max(0, i - n + 1)..i) if (x[j] < mn) mn = x[j]
            out[i] = mn
        }
        return out
    }

    fun ref(x: DoubleArray, n: Int): DoubleArray {
        val out = DoubleArray(x.size) { Double.NaN }
        if (n < x.size) {
            for (i in n until x.size) out[i] = x[i - n]
        }
        return out
    }

    /** numpy.divide(a, b, out=default, where=abs(b)>1e-12)；b 非有限也按 default */
    fun div(a: DoubleArray, b: DoubleArray, default: Double = 0.0): DoubleArray =
        DoubleArray(a.size) { i ->
            if (abs(b[i]) > 1e-12 && a[i].isFinite() && b[i].isFinite()) a[i] / b[i] else default
        }

    /** B(col, i)：i<0 从尾部算；越界或非有限返回 false */
    fun b(col: BooleanArray, i: Int = -1): Boolean {
        var idx = i
        if (idx < 0) idx += col.size
        return idx in col.indices && col[idx]
    }

    /** 买卖交替门控（与 Python alternating_gate 逐字一致） */
    data class GateResult(
        val buy: BooleanArray,
        val sell: BooleanArray,
        val buyRaw: BooleanArray,
        val sellRaw: BooleanArray,
        val armedBuy: Boolean,
        val armedSell: Boolean,
    )

    fun alternatingGate(purple: BooleanArray, yellow: BooleanArray): GateResult {
        val n = purple.size
        val buyRaw = BooleanArray(n)
        val sellRaw = BooleanArray(n)
        for (i in 0 until n) {
            buyRaw[i] = purple[i] && !(i > 0 && purple[i - 1])
            sellRaw[i] = (i > 0 && yellow[i - 1]) && !yellow[i]
        }
        val buyOut = BooleanArray(n)
        val sellOut = BooleanArray(n)
        var armedBuy = false
        var armedSell = false
        for (i in 0 until n) {
            val bb = buyRaw[i]
            val ss = sellRaw[i]
            if (bb) {
                if (armedBuy) {
                    buyOut[i] = true
                    armedBuy = false
                    armedSell = true
                } else {
                    armedSell = true
                }
            }
            if (ss) {
                if (armedSell) {
                    sellOut[i] = true
                    armedSell = false
                    armedBuy = true
                } else {
                    armedBuy = true
                }
            }
        }
        return GateResult(buyOut, sellOut, buyRaw, sellRaw, armedBuy, armedSell)
    }

    /** compute() 完整结果（对应 Python compute 返回 dict 的关键字段） */
    data class ComputeResult(
        val time: List<String>,
        val close: DoubleArray,
        val open: DoubleArray,
        val yellow: BooleanArray,
        val purple: BooleanArray,
        val noYellow: BooleanArray,
        val buy: BooleanArray,
        val sell: BooleanArray,
        val buyRaw: BooleanArray,
        val sellRaw: BooleanArray,
    )

    /** 紫/黄柱公式 —— 严格按 Python compute(rows) 的语句顺序逐字复刻 */
    fun compute(rows: List<Bar>): ComputeResult {
        val n = rows.size
        val H = DoubleArray(n) { rows[it].high }
        val L = DoubleArray(n) { rows[it].low }
        val C = DoubleArray(n) { rows[it].close }
        val O = DoubleArray(n) { rows[it].open }

        // DIFF = EMA(C,8)-EMA(C,13); DEA = EMA(DIFF,5)
        val emaC8 = ema(C, 8)
        val emaC13 = ema(C, 13)
        val diffFinal = DoubleArray(n) { emaC8[it] - emaC13[it] }
        val dea = ema(diffFinal, 5)

        // rsv = DIV(C-LLV(L,8), HHV(H,8)-LLV(L,8), 50)*100 ; K=SMA(rsv,3,1); D=SMA(K,3,1)
        val llv8 = llv(L, 8)
        val hhv8 = hhv(H, 8)
        val rsvNum8 = DoubleArray(n) { C[it] - llv8[it] }
        val rsvDen8 = DoubleArray(n) { hhv8[it] - llv8[it] }
        val rsvDiv8 = div(rsvNum8, rsvDen8, 50.0)
        val rsvArr = DoubleArray(n) { rsvDiv8[it] * 100.0 }
        val k = sma(rsvArr, 3, 1)
        val d = sma(k, 3, 1)

        // LC=REF(C,1); up/dn; CBA1/CBA2
        val lc = ref(C, 1)
        val up = DoubleArray(n) { max(C[it] - lc[it], 0.0) }
        val dn = DoubleArray(n) { abs(C[it] - lc[it]) }
        val up5 = sma(up, 5, 1)
        val dn5 = sma(dn, 5, 1)
        val up13 = sma(up, 13, 1)
        val dn13 = sma(dn, 13, 1)
        val cba1 = div(up5, dn5, 0.0)
        val cba2 = div(up13, dn13, 0.0)
        for (i in 0 until n) { cba1[i] *= 100.0; cba2[i] *= 100.0 }

        // rsv13 = DIV(-(HHV(H,13)-C), HHV(H,13)-LLV(L,13), 0)*100
        val hhv13 = hhv(H, 13)
        val llv13 = llv(L, 13)
        val rsv13num = DoubleArray(n) { -(hhv13[it] - C[it]) }
        val rsv13den = DoubleArray(n) { hhv13[it] - llv13[it] }
        val rsv13div = div(rsv13num, rsv13den, 0.0)
        val rsv13 = DoubleArray(n) { rsv13div[it] * 100.0 }
        val zj1 = sma(rsv13, 3, 1)
        val zj2 = sma(zj1, 3, 1)

        // BBI = (MA(C,3)+MA(C,6)+MA(C,12)+MA(C,24))/4
        val ma3 = ma(C, 3)
        val ma6 = ma(C, 6)
        val ma12 = ma(C, 12)
        val ma24 = ma(C, 24)
        val bbi = DoubleArray(n) { (ma3[it] + ma6[it] + ma12[it] + ma24[it]) / 4.0 }

        // MTM / MMS / MMM
        val mtm = DoubleArray(n) { C[it] - lc[it] }
        val absMtm = DoubleArray(n) { abs(mtm[it]) }
        val mms = div(ema(ema(mtm, 5), 3), ema(ema(absMtm, 5), 3), 0.0)
        val mmm = div(ema(ema(mtm, 13), 8), ema(ema(absMtm, 13), 8), 0.0)
        for (i in 0 until n) { mms[i] *= 100.0; mmm[i] *= 100.0 }

        // SK = EMA(MAV,13)-EMA(MAV,34); SD = EMA(SK,5)
        val mav = DoubleArray(n) { (2.0 * C[it] + H[it] + L[it]) / 4.0 }
        val emaMav13 = ema(mav, 13)
        val emaMav34 = ema(mav, 34)
        val skArr = DoubleArray(n) { emaMav13[it] - emaMav34[it] }
        val sd = ema(skArr, 5)

        // ma5 / ma_prev
        val ma5 = ma(C, 5)
        val maPrev = ref(ma5, 1)

        // zl / sh
        val xyz3 = DoubleArray(n) { (2.0 * C[it] + H[it] + L[it]) / 4.0 }
        val hhv34 = hhv(H, 34)
        val llv34 = llv(L, 34)
        val den34 = DoubleArray(n) { hhv34[it] - llv34[it] }
        val zlNum = DoubleArray(n) { xyz3[it] - llv34[it] }
        val zlBase = div(zlNum, den34, 50.0)
        for (i in 0 until n) zlBase[i] *= 100.0
        val zl = ema(zlBase, 13)
        val shBase = DoubleArray(n) {
            if (it > 0) 0.667 * zl[it - 1] + 0.333 * zl[it] else 0.333 * zl[it]
        }
        val sh = ema(shBase, 2)

        // 条件与紫/黄柱
        val c1 = BooleanArray(n) { skArr[it] > sd[it] }
        val c2 = BooleanArray(n) { maPrev[it] <= ma5[it] }
        val c3 = BooleanArray(n) { zl[it] > sh[it] }
        val yellow = BooleanArray(n) { c1[it] && c2[it] && c3[it] }
        val purple = BooleanArray(n) {
            yellow[it] && diffFinal[it] > dea[it] && k[it] > d[it] && cba1[it] > cba2[it] &&
                    zj1[it] > zj2[it] && C[it] > bbi[it] && mms[it] > mmm[it]
        }
        val noYellow = BooleanArray(n) { !yellow[it] }

        val gate = alternatingGate(purple, yellow)

        return ComputeResult(
            time = rows.map { it.day },
            close = C, open = O,
            yellow = yellow, purple = purple, noYellow = noYellow,
            buy = gate.buy, sell = gate.sell,
            buyRaw = gate.buyRaw, sellRaw = gate.sellRaw,
        )
    }
}
