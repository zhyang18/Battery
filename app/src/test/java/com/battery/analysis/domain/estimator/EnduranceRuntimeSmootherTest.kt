package com.battery.analysis.domain.estimator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 电池剩余续航时间时序平滑器 [EnduranceRuntimeSmoother] 单元测试用例集。
 * 覆盖稳态短时刷新防抖、长时放电单调递减、重载突变敏捷收敛、轻载退出非对称阻尼与充电隔离等核心物理场景。
 */
class EnduranceRuntimeSmootherTest {

    private lateinit var smoother: EnduranceRuntimeSmoother

    /**
     * 测试套件初始化准备，每次测试前获取平滑器实例并重置所有时序状态。
     */
    @Before
    fun setUp() {
        smoother = EnduranceRuntimeSmoother.getInstance()
        smoother.reset()
    }

    /**
     * 测试同一分钟内连续刷新时，剩余续航严格跟随挂钟时间单调线性流逝，绝不发生暴涨跳变。
     * 针对图 1 与图 2 现场：原始模型从 10h47m 突变成 11h32m，平滑器必须刚性扣除流逝时间。
     */
    @Test
    fun testSameMinuteRefresh_strictlyMonotonicDecay_noSuddenJump() {
        val baseTs = 1700000000_000L
        val initialRemainingMs = (10 * 3600 + 47 * 60 + 34) * 1000L // 10h47m34s

        // 第一次刷新（确立基线）
        val res1 = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = initialRemainingMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = false,
            recoveryDecayRatio = 0.0,
            batteryLevelPercent = 93.0f
        )
        assertNotNull(res1)
        assertEquals(initialRemainingMs, res1)

        // 2 分 17 秒后（137 秒后，对应图 2），原始算法因瞬态扰动暴涨至 11h32m13s
        val jumpRawTargetMs = (11 * 3600 + 32 * 60 + 13) * 1000L // 11h32m13s (+45分钟)
        val elapsedMs = 137_000L
        val secondTs = baseTs + elapsedMs

