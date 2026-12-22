package com.battery.analysis

import com.battery.analysis.manager.PowerUsageManager
import com.battery.analysis.model.AppPowerUsageItem
import com.battery.analysis.service.KeepAliveAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 亮屏时间切片扫描线归因与“系统界面 / 其他亮屏”去误差精准单元测试。
 *
 * <p>覆盖单屏无缝切换、切换边界间隙归因、双屏并发能量守恒、窗口左边界裁剪、
 * 真实系统界面待机保留以及缓存顺延容差等核心场景。
 */
class TimeSliceStandbyAttributionTest {

    /**
     * 验证同一 1000ms 采样切片内单屏两个应用无缝切换时：
     * 1. 不产生任何虚假的“系统界面 / 其他亮屏”（0ms）；
     * 2. 两个应用各自独享对应子段的 100% 时长与能量（绝不误除以 2）。
     */
    @Test
    fun testSeamlessAppSwitchInsideSliceProducesZeroStandby() {
        val baseTs = 1_000_000L
        val appA = "com.hihonor.android.launcher"
        val appB = "com.battery.analysis"
        val intervals = listOf(
            PowerUsageManager.AppActivityInterval(appA, baseTs, baseTs + 500L),
            PowerUsageManager.AppActivityInterval(appB, baseTs + 500L, baseTs + 1000L)
        )

        val segments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs,
            currTs = baseTs + 1000L,
            avgPowerWatts = 2.0,
            prevPackageName = appA,
            currPackageName = appB,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = intervals,
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )

