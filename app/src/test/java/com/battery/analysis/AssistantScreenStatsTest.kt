package com.battery.analysis

import com.battery.analysis.util.AssistantScreenHelper
import com.battery.analysis.util.MultiDisplayUsageEngine
import com.battery.analysis.util.MultiDisplayUsageEngine.MultiDisplaySampleRecord
import com.battery.analysis.util.MultiDisplayUsageEngine.UsageEventRecord
import com.battery.analysis.util.ShizukuForegroundAppDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 负一屏（特别是荣耀 MagicOS 负一屏）识别、窗口焦点解析与桌面时长守恒扣减单元测试。
 *
 * 覆盖核心真实场景：
 * 1. 荣耀 MagicOS 10 多 Display 环境下 `dumpsys window displays` 负一屏无斜杠窗口标题（`com.hihonor.hiboard.Workspace`）精准识别；
 * 2. 滑回荣耀桌面后 `mCurrentFocus` 切回 `UniHomeLauncher` 立即退出负一屏，杜绝残留；
 * 3. 多 OEM（荣耀/华为/小米/OPPO/一加/vivo/三星）负一屏包名识别与 YOYO 建议/桌面卡片/系统助手严格排除；
 * 4. 高精度桌面启动器判定（杜绝米家、汽车之家、荣耀智慧空间等含 `home` 普通应用被误判为桌面）；
 * 5. 负一屏覆盖桌面浏览时，从主屏桌面区间精准扣除重叠时段，保证列表、时间轴与时长 100% 守恒不双算；
 * 6. Shizuku 模式 `resolveEffectiveForegroundMs` 在桌面扣减后绝不通过 `dumpsys` 恢复已扣除的负一屏时长。
 */
class AssistantScreenStatsTest {

    private val pkgHonorLauncher = "com.hihonor.android.launcher"
    private val pkgHonorHiboard = "com.hihonor.hiboard"

    /**
     * 验证荣耀 MagicOS 10 真机抓取的负一屏 `dumpsys window displays` 输出：
     * 即使虚拟屏 `Display: mDisplayId=31` 排在主屏 `Display: mDisplayId=0` 之前且 `mCurrentFocus=null`，
     * 依然精准锁定主屏焦点 `Window{dc05b5 u0 com.hihonor.hiboard.Workspace}` 并还原为规范包名 `com.hihonor.hiboard`。
     */
    @Test
    fun testParseHonorMagicOs10MinusOneScreenFocusWithLeadingNullDisplay() {
        val realHonorMinusOneDump = """
              Display: mDisplayId=31 (organized)
              mCurrentFocus=null
              mFocusedApp=null
              Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{dc05b5 u0 com.hihonor.hiboard.Workspace}
              mFocusedApp=ActivityRecord{253705173 u0 com.hihonor.android.launcher/.unihome.UniHomeLauncher t7}
                mTopFullscreenOpaqueWindowState=Window{dc05b5 u0 com.hihonor.hiboard.Workspace}
        """.trimIndent()

        val parsedFocus = AssistantScreenHelper.parseDisplayFocusFromDumpsysWindow(realHonorMinusOneDump, targetDisplayId = 0)
        assertEquals("必须精准跳过虚拟屏 null 并还原无斜杠窗口为 com.hihonor.hiboard", pkgHonorHiboard, parsedFocus)

        val resolved = ShizukuForegroundAppDetector.resolveAssistantOrHomeFromWindowDump(
            dumpText = realHonorMinusOneDump,
            defaultHomePkg = pkgHonorLauncher
        )
        assertEquals("Shizuku 焦点裁决必须识别当前处于荣耀负一屏", pkgHonorHiboard, resolved)
    }

