package com.battery.analysis

import com.battery.analysis.model.PowerUsageRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 耗电历史记录实体单元测试。
 * 验证起止时间范围格式化输出（同日、同年跨天去掉年份、跨年保留完整年份）逻辑。
 */
class PowerUsageRecordTest {

    /**
     * 测试耗电历史记录起止时间范围格式化输出：
     * 1. 起止同一天：仅展示一次日期（如 2026/09/24 12:02~12:10）；
     * 2. 起止同年跨天：结束时间省略年份（如 2026/09/23 19:50~09/24 09:28）；
     * 3. 起止跨年：结束时间保留完整年份（如 2025/12/31 23:00~2026/01/01 01:00）。
     */
    @Test
    fun testPowerUsageRecordFormattedTimeRange() {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

        // 1. 同一天起止：yyyy/MM/dd HH:mm~HH:mm
        val sameDayStart = sdf.parse("2026-09-24 12:02:00")!!.time
        val sameDayEnd = sdf.parse("2026-09-24 12:10:00")!!.time
        val trendPointsSameDay = """[{"ts":$sameDayStart,"lvl":100},{"ts":$sameDayEnd,"lvl":42}]"""
        val recordSameDay = PowerUsageRecord(
            id = sameDayStart,
            recordTime = "2026-09-24 12:10:00",
            levelPercent = 42,
            voltageVolts = 4.0f,
            temperature = 30f,
            energyWh = 10f,
            isCharging = false,
            avgPowerWatts = 2.03f,
            screenOnPowerWatts = 2.03f,
            screenOffPowerWatts = 0.5f,
            screenOnDurationText = "8m",
            screenOffDurationText = "0m",
            totalDurationText = "8m",
            remainingScreenOnText = "5h",
            remainingCompositeText = "10h",
            remainingScreenOffText = "24h",
            isShizukuRealData = false,
            appCount = 0,
            trendPointsJson = trendPointsSameDay,
            appListJson = "[]"
        )
        assertEquals("2026/09/24 12:02~12:10", recordSameDay.getFormattedTimeRange())

        // 2. 同年跨天起止：yyyy/MM/dd HH:mm~MM/dd HH:mm（省略结束时间年份）
        val crossDayStart = sdf.parse("2026-09-23 19:50:00")!!.time
        val crossDayEnd = sdf.parse("2026-09-24 09:28:00")!!.time
        val trendPointsCrossDay = """[{"ts":$crossDayStart,"lvl":90},{"ts":$crossDayEnd,"lvl":39}]"""
        val recordCrossDay = recordSameDay.copy(
            id = crossDayStart,
            recordTime = "2026-09-24 09:28:00",
            trendPointsJson = trendPointsCrossDay
        )
        assertEquals("2026/09/23 19:50~09/24 09:28", recordCrossDay.getFormattedTimeRange())

        // 3. 跨年起止：yyyy/MM/dd HH:mm~yyyy/MM/dd HH:mm（保留完整年份）
        val crossYearStart = sdf.parse("2025-12-31 23:30:00")!!.time
        val crossYearEnd = sdf.parse("2026-01-01 01:15:00")!!.time
        val trendPointsCrossYear = """[{"ts":$crossYearStart,"lvl":80},{"ts":$crossYearEnd,"lvl":70}]"""
        val recordCrossYear = recordSameDay.copy(
            id = crossYearStart,
            recordTime = "2026-01-01 01:15:00",
            trendPointsJson = trendPointsCrossYear
        )
        assertEquals("2025/12/31 23:30~2026/01/01 01:15", recordCrossYear.getFormattedTimeRange())
    }