        val byPkg = segments.groupBy { it.packageName }
        assertNull("无缝切换切片不应产生任何系统界面/其他亮屏", byPkg[AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY])
        assertEquals(500L, byPkg[appA]!!.sumOf { it.durationMs })
        assertEquals(1.0, byPkg[appA]!!.sumOf { it.energyWs }, 1e-6)
        assertEquals(500L, byPkg[appB]!!.sumOf { it.durationMs })
        assertEquals(1.0, byPkg[appB]!!.sumOf { it.energyWs }, 1e-6)
    }

    /**
     * 验证切片内存在短切换边界空隙且采样点已明确观测到真实前台应用时，
     * 中间空隙如实归属就近采样点应用，不再因该应用已出现在重叠区间中而被错误踢给系统待机。
     */
    @Test
    fun testSwitchGapAttributedToSampledForegroundAppNotStandby() {
        val baseTs = 2_000_000L
        val appA = "com.hihonor.android.launcher"
        val appB = "com.xiaomi.smarthome"
        val intervals = listOf(
            PowerUsageManager.AppActivityInterval(appA, baseTs, baseTs + 300L),
            PowerUsageManager.AppActivityInterval(appB, baseTs + 600L, baseTs + 1000L)
        )

        val segments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs,
            currTs = baseTs + 1000L,
            avgPowerWatts = 3.0,
            prevPackageName = appA,
            currPackageName = appB,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = intervals,
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )

        val byPkg = segments.groupBy { it.packageName }
        assertNull("采样点已明确命中真实应用时，边界间隙不应归入系统界面/其他亮屏", byPkg[AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY])
        assertEquals(1000L, segments.sumOf { it.durationMs })
        assertEquals(3.0, segments.sumOf { it.energyWs }, 1e-6)
        // [300, 600] 中点为 450，距左侧 450 < 距右侧 550，归入左侧 appA
        assertEquals(600L, byPkg[appA]!!.sumOf { it.durationMs })
        assertEquals(400L, byPkg[appB]!!.sumOf { it.durationMs })
    }

    /**
     * 验证双屏真正并发场景下（主屏微信与虚拟屏高德部分重叠）：
     * 独享子段 100% 归属单应用，并发子段按并发应用数均分保持能量守恒，且不产生待机。
     */
    @Test
    fun testDualDisplayConcurrentSliceSplitsEnergyConserved() {
        val baseTs = 3_000_000L
        val wechat = "com.tencent.mm"
        val amap = "com.autonavi.minimap"
        val intervals = listOf(
            PowerUsageManager.AppActivityInterval(wechat, baseTs, baseTs + 1000L, isExternalDisplay = false),
            PowerUsageManager.AppActivityInterval(amap, baseTs + 200L, baseTs + 1000L, isExternalDisplay = true)
        )

        val segments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs,
            currTs = baseTs + 1000L,
            avgPowerWatts = 4.0,
            prevPackageName = wechat,
            currPackageName = wechat,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = amap,
            appIntervals = intervals,
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )

        val byPkg = segments.groupBy { it.packageName }
        assertNull("双屏并发切片不应产生待机", byPkg[AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY])
        assertEquals(1000L, byPkg[wechat]!!.sumOf { it.durationMs })
        assertEquals(800L, byPkg[amap]!!.sumOf { it.durationMs })
        // 微信: 前 200ms 独享 (0.8Ws) + 后 800ms 均分 (1.6Ws) = 2.4Ws
        assertEquals(2.4, byPkg[wechat]!!.sumOf { it.energyWs }, 1e-6)
        // 高德: 后 800ms 均分 (1.6Ws)
        assertEquals(1.6, byPkg[amap]!!.sumOf { it.energyWs }, 1e-6)
        // 总能量守恒 = 4.0W * 1.0s = 4.0Ws
        assertEquals(4.0, segments.sumOf { it.energyWs }, 1e-6)
    }

    /**
     * 验证统计窗口左边界裁剪逻辑：
     * 1. 完全位于 windowStartTs 之前的历史切片被直接丢弃，不污染当前周期；
     * 2. 横跨 windowStartTs 的边界切片仅计算 windowStartTs 之后的有效部分。
     */
    @Test
    fun testPreWindowSamplesExcludedFromStandbyAndApps() {
        val windowStartTs = 4_000_000L

        val preWindowSegments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = windowStartTs - 50_000L,
            currTs = windowStartTs - 49_000L,
            avgPowerWatts = 2.5,
            prevPackageName = null,
            currPackageName = null,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = emptyList(),
            windowStartTs = windowStartTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )
        assertTrue("窗口之前的历史采样切片必须被彻底排除", preWindowSegments.isEmpty())

        val crossingSegments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = windowStartTs - 400L,
            currTs = windowStartTs + 600L,
            avgPowerWatts = 2.0,
            prevPackageName = null,
            currPackageName = null,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = emptyList(),
            windowStartTs = windowStartTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )
        assertEquals(1, crossingSegments.size)
        assertEquals(AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY, crossingSegments[0].packageName)
        assertEquals(600L, crossingSegments[0].durationMs)
        assertEquals(1.2, crossingSegments[0].energyWs, 1e-6)
    }

    /**
     * 验证真实的系统界面待机（无活跃应用区间，且采样点为 null 或 SystemUI）被 100% 忠实保留，
     * 绝不通过人为屏蔽吞噬真实系统界面耗时。
     */
    @Test
    fun testTrueSystemUiWithoutIntervalsOrSamplePkgRetainedAsStandby() {
        val baseTs = 5_000_000L

        val nullSampleSegments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs,
            currTs = baseTs + 1000L,
            avgPowerWatts = 1.5,
            prevPackageName = null,
            currPackageName = null,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = emptyList(),
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )
        assertEquals(1, nullSampleSegments.size)
        assertEquals(AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY, nullSampleSegments[0].packageName)
        assertEquals(1000L, nullSampleSegments[0].durationMs)

        val systemUiSegments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs,
            currTs = baseTs + 1000L,
            avgPowerWatts = 1.5,
            prevPackageName = "com.android.systemui",
            currPackageName = "com.android.systemui",
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = emptyList(),
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )
        assertEquals(1, systemUiSegments.size)
        assertEquals(AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY, systemUiSegments[0].packageName)
        assertEquals(1000L, systemUiSegments[0].durationMs)
        assertEquals(1.5, systemUiSegments[0].energyWs, 1e-6)
    }

    /**
     * 验证缓存顺延函数支持 3000ms 容差，并在重建末尾区间时完整保留外接/虚拟副屏标记。
     */
    @Test
    fun testAdjustAppIntervalsExtendsWithinThreeSecondsAndPreservesExternalFlag() {
        val cachedEnd = 6_000_000L
        val newEnd = cachedEnd + 2_000L
        val original = listOf(
            PowerUsageManager.AppActivityInterval(
                packageName = "com.autonavi.minimap",
                startTs = cachedEnd - 10_000L,
                endTs = cachedEnd - 2_500L,
                isExternalDisplay = true
            )
        )

        val adjusted = PowerUsageManager.adjustAppIntervalsForInteractiveScreen(
            apps = original,
            cachedEnd = cachedEnd,
            newEndTime = newEnd
        )

        assertEquals(1, adjusted.size)
        assertEquals(newEnd, adjusted[0].endTs)
        assertTrue("顺延区间必须保留 isExternalDisplay 属性", adjusted[0].isExternalDisplay)
    }

    /**
     * 验证当 `appIntervals` 非空且当前亮屏切片距旧应用区间结束已超过 2 秒容差时，
     * 即便采样点仍粘性携带该旧应用包名，也必须如实归入“系统界面 / 其他亮屏”，避免时长被旧应用吞噬蒸发。
     */
    @Test
    fun testStaleSamplePackageBeyondIntervalGraceAttributedToStandby() {
        val baseTs = 7_000_000L
        val appA = "com.tencent.mm"
        val intervals = listOf(
            PowerUsageManager.AppActivityInterval(appA, baseTs, baseTs + 10_000L)
        )

        val segments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs + 15_000L,
            currTs = baseTs + 16_000L,
            avgPowerWatts = 2.0,
            prevPackageName = appA,
            currPackageName = appA,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = intervals,
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )

        assertEquals(1, segments.size)
        assertEquals(AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY, segments[0].packageName)
        assertEquals(1000L, segments[0].durationMs)
        assertEquals(2.0, segments[0].energyWs, 1e-6)
    }

    /**
     * 验证当亮屏切片距已追踪应用区间结束仍处于 2 秒容差内时，
     * 边界抖动切片仍忠实归属原应用，不产生虚假的“系统界面 / 其他亮屏”碎片。
     */
    @Test
    fun testRecentSamplePackageWithinIntervalGraceStillAttributedToApp() {
        val baseTs = 8_000_000L
        val appA = "com.tencent.mm"
        val intervals = listOf(
            PowerUsageManager.AppActivityInterval(appA, baseTs, baseTs + 10_000L)
        )

        val segments = PowerUsageManager.attributeScreenOnTimeSlice(
            prevTs = baseTs + 10_500L,
            currTs = baseTs + 11_500L,
            avgPowerWatts = 2.0,
            prevPackageName = appA,
            currPackageName = appA,
            prevSecondaryPackageName = null,
            currSecondaryPackageName = null,
            appIntervals = intervals,
            windowStartTs = baseTs,
            isIgnoredComponent = { KeepAliveAccessibilityService.isIgnoredSystemComponent(it) },
            isSpecialInteractiveApp = { false }
        )

        assertEquals(1, segments.size)
        assertEquals(appA, segments[0].packageName)
        assertEquals(1000L, segments[0].durationMs)
        assertEquals(2.0, segments[0].energyWs, 1e-6)
    }
}