    /**
     * 验证荣耀 MagicOS 10 滑回普通桌面后的真实 `dumpsys window displays` 对照输出：
     * 焦点窗口切回 `UniHomeLauncher` 后立即返回桌面包名，绝不残留负一屏状态。
     */
    @Test
    fun testParseHonorMagicOs10HomeScreenFocusReturnsLauncher() {
        val realHonorHomeDump = """
              Display: mDisplayId=31 (organized)
              mCurrentFocus=null
              mFocusedApp=null
              Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{d8d6b3 u0 com.hihonor.android.launcher/com.hihonor.android.launcher.unihome.UniHomeLauncher}
              mFocusedApp=ActivityRecord{253705173 u0 com.hihonor.android.launcher/.unihome.UniHomeLauncher t7}
                mTopFullscreenOpaqueWindowState=Window{d8d6b3 u0 com.hihonor.android.launcher/com.hihonor.android.launcher.unihome.UniHomeLauncher}
        """.trimIndent()

        val parsedFocus = AssistantScreenHelper.parseDisplayFocusFromDumpsysWindow(realHonorHomeDump, targetDisplayId = 0)
        assertEquals(pkgHonorLauncher, parsedFocus)

        val resolved = ShizukuForegroundAppDetector.resolveAssistantOrHomeFromWindowDump(
            dumpText = realHonorHomeDump,
            defaultHomePkg = pkgHonorLauncher
        )
        assertEquals("滑回普通桌面后必须立即返回桌面包名", pkgHonorLauncher, resolved)
    }

    /**
     * 验证各大 OEM 负一屏包名识别、窗口标题还原、展示名统一以及 YOYO 建议/卡片/无关助手的严格排除。
     */
    @Test
    fun testMultiOemAssistantClassificationAndBackdropExclusion() {
        // 真实负一屏包名
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.hiboard"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.huawei.hiboard"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.miui.personalassistant"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.coloros.assistantscreen"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.oplus.assistantscreen"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.heytap.assistantscreen"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.vivo.assistant"))
        assertTrue(AssistantScreenHelper.isAssistantScreenPackage("com.samsung.android.app.spage"))

        // 严防后台建议/卡片与非负一屏系统助手误报
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.intelligent"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.huawei.intelligent"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.honor.yoyocards"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.honor.yoyoappsug"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.pcassistant"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.recordassistant"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.gameassistant"))
        assertFalse(AssistantScreenHelper.isAssistantScreenPackage("com.hihonor.assistant"))

        // 窗口标题还原与展示名统一
        assertEquals("com.hihonor.hiboard", AssistantScreenHelper.normalizeKnownAssistantToken("com.hihonor.hiboard.Workspace"))
        assertEquals("com.miui.personalassistant", AssistantScreenHelper.normalizeKnownAssistantToken("com.miui.personalassistant.OverlayWindow"))
        assertEquals("负一屏", AssistantScreenHelper.resolveDisplayName("com.hihonor.hiboard", "智慧助手·今天"))
        assertEquals("负一屏", AssistantScreenHelper.resolveDisplayName("com.huawei.hiboard", null))
    }

    /**
     * 验证高精度桌面启动器识别：确保智能家居与汽车之家等包名含 `home` 的普通应用绝不被误判为桌面启动器。
     */
    @Test
    fun testHomeLauncherRecognitionDoesNotMisclassifySmartHomeApps() {
        assertTrue(AssistantScreenHelper.isHomeLauncherPackage("com.hihonor.android.launcher"))
        assertTrue(AssistantScreenHelper.isHomeLauncherPackage("com.miui.home"))
        assertTrue(AssistantScreenHelper.isHomeLauncherPackage("com.oppo.launcher"))
        assertTrue(AssistantScreenHelper.isHomeLauncherPackage("com.google.android.apps.nexuslauncher"))

        assertFalse("米家绝不可被误判为桌面", AssistantScreenHelper.isHomeLauncherPackage("com.xiaomi.smarthome"))
        assertFalse("汽车之家绝不可被误判为桌面", AssistantScreenHelper.isHomeLauncherPackage("com.cubic.autohome"))
        assertFalse("荣耀智慧空间绝不可被误判为桌面", AssistantScreenHelper.isHomeLauncherPackage("com.hihonor.magichome"))
        assertFalse("格力+绝不可被误判为桌面", AssistantScreenHelper.isHomeLauncherPackage("com.gree.greesmarthome"))
        assertFalse("荣耀办公启动器绝不可被误判为桌面", AssistantScreenHelper.isHomeLauncherPackage("com.hihonor.hnofficelauncher"))
    }