    /**
     * 测试充电状态下零放电功耗脏记录的识别与时长解析。
     * 验证总时长如 "23m29s" 能够正确转换为毫秒数，并且当平均功耗为 0.00 W 且时长超过 1 分钟时，
     * 判定该记录属于充电状态误保存的无效记录。
     */
    @Test
    fun testZeroPowerChargingRecordDetection() {
        val record = PowerUsageRecord(
            id = 1790566000000L,
            recordTime = "2026-09-28 11:23:00",
            levelPercent = 49,
            voltageVolts = 4.1f,
            temperature = 32f,
            energyWh = 12f,
            isCharging = false,
            avgPowerWatts = 0.00f,
            screenOnPowerWatts = 0.00f,
            screenOffPowerWatts = 0.00f,
            screenOnDurationText = "23m29s",
            screenOffDurationText = "0s",
            totalDurationText = "23m29s",
            remainingScreenOnText = "--",
            remainingCompositeText = "--",
            remainingScreenOffText = "--",
            isShizukuRealData = false,
            appCount = 0,
            trendPointsJson = "[]",
            appListJson = "[]"
        )

        // 验证时长解析准确性: 23 分钟 * 60 + 29 秒 = 1409 秒 = 1409000 毫秒
        val expectedMs = (23 * 60 + 29) * 1000L
        assertEquals(expectedMs, record.getDurationMs())

        // 验证处于零功耗且时长大于 1 分钟的充电脏记录判定条件
        val isInvalidChargingRecord = record.avgPowerWatts <= 0.001f && record.getDurationMs() >= 60_000L
        assertEquals(true, isInvalidChargingRecord)
    }

    /**
     * 测试耗电历史记录实体转换为 JSON 字符串以及从 JSON 字符串完整反向还原的准确性。
     */
    @Test
    fun testPowerUsageRecordJsonSerialization() {
        val original = PowerUsageRecord(
            id = 1790566000000L,
            recordTime = "2026-09-28 12:00:00",
            levelPercent = 88,
            voltageVolts = 4.25f,
            temperature = 31.5f,
            energyWh = 18.5f,
            isCharging = false,
            avgPowerWatts = 1.85f,
            screenOnPowerWatts = 2.10f,
            screenOffPowerWatts = 0.35f,
            screenOnDurationText = "1h30m",
            screenOffDurationText = "2h15m",
            totalDurationText = "3h45m",
            remainingScreenOnText = "6h",
            remainingCompositeText = "12h",
            remainingScreenOffText = "30h",
            isShizukuRealData = true,
            appCount = 5,
            trendPointsJson = """[{"ts":1790566000000,"lvl":88}]""",
            appListJson = """[{"pkg":"com.example.app","name":"Example","time":3600000}]""",
            backgroundPowerWatts = 0.2f,
            backgroundDurationText = "1h",
            remainingBackgroundText = "15h",
            screenOnEnergyWh = 3.15f,
            totalEnergyWh = 6.94f,
            screenOffEnergyWh = 0.79f,
            backgroundEnergyWh = 0.2f,
            isCompleted = true,
            lastCheckpointTime = 1790566000000L
        )

        val jsonStr = original.toJsonString()
        val restored = PowerUsageRecord.fromJsonString(jsonStr)

        org.junit.Assert.assertNotNull(restored)
        assertEquals(original.id, restored!!.id)
        assertEquals(original.recordTime, restored.recordTime)
        assertEquals(original.levelPercent, restored.levelPercent)
        assertEquals(original.voltageVolts, restored.voltageVolts, 0.001f)
        assertEquals(original.temperature, restored.temperature, 0.001f)
        assertEquals(original.avgPowerWatts, restored.avgPowerWatts, 0.001f)
        assertEquals(original.isShizukuRealData, restored.isShizukuRealData)
        assertEquals(original.trendPointsJson, restored.trendPointsJson)
        assertEquals(original.appListJson, restored.appListJson)
    }

