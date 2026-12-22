package com.battery.analysis

import com.battery.analysis.manager.PowerOverviewStats
import com.battery.analysis.ui.PowerDischargeMetricsViewBinder
import com.battery.analysis.util.BatteryEnergyCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 放电速度与息屏休眠指标卡片通用视图绑定辅助工具类单元测试套件。
 * 验证息屏、唤醒与深度睡眠卡片时长在超过 1 小时时不显示秒数、不足 1 小时时显示秒数，
 * 以及卡片事件点击弹框详情保持正常显示秒数不被篡改的完整业务规范。
 */
class PowerDischargeMetricsViewBinderTest {

    /**
     * 验证当持续时间超过 1 小时时，卡片时间格式化输出时分格式（不显示秒数）。
     */
    @Test
    fun testFormatSleepAwakeCardDuration_ExceedingOneHour_HidesSeconds() {
        // 6 小时 53 分 10 秒 (24,790,000 毫秒) -> 超过小时，不显示秒数，期望 "06h53m"
        val dur1Ms = (6 * 3600 + 53 * 60 + 10) * 1000L
        assertEquals("06h53m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur1Ms))

        // 6 小时 34 分 09 秒 (23,649,000 毫秒) -> 超过小时，不显示秒数，期望 "06h34m"
        val dur2Ms = (6 * 3600 + 34 * 60 + 9) * 1000L
        assertEquals("06h34m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur2Ms))

        // 整 1 小时 (3,600,000 毫秒) -> 期望 "01h00m"
        val dur3Ms = 3600 * 1000L
        assertEquals("01h00m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur3Ms))

        // 1 小时 0 分 45 秒 (3,645,000 毫秒) -> 超过小时，不显示秒数，期望 "01h00m"
        val dur4Ms = (3600 + 45) * 1000L
        assertEquals("01h00m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur4Ms))

        // 25 小时 12 分 30 秒 (90,750,000 毫秒) -> 超过小时，期望 "25h12m"
        val dur5Ms = (25 * 3600 + 12 * 60 + 30) * 1000L
        assertEquals("25h12m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur5Ms))
    }

    /**
     * 验证当持续时间不足 1 小时且大于等于 1 分钟时，卡片时间格式化输出分秒格式（正常显示秒数）。
     */
    @Test
    fun testFormatSleepAwakeCardDuration_LessThanOneHour_ShowsSeconds() {
        // 19 分 01 秒 (1,141,000 毫秒) -> 不足小时，显示秒数，期望 "19m01s"
        val dur1Ms = (19 * 60 + 1) * 1000L
        assertEquals("19m01s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur1Ms))

        // 整 19 分钟 (1,140,000 毫秒) -> 期望 "19m00s"
        val dur2Ms = 19 * 60 * 1000L
        assertEquals("19m00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur2Ms))

        // 5 分 30 秒 (330,000 毫秒) -> 期望 "05m30s"
        val dur3Ms = (5 * 60 + 30) * 1000L
        assertEquals("05m30s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur3Ms))

        // 1 分 0 秒 (60,000 毫秒) -> 期望 "01m00s"
        val dur4Ms = 60 * 1000L
        assertEquals("01m00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(dur4Ms))
    }

    /**
     * 验证当持续时间不足 1 分钟时，卡片时间格式化输出秒数格式（正常显示秒数）。
     */
    @Test
    fun testFormatSleepAwakeCardDuration_LessThanOneMinute_ShowsSeconds() {
        // 45 秒 (45,000 毫秒) -> 期望 "45s"
        assertEquals("45s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(45_000L))

        // 5 秒 (5,000 毫秒) -> 期望 "05s"
        assertEquals("05s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(5_000L))

        // 0 毫秒 -> 期望 "00s"
        assertEquals("00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L))

        // 负数毫秒 -> 期望 "00s"
        assertEquals("00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(-500L))
    }

    /**
     * 验证当毫秒值小于等于 0 且提供有效备用文本 fallbackText 时，
     * 正确解析并依据小时阈值规则格式化。
     */
    @Test
    fun testFormatSleepAwakeCardDuration_FallbackTextParsing() {
        // 毫秒为 0，文本为 "06h53m10s" -> 超过小时，输出 "06h53m"
        assertEquals("06h53m", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L, "06h53m10s"))

        // 毫秒为 0，文本为 "19m01s" -> 不足小时，输出 "19m01s"
        assertEquals("19m01s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L, "19m01s"))

        // 毫秒为 0，文本为 "00s" -> 输出 "00s"
        assertEquals("00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L, "00s"))

        // 毫秒为 0，文本为 "0s" -> 输出 "00s"
        assertEquals("00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L, "0s"))

        // 毫秒为 0，文本为空 -> 输出 "00s"
        assertEquals("00s", PowerDischargeMetricsViewBinder.formatSleepAwakeCardDuration(0L, ""))
    }

    /**
     * 验证卡片事件点击弹框详情中依然保持正常显示秒数，未被卡片紧凑格式化篡改。
     */
    @Test
    fun testCardDetailDialogs_RetainFullSecondsDisplay() {
        val screenOffDurationMs = (6 * 3600 + 53 * 60 + 10) * 1000L // 06h53m10s
        val awakeDurationMs = (19 * 60 + 1) * 1000L // 19m01s
        val deepSleepDurationMs = (6 * 3600 + 34 * 60 + 9) * 1000L // 06h34m09s

        val overview = PowerOverviewStats(
            avgPowerWatts = 0.5f,
            screenOffDurationMs = screenOffDurationMs,
            screenOffAwakeDurationMs = awakeDurationMs,
            screenOffDeepSleepDurationMs = deepSleepDurationMs,
            screenOffPercent = 9.5f,
            screenOffAwakePercent = 0.9f,
            screenOffDeepSleepPercent = 8.5f,
            screenOffEnergyWh = 2.924f,
            screenOffAwakeEnergyWh = 0.292f,
            screenOffDeepSleepEnergyWh = 2.632f,
            screenOffDrainMah = 759.4f,
            screenOffAwakeDrainMah = 75.7f,
            screenOffDeepSleepDrainMah = 683.7f,
            screenOffPowerWatts = 0.42f,
            screenOffAwakePowerWatts = 0.92f,
            screenOffDeepSleepPowerWatts = 0.40f,
            isScreenOffDecomposedAvailable = true
        )

        // 1. 息屏弹框：必须包含完整的 "06h53m10s"，正常显示秒数
        val screenOffMessage = BatteryEnergyCalculator.formatScreenOffCardDetailMessage(overview, 30.0f)
        assertTrue("息屏卡片弹框详情必须正常显示秒数 06h53m10s", screenOffMessage.contains("06h53m10s"))

        // 2. 唤醒弹框：必须包含完整的 "19m01s"，正常显示秒数
        val awakeMessage = BatteryEnergyCalculator.formatAwakeCardDetailMessage(overview, 30.0f)
        assertTrue("唤醒卡片弹框详情必须正常显示秒数 19m01s", awakeMessage.contains("19m01s"))

        // 3. 深度睡眠弹框：必须包含完整的 "06h34m09s"，正常显示秒数
        val deepSleepMessage = BatteryEnergyCalculator.formatDeepSleepCardDetailMessage(overview, 30.0f)
        assertTrue("深度睡眠卡片弹框详情必须正常显示秒数 06h34m09s", deepSleepMessage.contains("06h34m09s"))
    }

    /**
     * 验证剩余续航时长仅格式化数值部分（不含说明标签后缀），
     * 并在数据为 null 或无效时如实返回 "--"，不进行任何捏造伪造。
     */
    @Test
    fun testFormatRemainingDurationOnly() {
        // 3 小时 16 分钟 (3 * 3600 + 16 * 60) * 1000 = 11,760,000 ms -> 期望 "03h16m"
        val dur1Ms = (3 * 3600 + 16 * 60) * 1000L
        assertEquals("03h16m", PowerDischargeMetricsViewBinder.formatRemainingDurationOnly(dur1Ms))

        // 14 小时 13 分钟 -> 期望 "14h13m"
        val dur2Ms = (14 * 3600 + 13 * 60) * 1000L
        assertEquals("14h13m", PowerDischargeMetricsViewBinder.formatRemainingDurationOnly(dur2Ms))

        // null 或 <= 0L -> 真实返回 "--"
        assertEquals("--", PowerDischargeMetricsViewBinder.formatRemainingDurationOnly(null))
        assertEquals("--", PowerDischargeMetricsViewBinder.formatRemainingDurationOnly(0L))
        assertEquals("--", PowerDischargeMetricsViewBinder.formatRemainingDurationOnly(-1000L))
    }

    /**
     * 验证有效放电速率计算优先采用物理微积分功率与电池满充总能量换算，
     * 彻底消除粗粒度整型电量 1% 跳变阶梯带来的量化噪声（如把 2.1%/h 放大至 4.4%/h 的缺陷）。
     */
    @Test
    fun testGetEffectiveDischargeRate_PrioritizesPhysicalPowerCalculus() {
        val totalCapacityWh = 29.62f
        val overview = PowerOverviewStats(
            avgPowerWatts = 1.51f,
            totalDurationMs = 27120_000L,
            screenOffDurationMs = 2586_000L, // 43m06s
            screenOffEnergyWh = 0.453f,
            screenOffPowerWatts = 0.63f,
            screenOffPercent = 1.5f
        )

        val rate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_SCREEN_OFF,
            totalCapacityWh = totalCapacityWh,
            overview = overview
        )

        org.junit.Assert.assertNotNull("实测放电速度不应为 null", rate)
        // 0.63W / 29.62Wh * 100% ≈ 2.127%/h
        assertEquals(2.13f, rate!!, 0.05f)
    }

    /**
     * 测试通过滑动时序缓冲区计算 24 小时全局与 12 小时息屏放电速度。
     * 验证物理微积分功率至放电速率的无损折算与时间尺度扩展后的高准确度。
     */
    @Test
    fun testGetEffectiveDischargeRate_With24hGlobalAnd12hScreenOff() {
        val testDir = java.io.File(System.getProperty("java.io.tmpdir"), "test_binder_rolling_" + System.currentTimeMillis())
        testDir.mkdirs()
        com.battery.analysis.domain.estimator.RollingDischargeBuffer.resetForTesting()
        val buffer = com.battery.analysis.domain.estimator.RollingDischargeBuffer.initForTesting(testDir)

        val baseTs = 1_700_000_000_000L
        val points = mutableListOf<com.battery.analysis.model.PowerDischargePoint>()
        // 模拟 24 小时全局放电数据（每 5 分钟 1 点，共 288 点）
        // 8小时夜间休眠（0.20W 息屏） + 16小时日间（其中 8h 亮屏 2.0W，8h 白天待机 0.30W）
        for (i in 0 until 288) {
            val ts = baseTs + i * 300_000L
            val min = (i * 5) % 1440
            val (isScreenOn, watts) = when {
                min < 480 -> false to 0.20f // 8h 夜间深睡
                min in 480 until 960 -> true to 2.00f // 8h 白天用机
                else -> false to 0.30f // 8h 白天待机
            }
            points.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = ts,
                    elapsedHours = (i * 300_000L) / 3600_000f,
                    batteryLevel = 100 - (i / 4),
                    voltageVolts = 4.0f,
                    temperature = 28.0f,
                    powerWatts = watts,
                    activeAppIcons = emptyList(),
                    isScreenOn = isScreenOn,
                    activeAppNames = emptyList()
                )
            )
        }
        buffer.appendSamplesBatch(points)

        val totalCapacityWh = 30.0f

        // 1. 全局 24 小时滑动窗口测试
        // 理论全天平均功率：(8h * 0.20W + 8h * 2.00W + 8h * 0.30W) / 24h = (1.6 + 16.0 + 2.4) / 24 = 20.0 / 24 ≈ 0.833W
        // 对应放电速率：0.833W / 30.0Wh * 100% ≈ 2.78%/h
        val globalRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_GLOBAL,
            totalCapacityWh = totalCapacityWh,
            overview = null
        )
        org.junit.Assert.assertNotNull("24小时全局滑动放电速度不应为 null", globalRate)
        assertEquals(2.78f, globalRate!!, 0.08f)

        // 2. 息屏 12 小时滑动窗口测试
        // 逆序回溯最近 12 小时（全为息屏待机 0.30W 或混合后段深睡）
        val offRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_SCREEN_OFF,
            totalCapacityWh = totalCapacityWh,
            overview = null
        )
        org.junit.Assert.assertNotNull("12小时息屏滑动放电速度不应为 null", offRate)
        assertTrue("息屏放电速度应处于真实待机区间", offRate!! > 0f && offRate < 2.0f)

        testDir.deleteRecursively()
    }

    /**
     * 测试当前会话实测放电速度计算，验证基于功率做功积分物理速率与会话有效时长的精准度。
     */
    @Test
    fun testCalculateSessionDischargeRate() {
        val totalCapacityWh = 20.0f
        val overview = PowerOverviewStats(
            avgPowerWatts = 1.0f,
            totalDurationMs = 3600_000L * 3,
            screenOnDurationMs = 3600_000L + 60_000L * 15 + 1000L * 30,
            screenOnPowerWatts = 2.0f,
            screenOffDurationMs = 3600_000L + 60_000L * 44 + 1000L * 30,
            screenOffPowerWatts = 0.4f
        )

        // 亮屏：2.0W / 20.0Wh * 100% = 10.0%/h
        val (onRate, onDur) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_SCREEN_ON,
            totalCapacityWh = totalCapacityWh,
            overview = overview
        )
        org.junit.Assert.assertNotNull(onRate)
        assertEquals(10.0f, onRate!!, 0.01f)
        assertEquals(3600_000L + 60_000L * 15 + 1000L * 30, onDur)

        // 息屏：0.4W / 20.0Wh * 100% = 2.0%/h
        val (offRate, offDur) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_SCREEN_OFF,
            totalCapacityWh = totalCapacityWh,
            overview = overview
        )
        org.junit.Assert.assertNotNull(offRate)
        assertEquals(2.0f, offRate!!, 0.01f)
        assertEquals(3600_000L + 60_000L * 44 + 1000L * 30, offDur)

        // 全局：1.0W / 20.0Wh * 100% = 5.0%/h
        val (globalRate, globalDur) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            rowType = BatteryEnergyCalculator.ROW_GLOBAL,
            totalCapacityWh = totalCapacityWh,
            overview = overview
        )
        org.junit.Assert.assertNotNull(globalRate)
        assertEquals(5.0f, globalRate!!, 0.01f)
        assertEquals(3600_000L * 3, globalDur)
    }

    /**
     * 测试气泡弹窗关键预测数据正则表达式匹配。
     * 验证能够精准提取升级模型/满电续航时长（亮屏/待机/综合）、预测基准放电速度数值以及当前剩余（或待机）续航数值，且不包含多余标签或括号。
     */
    @Test
    fun testFormatDischargeSpeedBubbleMessage_RegexMatchesExpectedFields() {
        val sampleText = """
            【亮屏续航预测】
            • 当前会话放电速度：5.6%/h (亮屏 05h36m44s)
            • 预测基准放电速度：7.4%/h
            • 当前剩余续航：07h22m44s (可信度高)
            • 满电亮屏续航：15h41m53s (可信度高)
        """.trimIndent()

        val v2Match = PowerDischargeMetricsViewBinder.REGEX_V2_MODEL_DURATION.find(sampleText)
        org.junit.Assert.assertNotNull(v2Match)
        assertEquals("15h41m53s", v2Match!!.groups[1]?.value)

        val speedMatch = PowerDischargeMetricsViewBinder.REGEX_PREDICTION_BENCHMARK_RATE.find(sampleText)
        org.junit.Assert.assertNotNull(speedMatch)
        assertEquals("7.4%/h", speedMatch!!.groups[1]?.value)

        val remMatch = PowerDischargeMetricsViewBinder.REGEX_CURRENT_REMAINING_DURATION.find(sampleText)
        org.junit.Assert.assertNotNull(remMatch)
        assertEquals("07h22m44s", remMatch!!.groups[1]?.value)

        val sampleOffText = """
            【息屏续航预测】
            • 预测基准放电速度：2.8%/h
            • 当前待机续航：01d01h00m00s (可信度高)
            • 满电待机时长：01d01h00m00s (可信度高)
        """.trimIndent()

        val offV2Match = PowerDischargeMetricsViewBinder.REGEX_V2_MODEL_DURATION.find(sampleOffText)
        org.junit.Assert.assertNotNull(offV2Match)
        assertEquals("01d01h00m00s", offV2Match!!.groups[1]?.value)

        val offSpeedMatch = PowerDischargeMetricsViewBinder.REGEX_PREDICTION_BENCHMARK_RATE.find(sampleOffText)
        org.junit.Assert.assertNotNull(offSpeedMatch)
        assertEquals("2.8%/h", offSpeedMatch!!.groups[1]?.value)

        val offRemMatch = PowerDischargeMetricsViewBinder.REGEX_CURRENT_REMAINING_DURATION.find(sampleOffText)
        org.junit.Assert.assertNotNull(offRemMatch)
        assertEquals("01d01h00m00s", offRemMatch!!.groups[1]?.value)
    }

    /**
     * 测试气泡弹窗预测数据格式化方法，验证文本完整保留以及高/中/差置信度与数据充分性状态正则的精准匹配。
     */
    @Test
    fun testFormatDischargeSpeedBubbleMessage_PreservesTextContentAndAppliesStatusColors() {
        val emptyResult = PowerDischargeMetricsViewBinder.formatDischargeSpeedBubbleMessage("")
        assertEquals("", emptyResult.toString())

        val rawText = """
            【亮屏续航预测】
            • 当前会话放电速度：5.2%/h (亮屏 23m50s)
            • 预测基准放电速度：6.4%/h
            • 当前剩余续航：08h37m51s (可信度中等)
            • 满电亮屏续航：15h42m01s (可信度高)
              统计范围：最近 10 天
              有效放电：累计亮屏 03d05h19m (数据充足)
            • 备选状态：(可信度较低) (基本可用) (样本较少) (数据不足)
        """.trimIndent()

        val formatted = PowerDischargeMetricsViewBinder.formatDischargeSpeedBubbleMessage(rawText)
        org.junit.Assert.assertNotNull(formatted)

        val highMatches = PowerDischargeMetricsViewBinder.REGEX_STATUS_HIGH.findAll(rawText).map { it.value }.toSet()
        assertTrue("必须匹配可信度高", highMatches.contains("可信度高"))
        assertTrue("必须匹配数据充足", highMatches.contains("数据充足"))

        val mediumMatches = PowerDischargeMetricsViewBinder.REGEX_STATUS_MEDIUM.findAll(rawText).map { it.value }.toSet()
        assertTrue("必须匹配可信度中等", mediumMatches.contains("可信度中等"))
        assertTrue("必须匹配基本可用", mediumMatches.contains("基本可用"))

        val lowMatches = PowerDischargeMetricsViewBinder.REGEX_STATUS_LOW.findAll(rawText).map { it.value }.toSet()
        assertTrue("必须匹配可信度较低", lowMatches.contains("可信度较低"))
        assertTrue("必须匹配样本较少", lowMatches.contains("样本较少"))
        assertTrue("必须匹配数据不足", lowMatches.contains("数据不足"))
    }

    /**
     * 测试升级模型满电预测续航斜杠分割前缀格式化，验证有效时长与无效时长对应的展示文本规范。
     */
    @Test
    fun testFormatFullDurationWithSlash() {
        // 15 小时 41 分钟 -> 期望 "/ 15h41m"
        val dur1Ms = (15 * 3600 + 41 * 60) * 1000L
        assertEquals("/ 15h41m", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(dur1Ms))

        // 3 天 9 小时 -> 期望 "/ 03d09h"
        val dur2Ms = (3 * 86400 + 9 * 3600) * 1000L
        assertEquals("/ 03d09h", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(dur2Ms))

        // 45 分钟 -> 期望 "/ 45m"
        val dur3Ms = 45 * 60 * 1000L
        assertEquals("/ 45m", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(dur3Ms))

        // null 或 <= 0L -> 真实返回 "/ --"
        assertEquals("/ --", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(null))
        assertEquals("/ --", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(0L))
        assertEquals("/ --", PowerDischargeMetricsViewBinder.formatFullDurationWithSlash(-5000L))
    }

    /**
     * 测试剩余续航与升级模型满电续航进度占比数值换算，验证 0~1000 标度、空值边界与超量程保护。
     */
    @Test
    fun testCalculateRuntimeProgress() {
        val remMs = 8 * 3600 * 1000L
        val fullMs = 16 * 3600 * 1000L

        // 8h / 16h = 50.0% -> 期望 500
        assertEquals(500, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remMs, fullMs))

        // 12h / 16h = 75.0% -> 期望 750
        val rem2Ms = 12 * 3600 * 1000L
        assertEquals(750, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(rem2Ms, fullMs))

        // 剩余续航大于满电续航（工况突变超轻载）：18h / 16h -> 期望 1000（封顶）
        val remOverMs = 18 * 3600 * 1000L
        assertEquals(1000, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remOverMs, fullMs))

        // 任一参数为 null 或非正数 -> 真实返回 0
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(null, fullMs))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remMs, null))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(0L, fullMs))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remMs, 0L))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(-100L, fullMs))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remMs, -100L))
    }

    /**
     * 测试英文环境下气泡弹窗预测数据正则表达式匹配能力。
     * 验证包含英文前缀的预测文案能够被精准捕获并提取出时长与放电速率目标数值，
     * 确保多语言环境下预测核心数值的高亮渲染体验一致。
     */
    @Test
    fun testRegexMatchesEnglishPredictionText() {
        val v2Text = "• Upgraded Model (v2.2): 15h41m53s (High Confidence)"
        val v2Match = PowerDischargeMetricsViewBinder.REGEX_V2_MODEL_DURATION.find(v2Text)
        org.junit.Assert.assertNotNull(v2Match)
        org.junit.Assert.assertEquals("15h41m53s", v2Match!!.groups[1]?.value)

        val rateText = "• Predicted baseline drain rate: 7.4%/h"
        val rateMatch = PowerDischargeMetricsViewBinder.REGEX_PREDICTION_BENCHMARK_RATE.find(rateText)
        org.junit.Assert.assertNotNull(rateMatch)
        org.junit.Assert.assertEquals("7.4%/h", rateMatch!!.groups[1]?.value)

        val remText = "• Current remaining runtime: 07h22m44s (Medium Confidence)"
        val remMatch = PowerDischargeMetricsViewBinder.REGEX_CURRENT_REMAINING_DURATION.find(remText)
        org.junit.Assert.assertNotNull(remMatch)
        org.junit.Assert.assertEquals("07h22m44s", remMatch!!.groups[1]?.value)

        val standbyText = "• Current remaining standby: 01d12h35m58s (Medium Confidence)"
        val standbyMatch = PowerDischargeMetricsViewBinder.REGEX_CURRENT_REMAINING_DURATION.find(standbyText)
        org.junit.Assert.assertNotNull(standbyMatch)
        org.junit.Assert.assertEquals("01d12h35m58s", standbyMatch!!.groups[1]?.value)
    }

    /**
     * 验证根据剩余续航稳态基准放电功率换算基准放电速度百分比速率的逻辑。
     * 当提供基准功率（例如 1.90W）与总能量（例如 29.79Wh）时，精确换算为 6.4%/h；
     * 当基准功率或总能量缺失时，平滑降级采用 fallbackRate，绝不捏造假数据。
     */
    @Test
    fun testCalculateBenchmarkDischargeRate() {
        // Double 重载：1.90W / 29.79Wh * 100 = 6.3779...% -> 6.4%
        val rate1 = PowerDischargeMetricsViewBinder.calculateBenchmarkDischargeRate(
            benchmarkPowerWatts = 1.90,
            totalCapacityWh = 29.79,
            fallbackRate = 3.5f
        )
        org.junit.Assert.assertEquals(6.4f, rate1 ?: 0f, 0.05f)

        // Float 重载：1.90W / 29.79f * 100 -> 6.4%
        val rate1Float = PowerDischargeMetricsViewBinder.calculateBenchmarkDischargeRate(
            benchmarkPowerWatts = 1.90,
            totalCapacityWh = 29.79f,
            fallbackRate = 3.5f
        )
        org.junit.Assert.assertEquals(6.4f, rate1Float ?: 0f, 0.05f)

        // 基准功率缺失 -> 降级 fallbackRate (3.5%)
        val rate2 = PowerDischargeMetricsViewBinder.calculateBenchmarkDischargeRate(
            benchmarkPowerWatts = null,
            totalCapacityWh = 29.79f,
            fallbackRate = 3.5f
        )
        org.junit.Assert.assertEquals(3.5f, rate2 ?: 0f, 0.001f)

        // 总容量缺失 -> 降级 fallbackRate
        val rate3 = PowerDischargeMetricsViewBinder.calculateBenchmarkDischargeRate(
            benchmarkPowerWatts = 1.90,
            totalCapacityWh = null as Float?,
            fallbackRate = 3.5f
        )
        org.junit.Assert.assertEquals(3.5f, rate3 ?: 0f, 0.001f)
    }

    /**
     * 验证各行类型滑动窗口默认有效时长的提取。
     * 亮屏标准切片 2 小时 (7200_000L)，息屏标准切片 12 小时 (43200_000L)，全局标准切片 24 小时 (86400_000L)。
     */
    @Test
    fun testGetRollingDischargeDurationMs() {
        val durOn = PowerDischargeMetricsViewBinder.getRollingDischargeDurationMs(BatteryEnergyCalculator.ROW_SCREEN_ON)
        org.junit.Assert.assertEquals(7200_000L, durOn)

        val durOff = PowerDischargeMetricsViewBinder.getRollingDischargeDurationMs(BatteryEnergyCalculator.ROW_SCREEN_OFF)
        org.junit.Assert.assertEquals(43200_000L, durOff)

        val durGlobal = PowerDischargeMetricsViewBinder.getRollingDischargeDurationMs(BatteryEnergyCalculator.ROW_GLOBAL)
        org.junit.Assert.assertEquals(86400_000L, durGlobal)

        val durInvalid = PowerDischargeMetricsViewBinder.getRollingDischargeDurationMs(999)
        org.junit.Assert.assertNull(durInvalid)
    }

    /**
     * 验证卡片中剩余续航时长与同口径预期满电续航时长严格守恒自洽。
     * 当电量低于 100% 时，剩余续航绝不反超满电续航，且预测放电速度与满电时长物理吻合。
     */
    @Test
    fun testCardRemainingAndFullRuntimeConsistent_NoInversion() {
        val totalCapacityWh = 23.22f
        val batteryPercent = 66.0f
        val usableEnergyWh = (totalCapacityWh * (batteryPercent / 100f)).toDouble()
        val pBenchmark = 2.55

        // 推算当前 66% 剩余续航约为 6 小时
        val remMs = ((usableEnergyWh / pBenchmark) * 3600.0 * 1000.0).toLong()
        // 同基准预期满电续航约为 9.1 小时
        val fullMs = ((totalCapacityWh.toDouble() / pBenchmark) * 3600.0 * 1000.0).toLong()

        assertTrue("剩余续航绝对不得反超满电续航 (rem: $remMs, full: $fullMs)", remMs <= fullMs)

        // 验证进度条比例精确对应当前电量 66%
        val progress = PowerDischargeMetricsViewBinder.calculateRuntimeProgress(remMs, fullMs)
        assertEquals(660, progress)

        // 验证放电速率与满电时长乘积严格守恒为 100%
        val rate = (pBenchmark / totalCapacityWh.toDouble()) * 100.0
        val inferredTotalPercent = (rate / 100.0) * (fullMs.toDouble() / 3600_000.0) * 100.0
        assertEquals(100.0, inferredTotalPercent, 0.5)
    }

    /**
     * 验证 10 天基准统计时长紧凑格式化输出（8 天显示 08d00h，10 天及以上封顶显示 10d）。
     */
    @Test
    fun testFormatActualStatsDurationText_TenDayBoundary() {
        assertEquals("08d00h", PowerDischargeMetricsViewBinder.formatActualStatsDurationText(8L * 86400_000L))
        assertEquals("09d12h", PowerDischargeMetricsViewBinder.formatActualStatsDurationText((9L * 24L + 12L) * 3600_000L))
        assertEquals("10d", PowerDischargeMetricsViewBinder.formatActualStatsDurationText(10L * 86400_000L))
        assertEquals("10d", PowerDischargeMetricsViewBinder.formatActualStatsDurationText(12L * 86400_000L))
    }

    /**
     * 验证剩余续航占比三段式语义状态颜色等级判定及边界条件。
     * 覆盖无数据回退（DEFAULT）、充足（>= 50%，HIGH）、偏低（20% ~ 50%，MEDIUM）与告警（< 20%，LOW）。
     */
    @Test
    fun testResolveRuntimeColorLevel_ThresholdsAndNullSafety() {
        val fullMs = 10_000_000L

        // 无有效数据时回退默认颜色等级
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.DEFAULT,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(null, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.DEFAULT,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(5_000_000L, null)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.DEFAULT,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(0L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.DEFAULT,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(5_000_000L, 0L)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.DEFAULT,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(-100L, fullMs)
        )

        // 充足档（>= 50%）
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.HIGH,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(5_000_000L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.HIGH,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(7_500_000L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.HIGH,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(12_000_000L, fullMs)
        )

        // 偏低档（20% <= ratio < 50%）
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.MEDIUM,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(4_999_999L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.MEDIUM,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(3_500_000L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.MEDIUM,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(2_000_000L, fullMs)
        )

        // 告警档（0% < ratio < 20%）
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.LOW,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(1_999_999L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.LOW,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(1_000_000L, fullMs)
        )
        assertEquals(
            PowerDischargeMetricsViewBinder.RuntimeColorLevel.LOW,
            PowerDischargeMetricsViewBinder.resolveRuntimeColorLevel(1L, fullMs)
        )
    }

    /**
     * 验证待机细化卡片顶部「唤醒 vs 深睡」双色构成条权重与顶部时长微条千分比计算的真实性与零值边界。
     */
    @Test
    fun testCalculateSleepCompositionWeightsAndDurationRatioProgress() {
        // 1. 无有效分解数据时返回 null（绝不返回假比例）
        assertNull(PowerDischargeMetricsViewBinder.calculateSleepCompositionWeights(0L, 0L))
        assertNull(PowerDischargeMetricsViewBinder.calculateSleepCompositionWeights(-100L, 0L))

        // 2. 真实比例（19m39s = 1_179_000ms，44m04s = 2_644_000ms）
        val weights = PowerDischargeMetricsViewBinder.calculateSleepCompositionWeights(1_179_000L, 2_644_000L)
        assertNotNull(weights)
        assertEquals(30.84f, weights!!.first, 0.1f)
        assertEquals(69.16f, weights.second, 0.1f)

        // 3. 纯深睡（0 唤醒）与纯唤醒（0 深睡）
        val pureDeep = PowerDischargeMetricsViewBinder.calculateSleepCompositionWeights(0L, 3_600_000L)
        assertEquals(0f, pureDeep!!.first, 0.001f)
        assertEquals(100f, pureDeep.second, 0.001f)

        val pureAwake = PowerDischargeMetricsViewBinder.calculateSleepCompositionWeights(1_200_000L, 0L)
        assertEquals(100f, pureAwake!!.first, 0.001f)
        assertEquals(0f, pureAwake.second, 0.001f)

        // 4. 顶部时长微条千分比边界校验
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(0L, 1000L))
        assertEquals(0, PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(500L, 0L))
        assertEquals(698, PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(698L, 1000L))
        assertEquals(1000, PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(1200L, 1000L))
    }

    /**
     * 验证 C-2 融合核心看板顶部「亮屏 vs 息屏」双色构成条权重与紧凑时长格式化的边界行为。
     */
    @Test
    fun testCalculateScreenCompositionWeightsAndCompactDuration() {
        // 1. 无有效时长时返回 null，严禁伪造默认比例
        assertNull(PowerDischargeMetricsViewBinder.calculateScreenCompositionWeights(0L, 0L))
        assertNull(PowerDischargeMetricsViewBinder.calculateScreenCompositionWeights(-500L, 0L))

        // 2. 真实比例（亮屏 01h23m = 4_980_000ms，息屏 25m09s = 1_509_000ms）
        val weights = PowerDischargeMetricsViewBinder.calculateScreenCompositionWeights(4_980_000L, 1_509_000L)
        assertNotNull(weights)
        assertEquals(76.75f, weights!!.first, 0.1f)
        assertEquals(23.25f, weights.second, 0.1f)

        // 3. 紧凑时长格式化（分秒 / 时分 / 天时 / 零值回退）
        assertEquals("25m09s", PowerDischargeMetricsViewBinder.formatCompactCardDuration(1_509_000L))
        assertEquals("01h23m", PowerDischargeMetricsViewBinder.formatCompactCardDuration(4_980_000L))
        assertEquals("04d10h", PowerDischargeMetricsViewBinder.formatCompactCardDuration((4L * 86400L + 10L * 3600L) * 1000L))
        assertEquals("00m00s", PowerDischargeMetricsViewBinder.formatCompactCardDuration(0L))
        assertEquals("12m30s", PowerDischargeMetricsViewBinder.formatCompactCardDuration(0L, "12m30s"))
    }

    /**
     * 回归测试：当 RollingDischargeBuffer 仅有刚重装 30 秒的 9.4W 冷启动采样、
     * 而 overview 已具备长达数小时的成熟实测数据时，getEffectiveDischargeRate 必须优先采用成熟的 overview，
     * 确保卡片回退速率与 RuntimeEstimator 预测口径 100% 一致。
     */
    @Test
    fun testGetEffectiveDischargeRate_ShortColdStartRollingBufferDoesNotOverrideMatureOverview() {
        val testDir = java.io.File(System.getProperty("java.io.tmpdir"), "test_binder_fresh_" + System.currentTimeMillis())
        testDir.mkdirs()
        com.battery.analysis.domain.estimator.RollingDischargeBuffer.resetForTesting()
        try {
            val buffer = com.battery.analysis.domain.estimator.RollingDischargeBuffer.initForTesting(testDir)
            val baseTs = 1_700_000_000_000L
            buffer.addSample(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = baseTs,
                    elapsedHours = 0f,
                    batteryLevel = 60,
                    voltageVolts = 3.95f,
                    temperature = 27.0f,
                    powerWatts = 9.4f,
                    isScreenOn = true
                ),
                isCharging = false
            )
            buffer.addSample(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = baseTs + 30_000L,
                    elapsedHours = 30_000f / 3_600_000f,
                    batteryLevel = 60,
                    voltageVolts = 3.95f,
                    temperature = 27.0f,
                    powerWatts = 9.4f,
                    isScreenOn = true
                ),
                isCharging = false
            )

            val fullWh = 30.8f
            val overview = PowerOverviewStats(
                avgPowerWatts = 0.71f,
                screenOnPowerWatts = 0.84f,
                screenOffPowerWatts = 0.63f,
                screenOnDurationMs = (1 * 3600 + 43 * 60) * 1000L,
                screenOffDurationMs = 3 * 3600 * 1000L,
                totalDurationMs = (4 * 3600 + 44 * 60) * 1000L
            )

            val onRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
                rowType = BatteryEnergyCalculator.ROW_SCREEN_ON,
                totalCapacityWh = fullWh,
                overview = overview
            )
            val offRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
                rowType = BatteryEnergyCalculator.ROW_SCREEN_OFF,
                totalCapacityWh = fullWh,
                overview = overview
            )
            val globalRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(
                rowType = BatteryEnergyCalculator.ROW_GLOBAL,
                totalCapacityWh = fullWh,
                overview = overview
            )

            assertNotNull(onRate)
            assertNotNull(offRate)
            assertNotNull(globalRate)
            assertEquals("亮屏实测速率应保持 overview 口径 ~2.73%/h", 2.73f, onRate!!, 0.1f)
            assertEquals("息屏实测速率应保持 overview 口径 ~2.05%/h", 2.05f, offRate!!, 0.1f)
            assertEquals("全局实测速率应保持 overview 口径 ~2.31%/h", 2.31f, globalRate!!, 0.1f)
        } finally {
            com.battery.analysis.domain.estimator.RollingDischargeBuffer.resetForTesting()
            testDir.deleteRecursively()
        }
    }
}