        val res2 = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = jumpRawTargetMs,
            currentTimestampMs = secondTs,
            isRegimeChanging = false,
            recoveryDecayRatio = 0.0,
            batteryLevelPercent = 93.0f
        )
        assertNotNull(res2)

        // 核心断言：平滑器必须严格扣除真实流逝的 137 秒，绝不被暴涨的 45 分钟带偏
        val expectedDecayedMs = initialRemainingMs - elapsedMs
        assertEquals("同一分钟内刷新必须严格线性自然衰减", expectedDecayedMs, res2)
    }

    /**
     * 测试使用 1 小时后（模拟图 3 到图 4），即使由于低负载导致瞬时模型目标变大，
     * 平滑器严格执行非对称时间阻尼，剩余续航绝不逆向增长。
     */
    @Test
    fun testOneHourUsage_asymmetricDamping_neverIncreases() {
        val baseTs = 1700000000_000L
        val initialRemainingMs = (10 * 3600 + 11 * 60) * 1000L // 10h11m (图3)

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = initialRemainingMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = false,
            recoveryDecayRatio = 0.0,
            batteryLevelPercent = 86.0f
        )

        // 1 小时后（3600 秒后，图 4），电量降至 78%，但原始推算出现 10h19m（+8分钟）
        val oneHourLaterTs = baseTs + 3600_000L
        val invertedRawTargetMs = (10 * 3600 + 19 * 60) * 1000L // 10h19m

        val resultAfterOneHour = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = invertedRawTargetMs,
            currentTimestampMs = oneHourLaterTs,
            isRegimeChanging = false,
            recoveryDecayRatio = 0.0,
            batteryLevelPercent = 78.0f
        )
        assertNotNull(resultAfterOneHour)

        // 核心断言：输出必须小于等于上一次的结果，彻底杜绝逆向倒涨
        assertTrue(
            "真实放电1小时后剩余续航必须单调递减，当前结果: $resultAfterOneHour, 初始值: $initialRemainingMs",
            resultAfterOneHour!! < initialRemainingMs
        )
    }

    /**
     * 测试重载工况突变激活时（启动大型 3D 游戏，isRegimeChanging = true），
     * 平滑器敏捷且连续地向重载低续航平滑收敛。
     */
    @Test
    fun testHeavyRegimeChange_agileConvergenceToLowEndurance() {
        val baseTs = 1700000000_000L
        val normalRemainingMs = 10 * 3600_000L // 10 小时

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = normalRemainingMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = false
        )

        // 启动大型游戏持续重载做功 60 秒后，瞬时目标续航降至 4 小时
        val gamingTargetMs = 4 * 3600_000L // 4 小时
        val sixtySecLaterTs = baseTs + 60_000L

        val resultDuringGame = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = gamingTargetMs,
            currentTimestampMs = sixtySecLaterTs,
            isRegimeChanging = true // 确立工况跃迁
        )
        assertNotNull(resultDuringGame)

        // 核心断言：平滑器敏捷向 4 小时方向快速收敛，且不发生瞬态断崖（介于 4 小时与 10 小时之间）
        assertTrue("必须快速向下收敛响应游戏高功耗", resultDuringGame!! < normalRemainingMs - 60_000L)
        assertTrue("必须平滑过渡而不直接断崖暴跌至4小时", resultDuringGame >= gamingTargetMs)
    }

    /**
     * 测试物理能量外源注入场景（电池被真实充入电量，电量增加）：
     * 平滑器感知到底层物理做功资本增加，自动以充入后的新电量与新目标确立新基线。
     */
    @Test
    fun testEnergyInjection_resetsBaselineAutomatically() {
        val baseTs = 1700000000_000L
        // 初始电量 50%，剩余续航 5 小时
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = 5 * 3600_000L,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 50.0f
        )

        // 充入电量，电量上升到 80%，根据新电量算出的目标续航为 8 小时
        val afterChargedTs = baseTs + 1800_000L // 30分钟后
        val chargedTargetMs = 8 * 3600_000L

        val resultAfterCharged = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = chargedTargetMs,
            currentTimestampMs = afterChargedTs,
            batteryLevelPercent = 80.0f // 电量被充高
        )

        // 核心断言：感知到能量注入，自动以充入后的物理做功资本确立新基线
        assertEquals("电量增加后必须以新物理能量确立基线", chargedTargetMs, resultAfterCharged)
    }

    /**
     * 测试短时外接连接（如电脑数据传输、车机连接，短时插拔但电量未增加）：
     * 平滑器时序记忆严密保留，绝不发生重置丢失记忆导致初始抖动。
     */
    @Test
    fun testShortPlugWithoutCharge_preservesSmoothingMemory() {
        val baseTs = 1700000000_000L
        val initialMs = 10 * 3600_000L

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = initialMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 70.0f
        )

        // 10 秒后，短时插拔但电量依然是 70%（未充入电量）
        val tenSecLaterTs = baseTs + 10_000L
        val noisyTargetMs = 11 * 3600_000L // 瞬态扰动尝试跳高到 11 小时

        val result = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = noisyTargetMs,
            currentTimestampMs = tenSecLaterTs,
            batteryLevelPercent = 70.0f // 电量未变
        )

        // 核心断言：时序记忆严密保留，严格扣除流逝的 10 秒自然时间，绝不跳高
        assertEquals(initialMs - 10_000L, result)
    }

    /**
     * 测试长时间轻载工况下（结合动态能耗流速 drainRateMultiplier = 0.6x）：
     * 验证平滑器在长时间轻载稳态下以减缓的流速平缓消耗，剩余续航严格单调递减，
     * 既体现轻载耐用性，又彻底绝不发生逆向倒涨升高的违和缺陷。
     */
    @Test
    fun testMonotonicTrapAvoidance_prolongedReadingRecoversSmoothly() {
        val baseTs = 1700000000_000L
        // 游戏重载下的低续航 4 小时
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = 4 * 3600_000L,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )

        // 持续看书 1 小时后，瞬时目标为 15 小时（轻载 0.6x），电量掉到 78%
        val oneHourTs = baseTs + 3600_000L
        val readingTargetMs = 15 * 3600_000L

        val resultAfterOneHour = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = readingTargetMs,
            currentTimestampMs = oneHourTs,
            batteryLevelPercent = 78.0f,
            drainRateMultiplier = 0.6
        )
        assertNotNull(resultAfterOneHour)

        // 核心断言 1：轻载减速消耗，1小时仅扣减36分钟（剩余3h24m），高于纯按1.0倍速扣减的3小时
        assertTrue("轻载0.6倍流速消耗应高于纯按挂钟扣减的3小时", resultAfterOneHour!! > 3 * 3600_000L)
        // 核心断言 2：严格单调递减，绝不发生倒涨反超初始4小时
        assertTrue("未充电状态下绝不允许逆向倒涨超过初始值", resultAfterOneHour <= 4 * 3600_000L)

        // 持续看书第 2 小时
        val twoHourTs = baseTs + 7200_000L
        val resultAfterTwoHours = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = readingTargetMs,
            currentTimestampMs = twoHourTs,
            batteryLevelPercent = 76.0f,
            drainRateMultiplier = 0.6
        )
        assertNotNull(resultAfterTwoHours)
        assertTrue("长时间轻载下严格单调平缓衰减，绝不倒涨升高", resultAfterTwoHours!! <= resultAfterOneHour)
        assertTrue("轻载减速消耗仍高于纯按挂钟流逝扣除的2小时", resultAfterTwoHours > 2 * 3600_000L)
    }

    /**
     * 测试大负载停止后电芯开路电压自然微小回弹（< 0.5%）不被误判为充能注入。
     */
    @Test
    fun testVoltageBounceSmallHysteresis_doesNotResetBaseline() {
        val baseTs = 1700000000_000L
        val initialMs = 10 * 3600_000L

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = initialMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )

        // 30 秒后，大负载停止导致电压空载回弹 0.2%（80.0% -> 80.2%）
        val bounceTs = baseTs + 30_000L
        val noisyTargetMs = 12 * 3600_000L

        val result = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = noisyTargetMs,
            currentTimestampMs = bounceTs,
            batteryLevelPercent = 80.2f // 回弹 0.2%，未达到 0.5% 注入门限
        )

        // 核心断言：未达到 0.5% 门限，不触发重锚，依然严格扣除 30 秒自然时间
        assertEquals("微小电压回弹不重置基线，保持时序平滑", initialMs - 30_000L, result)
    }

    /**
     * 测试亮屏、息屏待机与全局综合三维度在平滑器内部的时序状态完全隔离，互不串扰。
     */
    @Test
    fun testTripleDimensions_independentStateIsolation() {
        val baseTs = 1700000000_000L
        val onMs = 6 * 3600_000L      // 亮屏 6 小时
        val offMs = 30 * 3600_000L    // 息屏待机 30 小时
        val globalMs = 14 * 3600_000L // 全局综合 14 小时

        // 分别建立三维度的基线状态
        val initialOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = onMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )
        val initialOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = offMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )
        val initialGlobal = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_GLOBAL,
            rawTargetRemainingMs = globalMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )

        assertEquals(onMs, initialOn)
        assertEquals(offMs, initialOff)
        assertEquals(globalMs, initialGlobal)

        // 60 秒后，亮屏发生重载突变导致原始推算骤降至 3 小时，但息屏与全局原始物理输入保持稳定
        val secondTs = baseTs + 60_000L
        val heavyOnMs = 3 * 3600_000L

        val smoothedOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = heavyOnMs,
            currentTimestampMs = secondTs,
            isRegimeChanging = true, // 亮屏重载突变
            batteryLevelPercent = 79.8f
        )
        val smoothedOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = offMs,
            currentTimestampMs = secondTs,
            isRegimeChanging = false, // 息屏不突变
            batteryLevelPercent = 79.8f
        )
        val smoothedGlobal = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_GLOBAL,
            rawTargetRemainingMs = globalMs,
            currentTimestampMs = secondTs,
            isRegimeChanging = true, // 全局跟随亮屏突变
            batteryLevelPercent = 79.8f
        )

        assertNotNull(smoothedOn)
        assertNotNull(smoothedOff)
        assertNotNull(smoothedGlobal)

        // 断言 1：亮屏敏捷响应重载，明显低于挂钟扣减后的 6h - 60s
        assertTrue("亮屏重载应敏捷下调", smoothedOn!! < onMs - 60_000L)

        // 断言 2：息屏待机状态完全隔离，未受亮屏突变影响，严格自然线性扣除 60 秒
        assertEquals("息屏待机严格自然线性衰减，免受亮屏突变污染", offMs - 60_000L, smoothedOff)

        // 断言 3：全局综合响应联动突变
        assertTrue("全局维度跟随工况突变敏捷下调", smoothedGlobal!! <= globalMs - 60_000L)
    }

    /**
     * 测试单维度重置接口仅重置指定维度的平滑记忆，其他维度的时序平滑不受任何影响。
     */
    @Test
    fun testResetDimension_onlyAffectsTargetDimension() {
        val baseTs = 1700000000_000L
        val onMs = 8 * 3600_000L
        val offMs = 40 * 3600_000L

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = onMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 90.0f
        )
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = offMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 90.0f
        )

        // 单独重置亮屏维度
        smoother.resetDimension(EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON)

        // 30 秒后刷新
        val secondTs = baseTs + 30_000L
        val newOnMs = 7 * 3600_000L
        val secondOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = newOnMs,
            currentTimestampMs = secondTs,
            batteryLevelPercent = 90.0f
        )
        val secondOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = offMs,
            currentTimestampMs = secondTs,
            batteryLevelPercent = 90.0f
        )

        // 核心断言：亮屏因重置而以 newOnMs 为新基线重新确立；息屏保持历史时序并扣除 30 秒自然时间
        assertEquals("亮屏被单独重置后以新值确立基准", newOnMs, secondOn)
        assertEquals("息屏未被重置，保持历史平滑自然扣除30秒", offMs - 30_000L, secondOff)
    }

    /**
     * 测试动态能耗流速模型（重载加速流逝）：
     * 玩游戏 5 分钟（300秒），功耗倍率为 3.0x（如 6.0W / 2.0W），
     * 剩余续航应按 3 倍速线性加速消耗 15 分钟（从 8h 00m 降至 7h 45m），
     * 绝不因 5 分钟的短时游戏将整个续航断崖式拉崩至 3 小时。
     */
    @Test
    fun testDynamicDrainRate_heavyWorkloadAcceleratesTimeDecay() {
        val baseTs = 1700000000_000L
        val initialMs = 8 * 3600_000L // 8h 00m

        // 初次确立 8 小时基准
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = initialMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 80.0f
        )

        // 玩游戏 5 分钟（300 秒，对应 15 分钟能耗衰减），电量从 80.0% 消耗至 77.5%
        val fiveMinutesTs = baseTs + 300_000L
        val targetBaseMs = (7 * 3600 + 45 * 60) * 1000L // 对应消耗 0.5Wh 后的真实基线 7h 45m

        val resultAfterFiveMinutes = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = targetBaseMs,
            currentTimestampMs = fiveMinutesTs,
            isRegimeChanging = true, // 重载突变
            batteryLevelPercent = 77.5f,
            drainRateMultiplier = 3.0 // 3倍速加速消耗
        )
        assertNotNull(resultAfterFiveMinutes)

        // 核心断言 1：经过 5 分钟 3 倍速做功，表显时间精确扣除 15 分钟，稳定在 7h 45m
        assertEquals("5分钟重载游戏按3倍流速消耗15分钟续航", targetBaseMs, resultAfterFiveMinutes)

        // 核心断言 2：绝不发生由于 5 分钟游戏腰斩至 3 小时 15 分的短视外推缺陷
        assertTrue("续航保持稳健，绝不直接腰斩至3.5小时以下", resultAfterFiveMinutes!! > 7 * 3600_000L)
    }

    /**
     * 测试动态能耗流速模型（轻载减速节省）：
     * 退出游戏后看电子书 30 分钟（1800秒），功耗倍率为 0.6x（如 1.2W / 2.0W），
     * 剩余续航仅消耗 18 分钟（从 7h 45m 降至 7h 27m），体现极度省电与耐用性。
     */
    @Test
    fun testDynamicDrainRate_lightWorkloadDeceleratesTimeDecay() {
        val baseTs = 1700000000_000L
        val currentMs = (7 * 3600 + 45 * 60) * 1000L // 7h 45m

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = currentMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 77.5f
        )

        // 看电子书 30 分钟（1800 秒），流速 0.6x（等效做功仅流逝 18 分钟 = 1080 秒）
        val thirtyMinutesTs = baseTs + 1800_000L
        val expectedMs = (7 * 3600 + 27 * 60) * 1000L // 7h 27m

        val resultAfterReading = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = expectedMs,
            currentTimestampMs = thirtyMinutesTs,
            isRegimeChanging = false,
            batteryLevelPercent = 74.5f,
            drainRateMultiplier = 0.6 // 0.6倍减速消耗
        )
        assertNotNull(resultAfterReading)

        // 核心断言：看书 30 分钟表显仅扣减 18 分钟，极耐用且单调下降
        assertEquals("看书30分钟按0.6倍流速平缓消耗18分钟", expectedMs, resultAfterReading)
    }

    /**
     * 测试 App 升级覆盖安装或冷启动时，算法数据源从无长期历史升级为具备 7 天权威大样本时的瞬时重新对齐行为。
     * 场景：初次估算因 7 天大样本尚未计算完成而退化为 09h48m（35,280,000ms），
     * 几十毫秒后权威大样本注入（真实物理目标 06h38m = 23,880,000ms），
     * 平滑器必须识别权威升级，豁免 2~3 分钟防抖死区，立即瞬间重基准对齐至 06h38m。
     */
    @Test
    fun testAuthoritativeBaselineUpgrade_instantRebaseline_noDeadbandDelay() {
        val baseTs = 1700000000_000L
        val unauthoritativeJumpMs = (9 * 3600 + 48 * 60) * 1000L // 09h48m 退化初态

        // 1. 冷启动第 0 毫秒，无 7 天大样本（hasAuthoritativeLongTerm = false）
        val resInitial = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = unauthoritativeJumpMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 48.0f,
            hasAuthoritativeLongTerm = false
        )
        assertNotNull(resInitial)
        assertEquals("首次无大样本时记录初态", unauthoritativeJumpMs, resInitial)

        // 2. 50 毫秒后，后台协程计算完毕，注入权威 7 天大样本（目标 06h38m，hasAuthoritativeLongTerm = true）
        val authoritativeTargetMs = (6 * 3600 + 38 * 60) * 1000L // 06h38m 真实大样本目标
        val fiftyMsLater = baseTs + 50L

        val resUpgraded = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = authoritativeTargetMs,
            currentTimestampMs = fiftyMsLater,
            batteryLevelPercent = 48.0f,
            hasAuthoritativeLongTerm = true
        )
        assertNotNull(resUpgraded)

        // 核心断言：平滑器绝不被 < 120s 的防抖死区死锁在 09h48m，而是瞬间平滑切换至真实的权威大样本目标 06h38m！
        assertEquals("权威 7 天大样本注入时必须瞬间重新对齐基准，杜绝死区死锁", authoritativeTargetMs, resUpgraded)
    }

    /**
     * 测试长时间放电或熄屏休眠导致先前倒计时归零时，归零死锁自适应消除与物理真理基线重建机制。
     * 场景：先前亮屏或全局续航记录在 11 小时前（剩余续航 5 小时），
     * 经过 11 小时夜间待机后先前倒计时自然流逝衰减至 0（decayedRemainingMs <= 0L）。
     * 今早打开手机电量仍有 60%（物理真实可用续航 7 小时），
     * 平滑器必须识别归零死锁陷阱，坚决杜绝在电池有电时输出 0L（即 "--"），立即以真实物理目标 7 小时重建基线。
     */
    @Test
    fun testZeroLockoutElimination_recoversWhenDecayedToZeroAndTargetValid() {
        val baseTs = 1700000000_000L
        val oldRemainingMs = 5 * 3600_000L // 昨夜剩余 5 小时

        // 1. 昨晚 19:56 确立基线
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = oldRemainingMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 91.0f
        )

        // 2. 今早 06:54（流逝 11 个小时 = 39,600,000ms），电量掉至 60%，物理真实计算出当前剩余电量可用 7 小时
        val elevenHoursLaterTs = baseTs + 11 * 3600_000L
        val morningTargetMs = 7 * 3600_000L // 07h00m

        val resMorning = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = morningTargetMs,
            currentTimestampMs = elevenHoursLaterTs,
            batteryLevelPercent = 60.0f
        )

        assertNotNull("归零死锁解除后返回值不为 null", resMorning)
        // 核心断言：坚决杜绝输出 0L（导致 UI 显示为 "--"），必须立即采纳客观物理真理 7 小时重新确立基准！
        assertEquals("先前倒计时归零且物理电量依然可用时，必须立即解除死锁恢复真实剩余续航", morningTargetMs, resMorning)
    }

    /**
     * 测试通过分维度累计活跃时长（activeDurationMs）严格隔离跨状态时间流逝。
     * 场景 A：连续息屏 3 小时（亮屏 activeDurationMs 增量 = 0），验证亮屏剩余续航绝不按挂钟扣除 3 小时而跌穿反弹；
     * 场景 B：连续亮屏 1.5 小时（息屏 activeDurationMs 增量 = 0），验证息屏剩余续航绝不按亮屏耗时乘倍率狂降，仅随电量真实下降平滑跟进。
     */
    @Test
    fun testCrossStateIsolation_activeDurationPreventsCrossStateDecay() {
        val baseTs = 1700000000_000L
        val onFullMs = 12 * 3600_000L
        val offFullMs = 78 * 3600_000L

        // 1. 75% 电量初态（已亮屏 1h46m，已息屏 3h00m）
        val onDur1 = (1 * 3600 + 46 * 60) * 1000L
        val offDur1 = 3 * 3600_000L
        val initOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = (onFullMs * 0.75).toLong(), // 9h00m
            currentTimestampMs = baseTs,
            batteryLevelPercent = 75.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = onDur1
        )
        val initOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = (offFullMs * 0.75).toLong(), // 58h30m
            currentTimestampMs = baseTs,
            batteryLevelPercent = 75.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = offDur1
        )
        assertEquals((onFullMs * 0.75).toLong(), initOn)
        assertEquals((offFullMs * 0.75).toLong(), initOff)

        // 2. 经过 1.5 小时全程亮屏（息屏耗时不变：仍为 3h00m），电量掉至 61%
        val afterScreenOnTs = baseTs + 5400_000L
        val onDur2 = onDur1 + 5400_000L
        val offDur2 = offDur1 // 息屏活跃增量为 0
        val on61Target = (onFullMs * 0.61).toLong() // 7h19m
        val off61Target = (offFullMs * 0.61).toLong() // 47h34m

        val resOffAfterScreenOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = off61Target,
            currentTimestampMs = afterScreenOnTs,
            batteryLevelPercent = 61.0f,
            drainRateMultiplier = 5.0, // 即使息屏此时瞬时高倍率，因活跃增量为 0，绝不可狂扣
            hasAuthoritativeLongTerm = true,
            activeDurationMs = offDur2
        )
        val resOnAfterScreenOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = on61Target,
            currentTimestampMs = afterScreenOnTs,
            batteryLevelPercent = 61.0f,
            drainRateMultiplier = 1.5,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = onDur2
        )

        // 断言：息屏稳步从 58h30m 平滑降至 ~47h34m，绝不按 1.5h * 5 倍率扣成更低
        assertTrue("全程亮屏 1.5 小时后息屏仍紧跟 61% 物理能力 (~47.5h)", resOffAfterScreenOn!! >= (offFullMs * 0.60).toLong())
        assertTrue("息屏随电量减少而单调下降", resOffAfterScreenOn <= initOff!!)
        assertTrue("亮屏紧跟 61% 物理能力 (~7.3h)", resOnAfterScreenOn!! in (on61Target - 60_000L)..(on61Target + 60_000L))

        // 3. 再经过 3 小时息屏（亮屏耗时不变：仍为 onDur2），电量微降至 57%
        val afterSleepTs = afterScreenOnTs + 3 * 3600_000L
        val on57Target = (onFullMs * 0.57).toLong() // 6h50m
        val resOnAfterSleep = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = on57Target,
            currentTimestampMs = afterSleepTs,
            batteryLevelPercent = 57.0f,
            drainRateMultiplier = 2.0,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = onDur2 // 亮屏活跃增量为 0
        )

        // 核心断言：息屏 3 小时期间亮屏一秒没亮，亮屏续航按 57% 电量平稳微降到 6h50m，绝不会被 3h * 2.0 扣穿归零！
        assertTrue("息屏 3 小时后亮屏稳健维持在 ~6h50m", resOnAfterSleep!! in (on57Target - 60_000L)..(on57Target + 60_000L))
        assertTrue("全程严格单调非递增，绝不先扣虚低再涨回", resOnAfterSleep <= resOnAfterScreenOn)
    }

    /**
     * 回归测试（图二 02h17m / 01h43m 过度下扣场景）：
     * 当此前因阶段性重度负载导致平滑续航短暂低于最新物理真实目标（如平滑处于 2h17m 而真值为 3h52m），
     * 恢复稳态正常使用（1.0x，非重载突变）后，欠幅收拢阻尼必须在遵守单向非递增的同时明显减缓扣减速度，
     * 绝不允许在正常功耗下继续按全速或 2x 往下滚雪球跌穿。
     */
    @Test
    fun testDeficitConvergenceDamping_preventsRunawayUnderpredictionWhileKeepingStrictMonotonicity() {
        val baseTs = 1700000000_000L
        val targetOnMs = (3 * 3600 + 52 * 60) * 1000L // 3h 52m 真实物理目标
        val heavyDipMs = (2 * 3600 + 17 * 60) * 1000L // 曾因阶段性重载下探至 2h 17m

        // 先因短时重载下探至 2h 17m
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = heavyDipMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = true,
            batteryLevelPercent = 35.0f,
            activeDurationMs = 5 * 3600_000L
        )

        // 恢复稳态使用 30 分钟：真实物理目标在 31% 仍有 3h 52m
        val after30Min = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = targetOnMs,
            currentTimestampMs = baseTs + 1800_000L,
            isRegimeChanging = false,
            batteryLevelPercent = 31.0f,
            drainRateMultiplier = 1.0,
            activeDurationMs = (5 * 3600 + 30 * 60) * 1000L
        )
        assertNotNull(after30Min)
        assertTrue("严格单调非递增，不得逆向跳涨超过 2h17m", after30Min!! <= heavyDipMs)
        val deductedMs = heavyDipMs - after30Min
        assertTrue("欠幅阻尼后 30 分钟仅应极缓慢扣减 (< 15 分钟)，绝不能按全速 30 分钟往下狂跌 (实测扣减 ${deductedMs / 60_000}m)", deductedMs < 15 * 60_000L)
    }

    /**
     * 回归测试（截图 33m 异常下穿场景）：
     * 当用户在后台使用手机长达 80 分钟后打开页面，且近期 5 分钟恰好出现高功耗脉冲（触发 isRegimeChanging = true 且倍率飙升至 5.0x），
     * 但实际电量仅消耗约 10%（物理真实基准从 7h06m 降至 5h35m），
     * 平滑器绝对不可将整个 80 分钟间隔乘以 5.0x 扣减导致续航跌穿至 33 分钟，必须稳固锚定在真实物理目标 5h35m。
     */
    @Test
    fun testRegimeChangeWithLongActiveDelta_neverCrushesBelowRawTarget() {
        val baseTs = 1700000000_000L
        val startMs = (7 * 3600 + 6 * 60) * 1000L // 07h06m (47% 电量)
        val targetAt37Ms = (5 * 3600 + 35 * 60) * 1000L // 05h35m (37% 电量)

        val initRes = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = startMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = false,
            batteryLevelPercent = 47.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 5 * 3600_000L
        )
        assertEquals(startMs, initRes)

        // 80 分钟后亮屏切回，瞬时出现 9.36W 尖峰（isRegimeChanging = true, drainRateMultiplier = 5.0）
        // 若无物理底线保护：7h06m - 80m * 5.0 = 26m，直接跌穿至半小时级别！
        val after80Min = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = targetAt37Ms,
            currentTimestampMs = baseTs + 80 * 60_000L,
            isRegimeChanging = true,
            batteryLevelPercent = 37.0f,
            drainRateMultiplier = 5.0,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = (5 * 3600 + 80 * 60) * 1000L
        )
        assertNotNull(after80Min)
        assertTrue(
            "即使触发工况突变与 5.0x 瞬时倍率，亮屏剩余续航绝不可跌破物理真实目标 5h35m (实测 ${after80Min!! / 60_000L}m)",
            after80Min >= targetAt37Ms
        )
        assertTrue("严格单调非递增", after80Min <= startMs)
    }

    /**
     * 回归测试：当平滑值仅略低于物理真实目标（处于 2 分钟阈值以内）且遭遇工况突变与高倍率时，
     * 欠幅阻尼必须依然生效且封顶基础倍率于 1.0x，防止出现无阻尼 5x 加速雪崩跌穿。
     */
    @Test
    fun testSlightDeficitUnderRegimeChange_neverAmplifiedByHighMultiplier() {
        val baseTs = 1700000000_000L
        val prevMs = (5 * 3600 + 34 * 60) * 1000L // 05h34m，仅比目标低 1 分钟
        val targetMs = (5 * 3600 + 35 * 60) * 1000L // 05h35m

        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = prevMs,
            currentTimestampMs = baseTs,
            isRegimeChanging = false,
            batteryLevelPercent = 37.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 5 * 3600_000L
        )

        val after60Min = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = targetMs,
            currentTimestampMs = baseTs + 60 * 60_000L,
            isRegimeChanging = true,
            batteryLevelPercent = 37.0f,
            drainRateMultiplier = 5.0,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 6 * 3600_000L
        )
        assertNotNull(after60Min)
        assertTrue(
            "略低于真值目标且遭遇 5.0x 尖峰时绝不按 5.0x 加速崩跌至 34m (实测 ${after60Min!! / 60_000L}m)",
            after60Min >= (4 * 3600) * 1000L
        )
    }

    /**
     * 回归测试（图一 100% 满电息屏/全局被退化初态锁死场景）：
     * 满电 100% 冷启动或拔电初期，若在 10 天权威大样本尚未就绪时（hasAuthoritativeLongTerm = false）
     * 由短时偏高唤醒/实测功耗先写入了偏低初态（如息屏 01d10h = 34h、全局 15h18m），
     * 随后权威 10 天大样本加载完毕（hasAuthoritativeLongTerm = true，目标息屏 04d05h = 101h、全局 23h25m），
     * 平滑器必须双向即时重基准对齐至真实权威物理目标，彻底根除满电 100% 下息屏与全局被永久锁低的缺陷。
     */
    @Test
    fun testAuthoritativeBaselineUpgrade_fullCharge100Percent_unlocksUnderestimatedInitialState() {
        val baseTs = 1700000000_000L
        val degradedOffMs = 34 * 3600_000L // 01d10h（退化短时高唤醒功耗错估初值）
        val authoritativeOffMs = 101 * 3600_000L // 04d05h（10 天权威大样本满电真值）
        val degradedGlobalMs = (15 * 3600 + 18 * 60) * 1000L // 15h18m（退化短时错估初值）
        val authoritativeGlobalMs = (23 * 3600 + 25 * 60) * 1000L // 23h25m（10 天权威大样本满电真值）

        // 1. 满电 100% 初次渲染尚未拿到 10 天大样本（hasAuthoritativeLongTerm = false）
        val initOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = degradedOffMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = false,
            activeDurationMs = 22 * 60_000L,
            cycleTotalDurationMs = 59 * 60_000L
        )
        val initGlobal = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_GLOBAL,
            rawTargetRemainingMs = degradedGlobalMs,
            currentTimestampMs = baseTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = false,
            activeDurationMs = 59 * 60_000L,
            cycleTotalDurationMs = 59 * 60_000L
        )
        assertEquals(degradedOffMs, initOff)
        assertEquals(degradedGlobalMs, initGlobal)

        // 2. 100ms 后后台 10 天权威统计计算完成并注入（hasAuthoritativeLongTerm = true）
        val upgradedOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = authoritativeOffMs,
            currentTimestampMs = baseTs + 100L,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 22 * 60_000L,
            cycleTotalDurationMs = 59 * 60_000L
        )
        val upgradedGlobal = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_GLOBAL,
            rawTargetRemainingMs = authoritativeGlobalMs,
            currentTimestampMs = baseTs + 100L,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 59 * 60_000L,
            cycleTotalDurationMs = 59 * 60_000L
        )

        assertEquals("权威大样本到达后息屏必须解除退化低值锁死并精准对齐 04d05h", authoritativeOffMs, upgradedOff)
        assertEquals("权威大样本到达后全局必须解除退化低值锁死并精准对齐 23h25m", authoritativeGlobalMs, upgradedGlobal)
    }

    /**
     * 回归测试（跨维度新放电周期联动重置场景）：
     * 上一放电周期结束时全局总时长 5 小时、但息屏活跃时长极短（仅 10 分钟，残留低续航 34h）；
     * 进入全新放电周期满电 100% 后，全局总时长已回退为 59 分钟（< 5 小时），但息屏活跃时长为 22 分钟（>= 10 分钟）。
     * 验证全局周期总时长回退（cycleTotalDurationMs）能够跨维度联动重置息屏维度，绝不因单维度活跃时长未回退而锁死在旧周期低值。
     */
    @Test
    fun testGlobalCycleReset_synchronizesScreenOffDimensionWhenOffDurationDidNotDecrease() {
        val prevCycleTs = 1700000000_000L
        val prevCycleTotalMs = 5 * 3600_000L
        val prevOffActiveMs = 10 * 60_000L
        val prevOffLowRemainingMs = 34 * 3600_000L // 上周期残留 01d10h

        // 1. 上一周期记录（假设在 100% 或未触发电量涨幅门限边界）
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = 5 * 3600_000L,
            currentTimestampMs = prevCycleTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 4 * 3600_000L + 50 * 60_000L,
            cycleTotalDurationMs = prevCycleTotalMs
        )
        smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = prevOffLowRemainingMs,
            currentTimestampMs = prevCycleTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = prevOffActiveMs,
            cycleTotalDurationMs = prevCycleTotalMs
        )

        // 2. 进入新放电周期满电 100%：全局总时长回退为 59 分钟，但息屏活跃时长已达 22 分钟（> 10 分钟）
        val newCycleTs = prevCycleTs + 3600_000L
        val newCycleTotalMs = 59 * 60_000L
        val fullOnMs = (13 * 3600 + 49 * 60) * 1000L
        val fullOffMs = 101 * 3600_000L

        val newOn = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
            rawTargetRemainingMs = fullOnMs,
            currentTimestampMs = newCycleTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 37 * 60_000L,
            cycleTotalDurationMs = newCycleTotalMs
        )
        val newOff = smoother.smoothRemainingRuntime(
            dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
            rawTargetRemainingMs = fullOffMs,
            currentTimestampMs = newCycleTs,
            batteryLevelPercent = 100.0f,
            hasAuthoritativeLongTerm = true,
            activeDurationMs = 22 * 60_000L,
            cycleTotalDurationMs = newCycleTotalMs
        )

        assertEquals("新周期亮屏应重置对齐满电续航", fullOnMs, newOn)
        assertEquals("新周期全局总时长回退必须联动重置息屏，绝不残留上周期 34h 低值", fullOffMs, newOff)
    }
}
