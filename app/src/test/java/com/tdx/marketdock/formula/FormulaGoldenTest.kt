package com.tdx.marketdock.formula

import com.google.gson.JsonParser
import com.tdx.marketdock.model.Bar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 算法一致性金标准测试：读取桌面 market_collector.compute() 生成的 fixture，
 * 跑 Kotlin TdxFormula.compute() 逐值比对 purple/yellow/no_yellow/buy/sell。
 *
 * 任何一项不一致都说明安卓移植偏离桌面，必须修正后才可发布。
 */
class FormulaGoldenTest {

    private fun golden() = javaClass.classLoader!!.getResourceAsStream("golden_formula.json")
        .bufferedReader().use { it.readText() }
        .let { JsonParser.parseString(it).asJsonObject }

    @Test
    fun `compute matches desktop golden for all four indices`() {
        val g = golden()
        for (code in listOf("sh000001", "sz399001", "sz399006", "sh000680")) {
            val obj = g.getAsJsonObject(code)
            val bars = obj.getAsJsonArray("bars").map { el ->
                val o = el.asJsonObject
                Bar(
                    day = o.get("day").asString,
                    open = o.get("open").asDouble,
                    high = o.get("high").asDouble,
                    low = o.get("low").asDouble,
                    close = o.get("close").asDouble,
                    volume = o.get("volume").asDouble,
                )
            }
            val res = TdxFormula.compute(bars)

            assertBoolArray("$code purple", obj.getAsJsonArray("purple"), res.purple)
            assertBoolArray("$code yellow", obj.getAsJsonArray("yellow"), res.yellow)
            assertBoolArray("$code no_yellow", obj.getAsJsonArray("no_yellow"), res.noYellow)
            assertBoolArray("$code buy", obj.getAsJsonArray("buy"), res.buy)
            assertBoolArray("$code sell", obj.getAsJsonArray("sell"), res.sell)
        }
    }

    private fun assertBoolArray(label: String, expected: com.google.gson.JsonArray, actual: BooleanArray) {
        assertEquals("$label length", expected.size(), actual.size)
        var mismatches = 0
        for (i in 0 until actual.size) {
            if (expected[i].asBoolean != actual[i]) {
                mismatches++
                if (mismatches <= 5) System.err.println("$label mismatch at $i: expected=${expected[i].asBoolean} actual=${actual[i]}")
            }
        }
        assertTrue("$label has $mismatches mismatches", mismatches == 0)
    }

    @Test
    fun `purple is subset of yellow`() {
        val g = golden()
        for (code in listOf("sh000001", "sz399001", "sz399006", "sh000680")) {
            val obj = g.getAsJsonObject(code)
            val purple = obj.getAsJsonArray("purple")
            val yellow = obj.getAsJsonArray("yellow")
            for (i in 0 until purple.size()) {
                if (purple[i].asBoolean) {
                    assertTrue("$code purple⊆yellow violated at $i", yellow[i].asBoolean)
                }
            }
        }
    }
}
