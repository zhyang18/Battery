package com.battery.analysis

import com.battery.analysis.util.MultiDisplayUsageEngine
import com.battery.analysis.util.MultiDisplayUsageEngine.ExternalDisplaySessionInterval
import com.battery.analysis.util.MultiDisplayUsageEngine.MultiDisplaySampleRecord
import com.battery.analysis.util.MultiDisplayUsageEngine.UsageEventRecord
import com.battery.analysis.util.ShizukuForegroundAppDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多显示屏与荣耀车联（HiCar / CarLife 通道）导航统计引擎单元测试。
 *
 * 覆盖核心真实场景：
 * 1. 手机主屏熄屏期间，车机虚拟屏全程运行高德/百度导航地图的时长保留与活跃投屏态判定；
 * 2. 车机导航途中点亮手机主屏操作微信时的双屏独立并发时长统计与单轨时间轴主屏优先投影；
 * 3. MagicOS 对虚拟屏漏发 UsageEvents 时融合真实双屏采样轨迹且绝不重复双算；
 * 4. 荣耀车联并发多个前台服务（FGS）时按 (packageName, className) 独立追踪与区间并集计算；
 * 5. 车联虚拟屏断开后精准截断，杜绝幽灵时长泄露；
 * 6. Shizuku 模式下 dumpsys 与 UsageEvents 前台时长校准及多屏 dumpsys 文本解析；
 * 7. 普通单屏无虚拟屏场景回归校验。
 */
class MultiDisplayUsageEngineTest {

    private val pkgHonorCar = "com.hihonor.carcontrol"
    private val pkgAmap = "com.autonavi.minimap"
    private val pkgWechat = "com.tencent.mm"
    private val pkgLauncher = "com.hihonor.android.launcher"