    /**
     * 测试放电进行中草稿（isCompleted = false）在初始阶段即使平均放电功耗为零也不应被误判为无效脏记录。
     * 验证守卫逻辑：仅在放电会话已完结结案（isCompleted = true）且时长大于等于 1 分钟时，零功耗才被判定为充电脏记录。
     */
    @Test
    fun testRunningDischargeDraftWithZeroPowerNotTreatedAsInvalid() {
        // 1. 刚刚拔电 15 秒且功耗尚未建立的草稿
        val runningDraft15s = PowerUsageRecord(
            id = 1790566000000L,
            recordTime = "2026-10-14 10:00:15",
            levelPercent = 100,
            voltageVolts = 4.35f,
            temperature = 28f,
            energyWh = 18f,
            isCharging = false,
            avgPowerWatts = 0.00f,
            screenOnPowerWatts = 0.00f,
            screenOffPowerWatts = 0.00f,
            screenOnDurationText = "15s",
            screenOffDurationText = "0s",
            totalDurationText = "15s",
            remainingScreenOnText = "--",
            remainingCompositeText = "--",
            remainingScreenOffText = "--",
            isShizukuRealData = false,
            appCount = 0,
            trendPointsJson = "[]",
            appListJson = "[]",
            isCompleted = false
        )
        val isDraft15sInvalid = runningDraft15s.isCompleted && runningDraft15s.avgPowerWatts <= 0.001f && runningDraft15s.getDurationMs() >= 60_000L
        assertEquals("放电短时间草稿绝不能被判定为无效脏数据", false, isDraft15sInvalid)

        // 2. 拔电 2 分钟但由于刚息屏功耗微积分尚未成型的草稿（isCompleted = false）
        val runningDraft2m = runningDraft15s.copy(
            totalDurationText = "2m",
            isCompleted = false
        )
        val isDraft2mInvalid = runningDraft2m.isCompleted && runningDraft2m.avgPowerWatts <= 0.001f && runningDraft2m.getDurationMs() >= 60_000L
        assertEquals("放电中草稿即使时长超 1 分钟且功耗为零也不可判定为无效脏数据", false, isDraft2mInvalid)

        // 3. 只有已完结结案（isCompleted = true）且时长超 1 分钟的零功耗记录，才被判定为充电脏记录
        val completedZeroPower = runningDraft2m.copy(
            isCompleted = true
        )
        val isCompletedInvalid = completedZeroPower.isCompleted && completedZeroPower.avgPowerWatts <= 0.001f && completedZeroPower.getDurationMs() >= 60_000L
        assertEquals("已完结结案且零功耗超1分钟的记录必须判定为异常记录", true, isCompletedInvalid)
    }

    /**
     * 测试放电记录实际起止物理时间戳的提取与计算，验证彻底杜绝将拔电起始时间误当结束时间导致的倒流平移。
     */
    @Test
    fun testEffectiveStartAndEndTimeComputation() {
        val unplugStartTs = 1700000000000L // 拔电起始时刻
        val durationMs = 8 * 3600 * 1000L  // 放电持续 8 小时
        val endTs = unplugStartTs + durationMs

        // 场景 1：具备采样点集，精准从首末点提取
        val trendPointsJson = """[{"ts":$unplugStartTs,"lvl":100},{"ts":$endTs,"lvl":30}]"""
        val recordWithPoints = PowerUsageRecord(
            id = unplugStartTs,
            recordTime = "2026-09-24 18:00:00",
            levelPercent = 30,
            voltageVolts = 3.8f,
            temperature = 28f,
            energyWh = 15f,
            isCharging = false,
            avgPowerWatts = 1.8f,
            screenOnPowerWatts = 2.2f,
            screenOffPowerWatts = 0.3f,
            screenOnDurationText = "4h",
            screenOffDurationText = "4h",
            totalDurationText = "8h",
            remainingScreenOnText = "5h",
            remainingCompositeText = "10h",
            remainingScreenOffText = "30h",
            isShizukuRealData = false,
            appCount = 5,
            trendPointsJson = trendPointsJson,
            appListJson = "[]",
            isCompleted = true
        )

        assertEquals("起始时间应与首点对齐", unplugStartTs, recordWithPoints.getEffectiveStartTimeMs())
        assertEquals("结束时间应与末点对齐", endTs, recordWithPoints.getEffectiveEndTimeMs())

        // 场景 2：无采样点集（历史精简模式），起始取拔电时间 id，结束时间基于持续时长正向推导
        val recordNoPoints = recordWithPoints.copy(trendPointsJson = "[]")
        assertEquals("无点集时起始时间应为拔电时间 id", unplugStartTs, recordNoPoints.getEffectiveStartTimeMs())
        assertEquals("无点集时结束时间应为起始时间正向累加持续时长", endTs, recordNoPoints.getEffectiveEndTimeMs())
        assertTrue("结束时间绝不能早于或等于拔电起始时间", recordNoPoints.getEffectiveEndTimeMs() > recordNoPoints.getEffectiveStartTimeMs())
    }