    /**
     * 验证核心时间守恒场景：
     * 用户在荣耀桌面停留 2 分钟 -> 右滑进入负一屏静止浏览 5 分钟（期间系统 UsageEvents 仅持续记录荣耀桌面）-> 滑回桌面 3 分钟。
     * 断言：
     * 1. 负一屏精确统计 5 分钟；
     * 2. 荣耀桌面精确扣减后仅保留 5 分钟（2 + 3 分钟），绝不双算为 10 分钟；
     * 3. 时间轴区间被清晰切分为 [桌面 2m] -> [负一屏 5m] -> [桌面 3m]。
     */
    @Test
    fun testMinusOneScreenDeductsOverlappingLauncherDurationAndSplitsTimeline() {
        val t0 = 1_700_000_000_000L
        val tEnterAssistant = t0 + 2 * 60_000L
        val tLeaveAssistant = t0 + 7 * 60_000L
        val tEnd = t0 + 10 * 60_000L

        // 模拟荣耀 MagicOS 真实事件流：全程 10 分钟只有桌面的 RESUMED，没有任何 hiboard 的 RESUMED
        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_SCREEN_INTERACTIVE, "android"),
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgHonorLauncher, "UniHomeLauncher", instanceId = 1),
            UsageEventRecord(tEnd, MultiDisplayUsageEngine.EVENT_ACTIVITY_PAUSED, pkgHonorLauncher, "UniHomeLauncher", instanceId = 1)
        )

        // 模拟硬件放电采样点（每 10 秒 1 点）：第 2~7 分钟真实聚焦在负一屏，其余时段在桌面
        val samples = mutableListOf<MultiDisplaySampleRecord>()
        var ts = t0
        while (ts <= tEnd) {
            val pkg = if (ts in tEnterAssistant until tLeaveAssistant) pkgHonorHiboard else pkgHonorLauncher
            samples.add(
                MultiDisplaySampleRecord(
                    timestamp = ts,
                    isMainScreenOn = true,
                    isExternalDisplayActive = false,
                    primaryPackage = pkg,
                    secondaryPackage = null
                )
            )
            ts += 10_000L
        }

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tEnd,
            realtimeSamples = samples,
            isAssistantScreenApp = { AssistantScreenHelper.isAssistantScreenPackage(it) },
            isHomeLauncher = { AssistantScreenHelper.isHomeLauncherPackage(it) }
        )

        assertEquals("负一屏必须精准计满 5 分钟", 5 * 60_000L, result.foregroundDurationByPackage[pkgHonorHiboard])
        assertEquals("荣耀桌面必须精准扣除 5 分钟后剩余 5 分钟，绝不双算", 5 * 60_000L, result.foregroundDurationByPackage[pkgHonorLauncher])
        assertEquals("扣减量记录必须等于 5 分钟", 5 * 60_000L, result.assistantDeductedFromLauncherMs)

        // 校验时间轴区间完整切分为 3 段无重叠区间
        val timeline = result.singleTrackTimelineIntervals
        assertEquals("时间轴必须切分为 桌面 -> 负一屏 -> 桌面 3 段", 3, timeline.size)
        assertEquals(pkgHonorLauncher, timeline[0].packageName)
        assertEquals(2 * 60_000L, timeline[0].endTs - timeline[0].startTs)
        assertEquals(pkgHonorHiboard, timeline[1].packageName)
        assertEquals(5 * 60_000L, timeline[1].endTs - timeline[1].startTs)
        assertEquals(pkgHonorLauncher, timeline[2].packageName)
        assertEquals(3 * 60_000L, timeline[2].endTs - timeline[2].startTs)
    }

    /**
     * 验证 Shizuku 模式下 `resolveEffectiveForegroundMs` 对桌面 Launcher 的防回弹保护：
     * 1. 当周期内全程浏览负一屏，桌面扣减后 `preciseFgMs == 0L` 时，绝不回退恢复为 `dumpsys` 的未扣减时长；
     * 2. 当同时存在车联虚拟屏会话且桌面已扣减 5 分钟时，桌面仍严格保持扣减后的 5 分钟，绝不被 `maxOf(precise, dumpsys)` 拉回 10 分钟；
     * 3. 当未授予 UsageStats 权限（`preciseFgMs == null`）时，直接从 `dumpsys` 桌面时长中扣除负一屏真实采样时长。
     */
    @Test
    fun testShizukuResolveEffectiveForegroundDoesNotRestoreDeductedLauncherTime() {
        val tenMin = 10 * 60_000L
        val fiveMin = 5 * 60_000L

        // 场景 A：全程在负一屏，桌面被扣成 0
        val launcherAllDeducted = MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
            dumpsysFgMs = tenMin,
            preciseFgMs = 0L,
            hasExternalDisplaySession = false,
            dischargeMs = tenMin,
            isHomeLauncher = true,
            assistantDeductedFromLauncherMs = tenMin
        )
        assertEquals("桌面时长被负一屏全额扣除后不可回退为 dumpsys 原始时长", 0L, launcherAllDeducted)

        // 场景 B：存在车联虚拟屏会话，同时发生过 5 分钟负一屏扣减
        val launcherWithCarSession = MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
            dumpsysFgMs = tenMin,
            preciseFgMs = fiveMin,
            hasExternalDisplaySession = true,
            dischargeMs = tenMin,
            isHomeLauncher = true,
            assistantDeductedFromLauncherMs = fiveMin
        )
        assertEquals("存在虚拟屏会话时亦不可将桌面已扣减的负一屏时间加回", fiveMin, launcherWithCarSession)

        // 场景 C：未授权 UsageStats（preciseFgMs == null），按扣减量直接扣减 dumpsys 桌面时长
        val launcherNoUsageStats = MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
            dumpsysFgMs = tenMin,
            preciseFgMs = null,
            hasExternalDisplaySession = false,
            dischargeMs = tenMin,
            isHomeLauncher = true,
            assistantDeductedFromLauncherMs = fiveMin
        )
        assertEquals("无 UsageStats 时应从 dumpsys 桌面时长扣除负一屏真实时长", fiveMin, launcherNoUsageStats)
    }

    /**
     * 验证负向回归：当用户纯停留在桌面、从未打开负一屏时，绝不凭空生成负一屏条目，也不扣减桌面时长。
     */
    @Test
    fun testPureLauncherUsageWithoutAssistantSamplesDoesNotFabricateAssistant() {
        val t0 = 1_700_000_000_000L
        val tEnd = t0 + 5 * 60_000L

        val events = listOf(
            UsageEventRecord(t0, MultiDisplayUsageEngine.EVENT_ACTIVITY_RESUMED, pkgHonorLauncher, "UniHomeLauncher", instanceId = 1),
            UsageEventRecord(tEnd, MultiDisplayUsageEngine.EVENT_ACTIVITY_PAUSED, pkgHonorLauncher, "UniHomeLauncher", instanceId = 1)
        )
        val samples = listOf(
            MultiDisplaySampleRecord(t0, isMainScreenOn = true, isExternalDisplayActive = false, primaryPackage = pkgHonorLauncher),
            MultiDisplaySampleRecord(t0 + 60_000L, isMainScreenOn = true, isExternalDisplayActive = false, primaryPackage = pkgHonorLauncher),
            MultiDisplaySampleRecord(tEnd, isMainScreenOn = true, isExternalDisplayActive = false, primaryPackage = pkgHonorLauncher)
        )

        val result = MultiDisplayUsageEngine.parseMultiDisplayUsage(
            events = events,
            startTime = t0,
            endTime = tEnd,
            realtimeSamples = samples,
            isAssistantScreenApp = { AssistantScreenHelper.isAssistantScreenPackage(it) },
            isHomeLauncher = { AssistantScreenHelper.isHomeLauncherPackage(it) }
        )

        assertNull("纯桌面停留时绝不可凭空生成负一屏统计", result.foregroundDurationByPackage[pkgHonorHiboard])
        assertEquals(5 * 60_000L, result.foregroundDurationByPackage[pkgHonorLauncher])
        assertEquals(0L, result.assistantDeductedFromLauncherMs)
    }

    /**
     * 验证 `mFocusedWindow=` 焦点字段格式（如 `dumpsys activity activities` 或部分 MagicOS 窗口输出）同样可精准解析出负一屏包名。
     */
    @Test
    fun testParseFocusedWindowFieldForHonorMinusOneScreen() {
        val focusedWindowDump = """
            Display #0 (activities from top to bottom):
                mFocusedWindow=Window{dc05b5 u0 com.hihonor.hiboard.Workspace}
                mTopFullscreenOpaqueWindowState=Window{dc05b5 u0 com.hihonor.hiboard.Workspace}
        """.trimIndent()

        val parsed = AssistantScreenHelper.parseDisplayFocusFromDumpsysWindow(focusedWindowDump, targetDisplayId = 0)
        assertEquals(pkgHonorHiboard, parsed)
    }
}