    /**
     * 验证场景 1：连接荣耀车联后手机主屏熄屏，车机虚拟屏持续导航 30 分钟。
     * 断言高德地图计满 30 分钟前台活跃时长，荣耀车联仅计连接亮屏前台 10 秒，且整机活跃显示覆盖全程 30 分钟。
     */
    @Test
    fun testCarNavigationWhileMainScreenOffKeepsMapDurationAndActiveDisplay() {
        val t0 = 1_700_000_000_000L
        val tConnectEnd = t0 + 10_000L
        val tNavEnd = t0 + 30 * 60_000L

        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_SCREEN_INTERACTIVE, "android"),
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgHonorCar, "ConnectActivity", instanceId = 101),
            UsageEventRecord(tConnectEnd, MultiDisplayUsageEngine.EVENT_ACTIVITY_PAUSED, pkgHonorCar, "ConnectActivity", instanceId = 101),
            // 车机虚拟屏启动高德地图
            UsageEventRecord(tConnectEnd, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgAmap, "MapActivity", instanceId = 202),
            // 手机主屏切回桌面随后熄屏
            UsageEventRecord(tConnectEnd + 1_000L, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgLauncher, "Launcher", instanceId = 303),
            UsageEventRecord(tConnectEnd + 2_000L, MultiDisplayUsageEngine.EVENT_SCREEN_NON_INTERACTIVE, "android")
        )

        val externalSessions = listOf(
            ExternalDisplaySessionInterval(t0, tNavEnd, displayName = "HiCarDisplay")
        )
        val samples = listOf(
            MultiDisplaySampleRecord(tConnectEnd + 1_000L, isMainScreenOn = true, isExternalDisplayActive = true, primaryPackage = pkgLauncher, secondaryPackage = pkgAmap),
            MultiDisplaySampleRecord(tConnectEnd + 5_000L, isMainScreenOn = false, isExternalDisplayActive = true, primaryPackage = null, secondaryPackage = pkgAmap)
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tNavEnd,
            externalDisplaySessions = externalSessions,
            realtimeSamples = samples,
            isHomeLauncher = { it == pkgLauncher }
        )

        val expectedAmapMs = tNavEnd - tConnectEnd
        assertEquals("主屏熄屏后虚拟屏高德导航必须完整统计全部时长", expectedAmapMs, result.foregroundDurationByPackage[pkgAmap])
        assertEquals("荣耀车联前台时长仅计算连接界面亮屏的 10 秒", 10_000L, result.foregroundDurationByPackage[pkgHonorCar])
        assertEquals("整机活跃显示区间必须合并覆盖完整 30 分钟活跃投屏态", 1, result.activeDisplayIntervals.size)
        assertEquals(t0, result.activeDisplayIntervals[0].first)
        assertEquals(tNavEnd, result.activeDisplayIntervals[0].second)
    }

    /**
     * 验证场景 2：车机全屏导航 30 分钟期间，第 10~15 分钟点亮手机主屏使用微信 5 分钟。
     * 断言高德地图 30 分钟与微信 5 分钟独立并发统计，且单轨时间轴在并发 5 分钟优先显示主屏微信。
     */
    @Test
    fun testDualDisplayConcurrentNavigationAndWechat() {
        val t0 = 1_700_000_000_000L
        val tWechatStart = t0 + 10 * 60_000L
        val tWechatEnd = t0 + 15 * 60_000L
        val tEnd = t0 + 30 * 60_000L

        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgAmap, "MapActivity", instanceId = 201),
            UsageEventRecord(t0 + 1_000L, MultiDisplayUsageEngine.EVENT_SCREEN_NON_INTERACTIVE, "android"),
            // 第 10 分钟点亮手机主屏打开微信
            UsageEventRecord(tWechatStart, MultiDisplayUsageEngine.EVENT_SCREEN_INTERACTIVE, "android"),
            UsageEventRecord(tWechatStart, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgWechat, "LauncherUI", instanceId = 401),
            // 第 15 分钟主屏熄屏，车机继续导航
            UsageEventRecord(tWechatEnd, MultiDisplayUsageEngine.EVENT_ACTIVITY_PAUSED, pkgWechat, "LauncherUI", instanceId = 401),
            UsageEventRecord(tWechatEnd, MultiDisplayUsageEngine.EVENT_SCREEN_NON_INTERACTIVE, "android")
        )

        val externalSessions = listOf(
            ExternalDisplaySessionInterval(t0, tEnd, displayName = "CarLifeVirtualDisplay")
        )
        val samples = listOf(
            MultiDisplaySampleRecord(t0 + 2_000L, isMainScreenOn = false, isExternalDisplayActive = true, primaryPackage = null, secondaryPackage = pkgAmap),
            MultiDisplaySampleRecord(tWechatStart + 2_000L, isMainScreenOn = true, isExternalDisplayActive = true, primaryPackage = pkgWechat, secondaryPackage = pkgAmap),
            MultiDisplaySampleRecord(tWechatEnd + 2_000L, isMainScreenOn = false, isExternalDisplayActive = true, primaryPackage = null, secondaryPackage = pkgAmap)
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tEnd,
            externalDisplaySessions = externalSessions,
            realtimeSamples = samples
        )

        assertEquals("高德导航在双屏并发下必须计满 30 分钟", 30 * 60_000L, result.foregroundDurationByPackage[pkgAmap])
        assertEquals("手机主屏微信必须独立计满 5 分钟", 5 * 60_000L, result.foregroundDurationByPackage[pkgWechat])

        // 验证单轨时间轴投影：前 10 分钟高德 -> 中间 5 分钟微信 -> 后 15 分钟高德
        val singleTrack = result.singleTrackTimelineIntervals
        assertEquals("单轨时间轴应被切分为 3 段无重叠区间", 3, singleTrack.size)
        assertEquals(pkgAmap, singleTrack[0].packageName)
        assertEquals(10 * 60_000L, singleTrack[0].endTs - singleTrack[0].startTs)
        assertEquals(pkgWechat, singleTrack[1].packageName)
        assertEquals(5 * 60_000L, singleTrack[1].endTs - singleTrack[1].startTs)
        assertEquals(pkgAmap, singleTrack[2].packageName)
        assertEquals(15 * 60_000L, singleTrack[2].endTs - singleTrack[2].startTs)
    }

    /**
     * 验证场景 3：当 ROM 在主屏熄屏下未向 UsageEvents 派发虚拟屏导航事件，仅依靠实时双屏采样捕获时，
     * 能够如实统计导航地图完整时长，且当两者同时存在重叠时不重复双算。
     */
    @Test
    fun testSampledExternalAppFallbackAndUnionWithoutDoubleCounting() {
        val t0 = 1_700_000_000_000L
        val tEnd = t0 + 10 * 60_000L

        // 构造每 10 秒一条的虚拟屏高德采样记录，同时 UsageEvents 仅包含前半段 5 分钟高德
        val samples = mutableListOf<MultiDisplaySampleRecord>()
        var ts = t0
        while (ts <= tEnd) {
            samples.add(
                MultiDisplaySampleRecord(
                    timestamp = ts,
                    isMainScreenOn = false,
                    isExternalDisplayActive = true,
                    primaryPackage = null,
                    secondaryPackage = pkgAmap
                )
            )
            ts += 10_000L
        }

        val partialEvents = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgAmap, "MapActivity", instanceId = 1),
            UsageEventRecord(t0 + 5 * 60_000L, MultiDisplayUsageEngine.EVENT_ACTIVITY_PAUSED, pkgAmap, "MapActivity", instanceId = 1)
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = partialEvents,
            startTime = t0,
            endTime = tEnd,
            externalDisplaySessions = listOf(ExternalDisplaySessionInterval(t0, tEnd, "HiCar")),
            realtimeSamples = samples
        )

        assertEquals("融合采样与事件后高德总时长应取并集为 10 分钟，绝不重复双算成 15 分钟", 10 * 60_000L, result.foregroundDurationByPackage[pkgAmap])
    }

    /**
     * 验证场景 4：荣耀车联同时启停多个前台服务（FGS）时，辅服务中途停止绝不清空整包 FGS 计时。
     */
    @Test
    fun testMultipleForegroundServicesPerPackageMergedByUnion() {
        val t0 = 1_700_000_000_000L
        val tEnd = t0 + 30 * 60_000L

        val events = listOf(
            // 主投屏服务在拔电前 20 分钟已启动且贯穿全程
            UsageEventRecord(t0 - 20 * 60_000L, MultiDisplayUsageEngine.EVENT_FOREGROUND_SERVICE_START, pkgHonorCar, "CarProjectionService"),
            // 音频辅助服务在 0~2 分钟运行后停止
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_FOREGROUND_SERVICE_START, pkgHonorCar, "AudioBridgeService"),
            UsageEventRecord(t0 + 2 * 60_000L, MultiDisplayUsageEngine.EVENT_FOREGROUND_SERVICE_STOP, pkgHonorCar, "AudioBridgeService"),
            // 通知同步服务在 5~10 分钟运行后停止
            UsageEventRecord(t0 + 5 * 60_000L, MultiDisplayUsageEngine.EVENT_FOREGROUND_SERVICE_START, pkgHonorCar, "NotifySyncService"),
            UsageEventRecord(t0 + 10 * 60_000L, MultiDisplayUsageEngine.EVENT_FOREGROUND_SERVICE_STOP, pkgHonorCar, "NotifySyncService")
        )

        val fgsTimes = MultiDisplayUsageEngine.parsePreciseForegroundServiceTimes(events, t0, tEnd)
        assertEquals("主投屏 FGS 贯穿全程，辅服务停止绝不影响荣耀车联 30 分钟总投屏 FGS 时长", 30 * 60_000L, fgsTimes[pkgHonorCar])
    }

    /**
     * 验证场景 5：车联虚拟屏在 20 分钟时断开，后续 10 分钟处于纯息屏待机，导航时长在断开处精准截断。
     */
    @Test
    fun testExternalDisplayDisconnectTruncatesNavigationWithoutGhostLeak() {
        val t0 = 1_700_000_000_000L
        val tDisconnect = t0 + 20 * 60_000L
        val tEnd = t0 + 30 * 60_000L

        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgAmap, "MapActivity", instanceId = 10),
            UsageEventRecord(t0 + 1_000L, MultiDisplayUsageEngine.EVENT_SCREEN_NON_INTERACTIVE, "android")
        )
        val externalSessions = listOf(
            ExternalDisplaySessionInterval(t0, tDisconnect, "HiCarDisplay")
        )
        val samples = listOf(
            MultiDisplaySampleRecord(t0 + 2_000L, isMainScreenOn = false, isExternalDisplayActive = true, primaryPackage = null, secondaryPackage = pkgAmap)
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tEnd,
            externalDisplaySessions = externalSessions,
            realtimeSamples = samples
        )

        assertEquals("车联断开后导航地图必须在 20 分钟处精准截断，不可泄漏到后续待机 10 分钟", 20 * 60_000L, result.foregroundDurationByPackage[pkgAmap])
        assertEquals(t0, result.activeDisplayIntervals.single().first)
        assertEquals(tDisconnect, result.activeDisplayIntervals.single().second)
    }

    /**
     * 验证场景 6：Shizuku 模式下当存在虚拟屏会话时，残缺的 UsageEvents 不会覆盖 dumpsys 的真实前台时长。
     */
    @Test
    fun testResolveEffectiveForegroundMsRespectsExternalSession() {
        val dischargeMs = 30 * 60_000L
        val dumpsysFgMs = 28 * 60_000L
        val partialPreciseFgMs = 15_000L

        val withExternal = MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
            dumpsysFgMs = dumpsysFgMs,
            preciseFgMs = partialPreciseFgMs,
            hasExternalDisplaySession = true,
            dischargeMs = dischargeMs
        )
        assertEquals("存在虚拟屏会话时，残缺的 15 秒不应覆盖 dumpsys 28 分钟真实前台时长", dumpsysFgMs, withExternal)

        val normalSingleDisplay = MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
            dumpsysFgMs = dumpsysFgMs,
            preciseFgMs = partialPreciseFgMs,
            hasExternalDisplaySession = false,
            dischargeMs = dischargeMs
        )
        assertEquals("普通单屏无虚拟屏会话时保持精准 UsageEvents 口径", partialPreciseFgMs, normalSingleDisplay)
    }

    /**
     * 验证场景 7：Shizuku 多显示屏 dumpsys activity activities 与 dumpsys display 文本解析准确性。
     */
    @Test
    fun testShizukuMultiDisplayDumpsysParsing() {
        val activitiesOutput = """
            Display #0 (activities from top to bottom):
              mResumedActivity: ActivityRecord{abc u0 com.tencent.mm/.ui.LauncherUI t12}
            Display #2 (activities from top to bottom):
              mResumedActivity: ActivityRecord{def u0 com.hihonor.carcontrol/.CarHomeActivity t15}
              topResumedActivity=ActivityRecord{ghi u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity t16}
        """.trimIndent()

        val (primary, secondary) = ShizukuForegroundAppDetector.parseResumedActivitiesByDisplay(activitiesOutput)
        assertEquals("主屏 Display #0 应解析为微信", pkgWechat, primary)
        assertEquals("虚拟屏 Display #2 同时存在车联桌面与高德地图时应优先提取导航地图", pkgAmap, secondary)

        val displayOutput = """
            mDisplayId=0
            DisplayDeviceInfo{"Built-in Screen": uniqueId="local:0", 1200 x 2664, state ON, TYPE_INTERNAL}
            mDisplayId=2
            DisplayDeviceInfo{"HiCarVirtualDisplay": uniqueId="virtual:com.hihonor.carcontrol:HiCar", 1920 x 720, state ON, FLAG_PRIVATE}
        """.trimIndent()

        val (active, name) = ShizukuForegroundAppDetector.parseActiveExternalDisplayFromDumpsys(displayOutput)
        assertTrue("应准确识别出处于 ON 状态的 HiCar 私有虚拟屏", active)
        assertEquals("HiCarVirtualDisplay", name)

        val recorderOnlyOutput = """
            mDisplayId=0
            DisplayDeviceInfo{"Built-in Screen": uniqueId="local:0", 1200 x 2664, state ON, TYPE_INTERNAL}
            mDisplayId=3
            DisplayDeviceInfo{"ScreenRecorder": uniqueId="virtual:recorder", 1080 x 2400, state ON, FLAG_PRIVATE}
        """.trimIndent()

        val (recActive, recName) = ShizukuForegroundAppDetector.parseActiveExternalDisplayFromDumpsys(recorderOnlyOutput)
        assertFalse("录屏虚拟屏不能误识别为车联投屏虚拟屏", recActive)
        assertNull(recName)
    }

    /**
     * 验证场景 8：无虚拟屏的普通单屏日常场景，熄屏后依然精确截断前台应用，不引入回归问题。
     */
    @Test
    fun testSingleDisplayScreenOffStillTruncatesForeground() {
        val t0 = 1_700_000_000_000L
        val tScreenOff = t0 + 5 * 60_000L
        val tEnd = t0 + 20 * 60_000L

        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_SCREEN_INTERACTIVE, "android"),
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgWechat, "LauncherUI", instanceId = 1),
            UsageEventRecord(tScreenOff, MultiDisplayUsageEngine.EVENT_SCREEN_NON_INTERACTIVE, "android")
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tEnd
        )

        assertEquals("普通单屏熄屏后微信前台时长必须严格截止在 5 分钟", 5 * 60_000L, result.foregroundDurationByPackage[pkgWechat])
        assertEquals(t0, result.activeDisplayIntervals.single().first)
        assertEquals(tScreenOff, result.activeDisplayIntervals.single().second)
    }
}