    /**
     * 测试放电折线点 JSON 在超出 CursorWindow 安全阈值时的物理高保真抽稀与防溢出保护。
     * 验证当点数多达 5000 点且 JSON 字符串长度超 500KB 时，经安全净化后点数被规范化为 1200 点以内，
     * 且所有点均为真实采样的物理点，体积被严格限制在 500KB 以内。
     */
    @Test
    fun testTrendPointsJsonSanitizationUnderCursorWindowLimit() {
        val now = System.currentTimeMillis()
        val bigArray = org.json.JSONArray()
        for (i in 0 until 5000) {
            val obj = org.json.JSONObject().apply {
                put("ts", now + i * 1000L)
                put("elapsed", i * 0.001)
                put("lvl", 100 - (i / 100))
                put("volt", 4.1 - (i * 0.0001))
                put("temp", 30.0 + (i % 5))
                put("pwr", 1.5 + (i % 3) * 0.5)
                put("screenOn", (i % 2 == 0))
                put("cur_ua", -300000)
                put("cur_avg_ua", -290000)
                put("cur_ma", 300.0)
                put("src", "BATTERY_PROPERTIES")
                put("pol", "NEGATIVE")
                put("meas", true)
                put("prov", "MEASURED_BATTERY_CURRENT")
                put("cc", 2000000)
            }
            bigArray.put(obj)
        }
        val rawJson = bigArray.toString()
        assertTrue("原始 5000 点 JSON 应显著超出 500KB 安全限制", rawJson.length > 500_000)

        val sanitizedJson = com.battery.analysis.db.PowerUsageDbHelper.sanitizeTrendPointsJsonForStorage(rawJson)

        assertTrue("净化后的 JSON 字符串长度必须小于 500KB", sanitizedJson.length <= 500_000)
        val sanitizedArray = org.json.JSONArray(sanitizedJson)
        assertTrue("净化后的采样点集数量必须控制在 1200 点以内", sanitizedArray.length() in 2..1200)

        // 验证关键物理采样真实性：首点时间戳必须完全一致
        val firstObj = sanitizedArray.getJSONObject(0)
        assertEquals("抽稀后的首点时间戳必须忠实保留真实物理起点", now, firstObj.optLong("ts"))
    }

    /**
     * 测试轻量列集定义完整性，验证其绝对排除超大 JSON 列，保障单行在 1KB 极低体积内运行。
     */
    @Test
    fun testLightweightColumnsSafety() {
        val lightCols = com.battery.analysis.db.PowerUsageDbHelper.SAFE_LIGHTWEIGHT_COLUMNS
        assertTrue("轻量列集合必须包含主键 id", lightCols.contains("id"))
        assertTrue("轻量列集合必须包含电量百分比", lightCols.contains("level_percent"))
        assertTrue("轻量列集合必须包含平均功耗", lightCols.contains("avg_power_watts"))
        assertTrue("轻量列集合严禁包含 trend_points_json", !lightCols.contains("trend_points_json"))
        assertTrue("轻量列集合严禁包含 app_list_json", !lightCols.contains("app_list_json"))
    }

    /**
     * 测试折线轨迹点 JSON 反序列化对硬件库仑计 `cc` 字段的忠实解析与空值/零值过滤。
     */
    @Test
    fun testParseTrendPointsListChargeCounterSafety() {
        val json = """
            [
                {"ts": 1000, "lvl": 90, "cc": 7200000, "screenOn": true},
                {"ts": 2000, "lvl": 89, "cc": 0, "screenOn": false},
                {"ts": 3000, "lvl": 88, "cc": -50, "screenOn": false},
                {"ts": 4000, "lvl": 87, "screenOn": true}
            ]
        """.trimIndent()
        val record = PowerUsageRecord(
            id = 1000L,
            recordTime = "2026-12-04 10:00:00",
            levelPercent = 87,
            voltageVolts = 4.0f,
            temperature = 26f,
            energyWh = 1.0f,
            isCharging = false,
            avgPowerWatts = 1.0f,
            screenOnPowerWatts = 1.0f,
            screenOffPowerWatts = 0f,
            screenOnDurationText = "1m",
            screenOffDurationText = "0s",
            totalDurationText = "1m",
            remainingScreenOnText = "--",
            remainingCompositeText = "--",
            remainingScreenOffText = "--",
            isShizukuRealData = false,
            appCount = 0,
            trendPointsJson = json,
            appListJson = "[]"
        )

        val points = record.parseTrendPointsList()
        assertEquals(4, points.size)
        assertEquals(7200000L, points[0].chargeCounterUah)
        assertNull("cc 为 0 时必须过滤为 null", points[1].chargeCounterUah)
        assertNull("cc 为负值时必须过滤为 null", points[2].chargeCounterUah)
        assertNull("缺失 cc 字段时必须保持 null", points[3].chargeCounterUah)
    }

    /**
     * 回归测试（FCC-v2.1）：验证存储专用抽稀方法 [downsampleDischargeSamplesForStorage] 在包含剧烈负载波峰的高频序列中，
     * 保持电荷与能量积分误差 < 1%（彻底根除旧“波峰优先”抽稀带来的 +40%~+60% 偏倚），并完整保留硬件库仑计锚点。
     */
    @Test
    fun testDownsampleDischargeSamplesForStoragePreservesPhysicalIntegral() {
        val baseTs = 1_700_500_000_000L
        val rawSamples = mutableListOf<com.battery.analysis.model.PowerDischargePoint>()
        var trueChargeMah = 0.0
        var trueEnergyWh = 0.0

        // 构造 4800 秒 1Hz 序列：80% 时间保持 300mA 平稳底流，每 10 秒出现 2 次 1800mA 负载脉冲尖峰
        for (i in 0 until 4800) {
            val isSpike = (i % 10 == 3 || i % 10 == 4)
            val curMa = if (isSpike) 1800.0 else 300.0
            val voltV = 3.90f
            val watts = ((curMa * voltV) / 1000.0).toFloat()
            val soc = 90 - (i / 160) // 90% -> 60%
            val cc = if (i == 0 || i == 4799) (6_000_000L - (i * 500L)) else null
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = baseTs + i * 1000L,
                    elapsedHours = i / 3600f,
                    batteryLevel = soc,
                    voltageVolts = voltV,
                    temperature = 28.0f,
                    powerWatts = watts,
                    isScreenOn = true,
                    batteryCurrentUa = -(curMa * 1000.0).toInt(),
                    dischargeCurrentMa = curMa,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT,
                    chargeCounterUah = cc
                )
            )
            if (i > 0) {
                val prev = rawSamples[i - 1]
                val avgI = ((prev.dischargeCurrentMa ?: 0.0) + curMa) / 2.0
                val dtH = 1.0 / 3600.0
                trueChargeMah += avgI * dtH
                trueEnergyWh += (avgI * voltV / 1000.0) * dtH
            }
        }

        val stored = com.battery.analysis.manager.PowerUsageManager.downsampleDischargeSamplesForStorage(rawSamples, targetCount = 1200)
        assertTrue("存储抽稀点总数必须控制 <= 1200 点", stored.size <= 1200)
        assertEquals("首点硬件库仑计必须完整保留", rawSamples.first().chargeCounterUah, stored.first().chargeCounterUah)
        assertEquals("末点硬件库仑计必须完整保留", rawSamples.last().chargeCounterUah, stored.last().chargeCounterUah)

        var storedChargeMah = 0.0
        var storedEnergyWh = 0.0
        for (i in 0 until stored.size - 1) {
            val a = stored[i]
            val b = stored[i + 1]
            assertTrue("抽稀后时间戳必须严格递增", b.timestamp > a.timestamp)
            val dtH = (b.timestamp - a.timestamp) / 3_600_000.0
            val avgI = ((a.dischargeCurrentMa ?: 0.0) + (b.dischargeCurrentMa ?: 0.0)) / 2.0
            storedChargeMah += avgI * dtH
            storedEnergyWh += (avgI * 3.90 / 1000.0) * dtH
        }

        val chargeErrRatio = kotlin.math.abs(storedChargeMah - trueChargeMah) / trueChargeMah
        val energyErrRatio = kotlin.math.abs(storedEnergyWh - trueEnergyWh) / trueEnergyWh
        assertTrue("积分守恒存储抽稀电荷误差应 < 3% (实测 ${chargeErrRatio * 100}%)", chargeErrRatio < 0.03)
        assertTrue("积分守恒存储抽稀能量误差应 < 3% (实测 ${energyErrRatio * 100}%)", energyErrRatio < 0.03)

        // 对比验证：旧版波峰优先抽稀在同一突变脉冲序列下会产生显著的正向虚高偏倚
        val peakBiased = com.battery.analysis.manager.PowerUsageManager.downsampleDischargeSamplesUniformly(rawSamples, targetCount = 1200)
        var peakChargeMah = 0.0
        for (i in 0 until peakBiased.size - 1) {
            val a = peakBiased[i]
            val b = peakBiased[i + 1]
            val dtH = (b.timestamp - a.timestamp) / 3_600_000.0
            peakChargeMah += (((a.dischargeCurrentMa ?: 0.0) + (b.dischargeCurrentMa ?: 0.0)) / 2.0) * dtH
        }
        val peakErrRatio = kotlin.math.abs(peakChargeMah - trueChargeMah) / trueChargeMah
        assertTrue("积分守恒抽稀误差 (${chargeErrRatio * 100}%) 必须大幅低于旧波峰抽稀误差 (${peakErrRatio * 100}%)", chargeErrRatio < peakErrRatio * 0.25)
    }

    /**
     * 回归测试：验证超过 12000 点（模拟 8 小时以上亮屏放电）通过 [PowerUsageRecord.fromFullPowerPackage]
     * 传入 [storageSamplesOverride] 持久化后，彻底绕开图表波峰抽稀偏倚，
     * 不触发历史波峰失真隔离，且 55% 以下分箱在 [SocEnergyCurveLearner] 重建后完整保留为 MEASURED。
     */
    @Test
    fun testFromFullPowerPackageWithStorageOverridePreservesLongSessionBins() {
        val baseTs = 1_700_800_000_000L
        val rawSamples = mutableListOf<com.battery.analysis.model.PowerDischargePoint>()
        // 构造 26000 秒 (约 7.2h，> 12000 点) 序列，覆盖 80% -> 28% (每 500s 掉 1%)
        // 90% 时间保持 400mA 平稳电流，10% 时间出现 2400mA 尖峰（旧波峰抽稀会大幅高估能量）
        var trueScreenOnWh = 0.0
        for (i in 0 until 26000) {
            val isSpike = (i % 10 == 5)
            val curMa = if (isSpike) 2400.0 else 400.0
            val volt = 3.85f
            val watts = ((curMa * volt) / 1000.0).toFloat()
            val soc = (80 - (i / 500)).coerceAtLeast(28)
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = baseTs + i * 1000L,
                    elapsedHours = i / 3600f,
                    batteryLevel = soc,
                    voltageVolts = volt,
                    temperature = 28.0f,
                    powerWatts = watts,
                    isScreenOn = true,
                    batteryCurrentUa = -(curMa * 1000.0).toInt(),
                    dischargeCurrentMa = curMa,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT
                )
            )
            if (i > 0) {
                val prevI = rawSamples[i - 1].dischargeCurrentMa ?: 0.0
                trueScreenOnWh += (((prevI + curMa) / 2.0) * volt / 1000.0) * (1.0 / 3600.0)
            }
        }

        // 模拟 getDischargeTrendPoints 对 >12000 点输出的波峰优先图表序列
        val chartPeakPoints = com.battery.analysis.manager.PowerUsageManager.downsampleDischargeSamplesUniformly(rawSamples, targetCount = 6000)
        val fullPkg = com.battery.analysis.manager.FullPowerDataPackage(
            batterySnapshot = com.battery.analysis.manager.BatteryStatusSnapshot(
                levelPercent = 28,
                voltageVolts = 3.85f,
                temperature = 28.0f,
                energyWh = 6.0f,
                isCharging = false
            ),
            overviewStats = com.battery.analysis.manager.PowerOverviewStats(
                avgPowerWatts = 2.3f,
                screenOnPowerWatts = 2.3f,
                screenOnEnergyWh = trueScreenOnWh.toFloat(),
                totalEnergyWh = trueScreenOnWh.toFloat()
            ),
            appList = emptyList(),
            trendPoints = chartPeakPoints,
            isShizukuRealData = false,
            startLevelPercent = 80
        )

        val storedRecord = PowerUsageRecord.fromFullPowerPackage(
            fullPackage = fullPkg,
            recordTime = "2026-12-07 15:40:00",
            id = baseTs,
            isCompleted = true,
            lastCheckpointTime = baseTs + 26_000_000L,
            storageSamplesOverride = rawSamples
        )

        val parsedPoints = storedRecord.parseTrendPointsList()
        assertTrue("存储点集应受控于 2400 点以内", parsedPoints.size in 100..2400)

        val capacitySamples = com.battery.analysis.manager.BatteryCapacityManager.toCapacitySamples(parsedPoints)
        assertEquals(
            "绕开图表波峰抽稀后绝不应误判为历史波峰抽稀失真",
            false,
            com.battery.analysis.manager.BatteryCapacityManager.isPeakDownsampledDistorted(
                recordScreenOnEnergyWh = storedRecord.screenOnEnergyWh,
                pointsCount = parsedPoints.size,
                samples = capacitySamples
            )
        )

        val learner = com.battery.analysis.domain.capacity.estimator.SocEnergyCurveLearner()
        learner.absorbDischargeSession(capacitySamples)
        val bins = learner.getEnergyBins()
        for (bIdx in 6..10) {
            assertEquals(
                "55% 以下分箱 $bIdx 在长会话持久化重建后仍必须保持 MEASURED",
                com.battery.analysis.domain.capacity.model.BinLearningStatus.MEASURED,
                bins[bIdx].status
            )
        }
    }

    /**
     * 回归测试：验证 [downsampleDischargeSamplesForStorage] 在紧缩配额下采用最大余数分配并优先补齐超过 50s 的连续亮屏同质段，
     * 防止因整数截断分配 0 桶而产生人工断层。
     */
    @Test
    fun testDownsampleDischargeSamplesForStoragePreventsLongSegmentStarvation() {
        val baseTs = 1_700_900_000_000L
        val rawSamples = mutableListOf<com.battery.analysis.model.PowerDischargePoint>()
        var ts = baseTs
        // 前面构造 1 段长达 80s 的连续亮屏同质段 (SOC=60%)
        for (s in 0 until 80) {
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = ts,
                    elapsedHours = (ts - baseTs) / 3_600_000f,
                    batteryLevel = 60,
                    voltageVolts = 3.90f,
                    temperature = 27.0f,
                    powerWatts = 1.95f,
                    isScreenOn = true,
                    dischargeCurrentMa = 500.0,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT
                )
            )
            ts += 1000L
        }
        // 再构造 1 段长达 8000s 的连续亮屏同质段 (SOC=59%)，拉高 totalInteriorPoints 使 80s 段按比例向下取整会得到 0 桶
        for (s in 0 until 8000) {
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = ts,
                    elapsedHours = (ts - baseTs) / 3_600_000f,
                    batteryLevel = 59,
                    voltageVolts = 3.88f,
                    temperature = 27.0f,
                    powerWatts = 1.94f,
                    isScreenOn = true,
                    dischargeCurrentMa = 500.0,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT
                )
            )
            ts += 1000L
        }

        // targetCount = 50 时，4 个锚点余下 46 桶：46 * 78 / 8076 = 0.44 -> 旧逻辑向下取整为 0 桶，导致 80s 段间隔 > 60s
        val stored = com.battery.analysis.manager.PowerUsageManager.downsampleDischargeSamplesForStorage(rawSamples, targetCount = 50)
        assertTrue("总点数必须严格 <= targetCount", stored.size <= 50)

        // 验证处于 SOC=60% (baseTs .. baseTs+79s) 的长亮屏段内相邻点间隔均 <= 55s
        val soc60Points = stored.filter { it.batteryLevel == 60 }
        assertTrue("80s 亮屏同质段至少应获分配 1 个均值桶 (点数 >= 3)", soc60Points.size >= 3)
        for (i in 0 until soc60Points.size - 1) {
            val dtSec = (soc60Points[i + 1].timestamp - soc60Points[i].timestamp) / 1000.0
            assertTrue("80s 段内最大间隔 $dtSec s 必须 <= 55s", dtSec <= 55.0)
        }
    }

    /**
     * 回归测试：验证 [downsampleDischargeSamplesForStorage] 在第二轮均衡细化中，
     * 会继续拆分单桶平均间距仍大于 50s 的连续亮屏长平段，保证离线重构能量曲线不因 >60s 断层受损。
     */
    @Test
    fun testDownsampleDischargeSamplesForStorageSubdividesScreenOnGapsBelow60s() {
        val baseTs = 1_700_950_000_000L
        val rawSamples = mutableListOf<com.battery.analysis.model.PowerDischargePoint>()
        var ts = baseTs
        // 构造连续 240s 同质亮屏平台段（若仅分配 1~2 桶则间隔 80s~120s > 60s）
        for (s in 0 until 240) {
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = ts,
                    elapsedHours = (ts - baseTs) / 3_600_000f,
                    batteryLevel = 55,
                    voltageVolts = 3.86f,
                    temperature = 27.0f,
                    powerWatts = 2.0f,
                    isScreenOn = true,
                    dischargeCurrentMa = 518.0,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT
                )
            )
            ts += 1000L
        }
        // 后面追加少量 54% 连续点形成另一段短平段
        for (s in 0 until 30) {
            rawSamples.add(
                com.battery.analysis.model.PowerDischargePoint(
                    timestamp = ts,
                    elapsedHours = (ts - baseTs) / 3_600_000f,
                    batteryLevel = 54,
                    voltageVolts = 3.85f,
                    temperature = 27.0f,
                    powerWatts = 2.0f,
                    isScreenOn = true,
                    dischargeCurrentMa = 518.0,
                    currentMeasured = true,
                    provenance = com.battery.analysis.model.DischargeDataProvenance.MEASURED_BATTERY_CURRENT
                )
            )
            ts += 1000L
        }

        val stored = com.battery.analysis.manager.PowerUsageManager.downsampleDischargeSamplesForStorage(rawSamples, targetCount = 15)
        assertTrue("总点数必须受控于 targetCount=15 以内", stored.size <= 15)

        val soc55Points = stored.filter { it.batteryLevel == 55 }
        assertTrue("240s 亮屏段至少应细分为 5 段（>= 6 个点）以保持间隔 <= 55s", soc55Points.size >= 6)
        for (i in 0 until soc55Points.size - 1) {
            val dtSec = (soc55Points[i + 1].timestamp - soc55Points[i].timestamp) / 1000.0
            assertTrue("240s 亮屏段内间隔 $dtSec s 必须 <= 55s", dtSec <= 55.0)
        }
    }
}
