package com.battery.analysis.provider

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.battery.analysis.model.AppPowerUsageItem
import com.battery.analysis.util.AppIconCacheManager
import com.battery.analysis.util.NetworkStatsHelper
import com.battery.analysis.util.safeDestroy
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Calendar
import java.util.regex.Pattern
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shizuku 提权系统电池功耗账本解析引擎。
 * 负责通过 Shizuku 穿透执行 dumpsys batterystats --charged，提取自上次充电断开以来的系统权威能耗数据，
 * 精准解析真实亮屏耗时、总放电时长，兼容全系 Android UID 编码格式（如 u0_a234），并将用户安装的三方应用优先置顶展示。
 *
 * @property context 应用程序上下文
 */
class ShizukuBatteryStatsParser(private val context: Context) {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val networkStatsHelper = NetworkStatsHelper(context)

    /**
     * 单个应用 UID 的底层权威硬件资源开销统计实体数据类。
     *
     * @property uid 应用程序系统 UID
     * @property cpuUserMs 用户态 CPU 计算时长（毫秒）
     * @property cpuSystemMs 内核系统态 CPU 计算时长（毫秒）
     * @property cpuForegroundMs 前台活跃期间 CPU 计算时长（毫秒）
     * @property cpuBackgroundMs 后台服务/计算期间 CPU 计算时长（毫秒）
     * @property wakelockMs 持有唤醒锁时长（毫秒）
     * @property gpsMs GPS 定位使用时长（毫秒）
     * @property networkBytes 网络传输总字节数（单位：字节 Byte）
     * @property fgsMs 前台服务后台运行时长（毫秒）
     */
    data class UidHardwareStats(
        val uid: Int,
        var cpuUserMs: Long = 0L,
        var cpuSystemMs: Long = 0L,
        var cpuForegroundMs: Long = 0L,
        var cpuBackgroundMs: Long = 0L,
        var wakelockMs: Long = 0L,
        var gpsMs: Long = 0L,
        var networkBytes: Long = 0L,
        var fgsMs: Long = 0L
    ) {
        /**
         * 获取该 UID 的 CPU 总体真实运算耗时（毫秒）。
         * 取用户态与内核态之和与前后台 CPU 之和的较大者。
         *
         * @return CPU 综合总耗时（毫秒）
         */
        fun getTotalCpuMs(): Long {
            val sumUsrSys = cpuUserMs + cpuSystemMs
            val sumFgBg = cpuForegroundMs + cpuBackgroundMs
            return maxOf(sumUsrSys, sumFgBg)
        }
    }

    /**
     * 解析 dumpsys batterystats 返回的整体放电概要信息。
     *
     * @property capacityMah 电池满电/设计容量（mAh）
     * @property computedDrainMah 系统计算得到的总放电量（mAh）
     * @property dischargeDurationMs 自断开充电以来的真实放电总时长（毫秒）
     * @property screenOnDurationMs 自断开充电以来的真实亮屏时长（毫秒）
     * @property screenOffDurationMs 自断开充电以来的真实息屏时长（毫秒）
     * @property screenOffDrainMah 自断开充电以来的真实息屏放电量（mAh）
     * @property screenOffAwakeDurationMs 息屏期间 CPU 处于唤醒活跃状态的真实时长（毫秒）
     * @property screenOffDeepSleepDurationMs 息屏期间系统进入深度睡眠挂起状态的真实时长（毫秒）
     * @property screenOffAwakeDrainMah 息屏唤醒期间消耗的电量（mAh）
     * @property screenOffDeepSleepDrainMah 深度睡眠期间消耗的电量（mAh）
     * @property screenDrainMah 自断开充电以来的真实屏幕硬件放电量（mAh）
     * @property appList 解析得到的应用耗电实体列表
     * @property screenDrainMah 自断开充电以来的真实屏幕硬件放电量（mAh）
     * @property cellularDrainMah 蜂窝网络基带（Cellular / Modem）硬件放电量（mAh）
     * @property wifiDrainMah 无线局域网（Wi-Fi）硬件放电量（mAh）
     * @property bluetoothDrainMah 蓝牙（Bluetooth）硬件放电量（mAh）
     * @property idleDrainMah 系统底层统计的设备空闲/待机纯放电量（mAh）
     * @property historyLevelPoints 解析得到的系统权威电量历史时间点与电量百分比序列列表 [List<Pair<Long, Int>>]
     * @property detectedUnplugTs 从底层历史账本中精确探测到的最近一次断开充电器的物理时间戳（毫秒，可选）
     * @property detectedUnplugLevel 从底层历史账本中精确探测到的最近一次断开充电器瞬间的电池电量（百分比，可选）
     * @property totalWakeupCount 自断开充电以来的系统内核或唤醒锁总唤醒次数（若无法获取为 null）
     * @property screenOnCount 自断开充电以来的屏幕点亮次数（若无法获取为 null）
     */
    data class BatteryStatsResult(
        val capacityMah: Float,
        val computedDrainMah: Float,
        val dischargeDurationMs: Long,
        val screenOnDurationMs: Long,
        val screenOffDurationMs: Long = 0L,
        val screenOffDrainMah: Float = 0f,
        val screenOffAwakeDurationMs: Long = 0L,
        val screenOffDeepSleepDurationMs: Long = 0L,
        val screenOffAwakeDrainMah: Float = 0f,
        val screenOffDeepSleepDrainMah: Float = 0f,
        val appList: List<AppPowerUsageItem>,
        val screenDrainMah: Float = 0f,
        val cellularDrainMah: Float = 0f,
        val wifiDrainMah: Float = 0f,
        val bluetoothDrainMah: Float = 0f,
        val idleDrainMah: Float = 0f,
        val historyLevelPoints: List<Pair<Long, Int>> = emptyList(),
        val historyTempPoints: List<Pair<Long, Float>> = emptyList(),
        val detectedUnplugTs: Long? = null,
        val detectedUnplugLevel: Int? = null,
        val totalWakeupCount: Int? = null,
        val screenOnCount: Int? = null
    )

    /**
     * 执行 dumpsys batterystats 并解析各应用真实功耗与放电概要。
     *
     * @param batteryVoltageVolts 当前测得的电池电压（单位：伏特 V，用于换算 W）
     * @param batteryTempCelsius 当前测得的电池温度（单位：摄氏度 ℃）
     * @return 包含概要及各应用耗电列表的解析结果 [BatteryStatsResult]
     */
    /**
     * 执行 dumpsys batterystats 并解析各应用真实功耗与放电概要。
     * 自动通过 dumpsys batterystats --checkin 与文本段落双通道提取各 UID 真实硬件统计（CPU、网络、唤醒锁与 GPS），
     * 并支持在底层历史缺损时由外部传入本地采样点兜底。
     *
     * @param batteryVoltageVolts 当前测得的电池电压（单位：伏特 V，用于换算 W）
     * @param batteryTempCelsius 当前测得的电池温度（单位：摄氏度 ℃）
     * @param unplugTime 最近一次断开充电或手动重置的时间戳（毫秒），默认为 0L
     * @param localHistoryTempPoints 本地放电时序温度采样点列表（用于 dumpsys 历史缺损时兜底）
     * @param enableBackgroundStats 是否开启后台统计（默认 false）
     * @return 包含概要及各应用耗电列表的解析结果 [BatteryStatsResult]
     */
    fun parseChargedBatteryStats(
        batteryVoltageVolts: Float,
        batteryTempCelsius: Float,
        unplugTime: Long = 0L,
        localHistoryTempPoints: List<Pair<Long, Float>> = emptyList(),
        enableBackgroundStats: Boolean = false
    ): BatteryStatsResult {
        // 1. 通过全局缓存与异步预热机制极速加载全系统所有应用的 UID 到包名映射表
        val uidPkgMap = loadUidPackageMap()

        val now = System.currentTimeMillis()
        // 2. 检查会话级短时缓存（2.5 秒内高频连击防抖，避免瞬间重复拉起耗电命令）
        val cachedText = rawBatterystatsCache
        val rawOutput = if (cachedText != null && (now - rawBatterystatsCacheTime) in 0..2500L && cachedText.isNotBlank()) {
            cachedText
        } else {
            // 3. 优先执行 dumpsys batterystats --charged；若其已完整包含耗电与历史段落则直接采纳；
            // 若缺失段落，单次执行完整的 dumpsys batterystats，严格杜绝多重连续 fallback 轰炸 CPU
            val initial = executeShizukuCommand("dumpsys batterystats --charged")
            var output = if (initial.isNotBlank() && initial.contains("Estimated power use") && initial.contains("Battery History", ignoreCase = true)) {
                initial
            } else {
                executeShizukuCommand("dumpsys batterystats")
            }
            // 4. 若全量输出中仍未包含 Battery History（部分机型系统裁剪默认输出），定向补充单次轻量 --history
            if (output.isNotBlank() && !output.contains("Battery History", ignoreCase = true)) {
                val hist = executeShizukuCommand("dumpsys batterystats --history")
                if (hist.isNotBlank() && hist.contains("Battery History", ignoreCase = true)) {
                    output = hist + "\n" + output
                }
            }
            if (output.isNotBlank()) {
                rawBatterystatsCache = output
                rawBatterystatsCacheTime = now
            }
            output
        }

        if (rawOutput.isBlank()) {
            return BatteryStatsResult(
                capacityMah = 4500f,
                computedDrainMah = 0f,
                dischargeDurationMs = 0L,
                screenOnDurationMs = 0L,
                screenOffDurationMs = 0L,
                screenOffDrainMah = 0f,
                appList = emptyList()
            )
        }

        val hwStats = if (enableBackgroundStats) {
            val plainHw = parseHardwareStatsFromPlainText(rawOutput)
            if (plainHw.isNotEmpty()) {
                plainHw
            } else {
                val checkinOutput = executeShizukuCommand("dumpsys batterystats --checkin")
                parseHardwareStatsFromCheckin(checkinOutput)
            }
        } else {
            emptyMap()
        }

        return parseStatsText(
            rawText = rawOutput,
            voltageVolts = batteryVoltageVolts,
            tempCelsius = batteryTempCelsius,
            uidPkgMap = uidPkgMap,
            unplugTime = unplugTime,
            hwStatsMap = hwStats,
            localHistoryTempPoints = localHistoryTempPoints,
            enableBackgroundStats = enableBackgroundStats
        )
    }

    /**
     * 解析 dumpsys 原始输出字符串。
     *
     * @param rawText dumpsys batterystats 原始文本
     * @param voltageVolts 电池电压
     * @param tempCelsius 电池温度
     * @param uidPkgMap 事先通过提权获取的 UID 到包名映射字典
     * @param unplugTime 最近一次断开充电或手动重置的时间戳（毫秒），默认为 0L
     * @param hwStatsMap 事先通过 Checkin 或文本扫描提取的各 UID 权威硬件开销字典
     * @param localHistoryTempPoints 本地放电时序温度采样点列表（用于 dumpsys 历史缺损时兜底）
     * @param enableBackgroundStats 是否开启后台统计（默认 false）
     * @return 解析完成的 [BatteryStatsResult]
     */
    fun parseStatsText(
        rawText: String,
        voltageVolts: Float,
        tempCelsius: Float,
        uidPkgMap: Map<Int, String> = emptyMap(),
        unplugTime: Long = 0L,
        hwStatsMap: Map<Int, UidHardwareStats> = emptyMap(),
        localHistoryTempPoints: List<Pair<Long, Float>> = emptyList(),
        enableBackgroundStats: Boolean = false
    ): BatteryStatsResult {
        val pm = context.packageManager
        val summary = parseDischargeSummaryFromText(rawText, unplugTime)
        var capacityMah = summary.capacityMah
        var computedDrainMah = summary.computedDrainMah
        var screenDrainMah = summary.screenDrainMah
        var cellularDrainMah = summary.cellularDrainMah
        var wifiDrainMah = summary.wifiDrainMah
        var bluetoothDrainMah = summary.bluetoothDrainMah
        var idleDrainMah = summary.idleDrainMah
        var dischargeDurationMs = summary.dischargeDurationMs
        var screenOnDurationMs = summary.screenOnDurationMs
        val screenOffDurationMs = summary.screenOffDurationMs
        val screenOffAwakeDurationMs = summary.screenOffAwakeDurationMs
        val screenOffDeepSleepDurationMs = summary.screenOffDeepSleepDurationMs
        val screenOffDrainMah = summary.screenOffDrainMah
        val screenOffAwakeDrainMah = summary.screenOffAwakeDrainMah
        val screenOffDeepSleepDrainMah = summary.screenOffDeepSleepDrainMah

        val now = System.currentTimeMillis()
        val elapsedSinceUnplug = if (unplugTime > 0L) (now - unplugTime).coerceAtLeast(1000L) else 0L
        val isHistoricalDumpsys = unplugTime > 0L && dischargeDurationMs > (elapsedSinceUnplug + 10000L)

        // 4. 逐行提取 Estimated power use 中的各 Uid 耗电及 Battery History 真实电量轨迹点序列
        val parsedAppMap = mutableMapOf<String, AppPowerUsageItem>()
        val pkgDrainMahMap = mutableMapOf<String, Float>()
        val historyPoints = mutableListOf<Pair<Long, Int>>()
        val historyTempList = mutableListOf<Float>()
        val historyTempPoints = mutableListOf<Pair<Long, Float>>()
        var inPowerUseSection = false
        var inBatteryHistorySection = false
        var inDischargeStepSection = false
        var historyBaseTs = if (unplugTime > 0L) unplugTime else (now - dischargeDurationMs)
        var currentHistoryTs = historyBaseTs

        var detectedUnplugTs: Long? = null
        var detectedUnplugLevel: Int? = null
        var lastPluggedTs: Long? = null

        for (line in rawText.lineSequence()) {
            val trimmed = line.trim()

            // 监听 Discharge step durations 段落
            if (trimmed.startsWith("Discharge step durations:", ignoreCase = true)) {
                inDischargeStepSection = true
                continue
            }
            if (inDischargeStepSection) {
                if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                    inDischargeStepSection = false
                } else {
                    // 仅监听放电步进段落结构，绝不采集历史高电量用于未断电周期保底
                }
            }

            // 监听 RESET:TIME 基准时间行
            val resetMatcher = REGEX_RESET_TIME.matcher(trimmed)
            if (resetMatcher.find()) {
                try {
                    val cal = Calendar.getInstance()
                    cal.set(
                        resetMatcher.group(1)!!.toInt(),
                        resetMatcher.group(2)!!.toInt() - 1,
                        resetMatcher.group(3)!!.toInt(),
                        resetMatcher.group(4)!!.toInt(),
                        resetMatcher.group(5)!!.toInt(),
                        resetMatcher.group(6)!!.toInt()
                    )
                    currentHistoryTs = cal.timeInMillis
                } catch (_: Exception) {}
            }

            // 监听 Battery History 段落
            if (trimmed.startsWith("Battery History", ignoreCase = true)) {
                inBatteryHistorySection = true
                continue
            }

            if (inBatteryHistorySection) {
                if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                    if (trimmed.startsWith("Statistics since", ignoreCase = true) ||
                        trimmed.startsWith("Estimated power use", ignoreCase = true) ||
                        trimmed.startsWith("Per-app", ignoreCase = true)) {
                        inBatteryHistorySection = false
                    }
                }
                if (inBatteryHistorySection) {
                    // 1. 提取行首可能携带的时间增量步长（如 +1m23s456ms、+3s100ms 等）
                    var deltaMs = 0L
                    val hMatcher = REGEX_BATTERY_HISTORY_LINE.matcher(trimmed)
                    if (hMatcher.find()) {
                        val deltaStr = hMatcher.group(1) ?: ""
                        if (deltaStr.isNotEmpty() && deltaStr != "0") {
                            deltaMs = parseDurationStringToMs(deltaStr)
                        }
                        val level = hMatcher.group(2)?.toIntOrNull()
                        if (level != null && level in 1..100) {
                            currentHistoryTs += deltaMs
                            deltaMs = 0L
                            val isUnplug = trimmed.contains("-plugged", ignoreCase = true)
                            val isPlug = trimmed.contains("+plugged", ignoreCase = true)
                            if (isUnplug) {
                                detectedUnplugTs = currentHistoryTs
                                detectedUnplugLevel = level
                            } else if (isPlug) {
                                lastPluggedTs = currentHistoryTs
                            }
                            historyPoints.add(Pair(currentHistoryTs, level))
                        }
                    } else {
                        val deltaMatcher = REGEX_HISTORY_TIME_DELTA.matcher(trimmed)
                        if (deltaMatcher.find()) {
                            val deltaStr = deltaMatcher.group(1) ?: ""
                            if (deltaStr.isNotEmpty() && deltaStr != "0" && (deltaStr.startsWith("+") || deltaStr.startsWith("-") || deltaStr.contains("ms") || deltaStr.contains("s") || deltaStr.contains("m") || deltaStr.contains("h"))) {
                                deltaMs = parseDurationStringToMs(deltaStr)
                            }
                        }
                        val levelMatcher = REGEX_HISTORY_LEVEL.matcher(trimmed)
                        if (levelMatcher.find()) {
                            val level = levelMatcher.group(1)?.toIntOrNull()
                            if (level != null && level in 1..100) {
                                currentHistoryTs += deltaMs
                                deltaMs = 0L
                                val isUnplug = trimmed.contains("-plugged", ignoreCase = true)
                                val isPlug = trimmed.contains("+plugged", ignoreCase = true)
                                if (isUnplug) {
                                    detectedUnplugTs = currentHistoryTs
                                    detectedUnplugLevel = level
                                } else if (isPlug) {
                                    lastPluggedTs = currentHistoryTs
                                }
                                historyPoints.add(Pair(currentHistoryTs, level))
                            }
                        }
                    }

                    if (deltaMs > 0L) {
                        currentHistoryTs += deltaMs
                    }

                    // 2. 提取该时序点的电池温度（系统记录单位为 0.1℃，转换为摄氏度）
                    val tempMatcher = REGEX_HISTORY_TEMP.matcher(trimmed)
                    if (tempMatcher.find()) {
                        val rawT = tempMatcher.group(1)?.toFloatOrNull()
                        if (rawT != null) {
                            val tVal = Math.round(rawT) / 10f
                            historyTempList.add(tVal)
                            historyTempPoints.add(Pair(currentHistoryTs, tVal))
                        }
                    }
                }
            }

            if (trimmed.startsWith("Estimated power use", ignoreCase = true)) {
                inPowerUseSection = true
                continue
            }

            if (inPowerUseSection) {
                // 遇到明显的大段落结束标记时才结束
                if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                    if (trimmed.startsWith("All ", ignoreCase = true) ||
                        trimmed.startsWith("Cellular statistics", ignoreCase = true) ||
                        trimmed.startsWith("Per-app ", ignoreCase = true) ||
                        trimmed.startsWith("Battery History", ignoreCase = true) ||
                        trimmed.startsWith("Statistics since", ignoreCase = true)) {
                        inPowerUseSection = false
                        continue
                    }
                }

                // 提取屏幕硬件单独放电量（如 "Screen: 25.1"）
                val screenDrainMatcher = REGEX_SCREEN_DRAIN_LINE.matcher(trimmed)
                if (screenDrainMatcher.find()) {
                    val sDrain = screenDrainMatcher.group(1)?.toFloatOrNull() ?: 0f
                    if (sDrain > screenDrainMah) {
                        screenDrainMah = sDrain
                    }
                }

                // 提取基带蜂窝网络硬件单独放电量（如 "Cellular standby: 45.2" 或 "Cellular: 45.2"）
                val cellularDrainMatcher = REGEX_CELLULAR_DRAIN.matcher(trimmed)
                if (cellularDrainMatcher.find()) {
                    val cDrain = cellularDrainMatcher.group(1)?.toFloatOrNull() ?: 0f
                    if (cDrain > cellularDrainMah) {
                        cellularDrainMah = cDrain
                    }
                }

                // 提取 Wi-Fi 硬件单独放电量（如 "Wifi: 12.3" 或 "Wi-Fi: 12.3"）
                val wifiDrainMatcher = REGEX_WIFI_DRAIN.matcher(trimmed)
                if (wifiDrainMatcher.find()) {
                    val wDrain = wifiDrainMatcher.group(1)?.toFloatOrNull() ?: 0f
                    if (wDrain > wifiDrainMah) {
                        wifiDrainMah = wDrain
                    }
                }

                // 提取蓝牙硬件单独放电量（如 "Bluetooth: 2.1"）
                val btDrainMatcher = REGEX_BLUETOOTH_DRAIN.matcher(trimmed)
                if (btDrainMatcher.find()) {
                    val bDrain = btDrainMatcher.group(1)?.toFloatOrNull() ?: 0f
                    if (bDrain > bluetoothDrainMah) {
                        bluetoothDrainMah = bDrain
                    }
                }

                // 提取空闲/待机底噪单独放电量（如 "Idle: 15.0" 或 "Device standby: 15.0"）
                val idleDrainInSecMatcher = REGEX_IDLE_DRAIN.matcher(trimmed)
                if (idleDrainInSecMatcher.find()) {
                    val iDrain = idleDrainInSecMatcher.group(1)?.toFloatOrNull() ?: 0f
                    if (iDrain > idleDrainMah) {
                        idleDrainMah = iDrain
                    }
                }

                // 兼容匹配：Uid 10234: 345.2、Uid 10234 (com.tencent.mobileqq): 345.2、Uid u0_a234 (com.tencent.mm): 156.2 ( cpu=120 ) 以及已卸载应用 Uid 10234 (uninstalled): 15.2、UNINSTALLED: 12.3 等真实格式
                val uidMatcher = REGEX_UID_POWER.matcher(trimmed)
                if (uidMatcher.find()) {
                    val uidRaw = uidMatcher.group(1) ?: "uninstalled"
                    val directPkg = uidMatcher.group(2)?.trim()
                    val drainMah = uidMatcher.group(3)?.toFloatOrNull() ?: 0f
                    val extraDetails = uidMatcher.group(4) ?: ""

                    val uid = convertUidStringToNumeric(uidRaw)
                    val appId = if (uid > 0) uid % 100000 else -1
                    val isUserAppSpace = appId >= android.os.Process.FIRST_APPLICATION_UID // 10000
                    val isExplicitlyUninstalled = uidRaw.equals("uninstalled", ignoreCase = true) ||
                            directPkg.equals("uninstalled", ignoreCase = true) ||
                            (extraDetails.contains("uninstalled", ignoreCase = true) && !extraDetails.contains("="))

                    // 只要产生了有效放电记录（> 0.001 mAh），即纳入统计
                    if ((uid > 0 || isExplicitlyUninstalled) && drainMah > 0.001f) {
                        // 优先提取 dumpsys 直接携带的包名，次查当前 UID 映射表，次查持久化历史 UID 缓存（跨卸载重装溯源），次查本地持久化仓库，次选多用户换算与系统 pm 及 Shizuku 特权兜底
                        val resolvedPkg = if (!directPkg.isNullOrEmpty() && directPkg.contains(".") && !isExplicitlyUninstalled) {
                            directPkg
                        } else {
                            uidPkgMap[uid]
                                ?: (if (uid > 0) cachedUidPkgMap[uid] else null)
                                ?: (if (uid > 0) AppIconCacheManager.getPackageNameByUid(context, uid) else null)
                                ?: (if (uid >= 100000) uidPkgMap[uid % 100000] ?: cachedUidPkgMap[uid % 100000] ?: AppIconCacheManager.getPackageNameByUid(context, uid % 100000) else null)
                                ?: (if (uid > 0) getPackagesForUidSafely(pm, uid) else null)
                                ?: (if (uid > 0) resolvePackageNameForUid(uid) else null)
                        }

                        // 核心规则：区分用户应用空间（appId >= 10000）与系统底层守护进程（appId < 10000）
                        val effectivePkg: String
                        val isUninstalled: Boolean

                        if (!resolvedPkg.isNullOrEmpty()) {
                            effectivePkg = resolvedPkg
                            val isPkgNotFound = if (!AppPowerUsageItem.isUninstalledPackage(resolvedPkg)) {
                                try {
                                    pm.getApplicationInfo(resolvedPkg, 0)
                                    false
                                } catch (_: Exception) {
                                    true
                                }
                            } else {
                                false
                            }
                            isUninstalled = isExplicitlyUninstalled || isPkgNotFound || AppPowerUsageItem.isUninstalledPackage(effectivePkg)
                        } else if (isUserAppSpace || isExplicitlyUninstalled) {
                            // 真正用户应用空间的已卸载应用，但无具体包名可追溯：统一归纳为单一清晰的汇总条目，杜绝 10234 等零碎数字代号刷屏
                            effectivePkg = "uninstalled_app_summary"
                            isUninstalled = true
                        } else {
                            // 系统底层硬件守护进程或系统原生服务（UID < 10000，如 1066、1069、1092、1072、2903 等）
                            // 严禁赋予已卸载标记，严禁作为已卸载应用向用户展示
                            effectivePkg = "system:daemon_$uid"
                            isUninstalled = false
                        }

                        val (rawFgMs, rawBackgroundMs, cpuMs) = parseAppTimesFromDetails(
                            extraDetails,
                            dischargeDurationMs,
                            isHistoricalDumpsys
                        )

                        val hw = if (uid > 0) hwStatsMap[uid] else null
                        val realCpuMs = if (hw != null && hw.getTotalCpuMs() > 0L) hw.getTotalCpuMs() else cpuMs
                        val totalDirectEnergyWh = (drainMah * voltageVolts) / 1000f

                        // 关键突破：针对负一屏、电话等交互式系统应用，优先采用后台秒级硬件放电采样实测的真实前台壁钟工时，
                        // 杜绝因缺失 dumpsys 显式 fg= 标签而回退为微小的 CPU 运算时间导致的严重缩水
                        val realtimeSampleDurationMs = if (!isUninstalled) {
                            com.battery.analysis.manager.PowerUsageManager.getInstance(context).getAppRealtimeDurationMs(effectivePkg)
                        } else {
                            0L
                        }
                        val foregroundMs = if (realtimeSampleDurationMs > 0L) {
                            maxOf(rawFgMs, realtimeSampleDurationMs).coerceAtMost(dischargeDurationMs)
                        } else if (rawFgMs > 0L) {
                            rawFgMs
                        } else {
                            0L
                        }

                        // 真实有效性能耗门禁：
                        // 1. 若未开启后台统计，纯后台系统应用（foregroundMs <= 0L 且非已卸载应用）跳过；
                        // 2. 对于已卸载应用条目，若既无前台工时（foregroundMs <= 0L）且能耗低于物理有效门限（< 0.0005Wh，在界面上显示为 -- 或 <0.001Wh），
                        //    属于系统底层微小量化底噪，直接跳过，杜绝 0 耗电无效条目在主列表刷屏！
                        if (!enableBackgroundStats) {
                            if (foregroundMs <= 0L) {
                                if (!isUninstalled || totalDirectEnergyWh < 0.0005f) {
                                    continue
                                }
                            }
                        }

                        val backgroundMs = if (enableBackgroundStats) rawBackgroundMs else 0L

                        val baseBg = if (hw != null && enableBackgroundStats) {
                            val bgCpu = (hw.getTotalCpuMs() - foregroundMs).coerceAtLeast(0L)
                            val directBg = hw.cpuBackgroundMs
                            maxOf(bgCpu, directBg) + hw.wakelockMs
                        } else {
                            backgroundMs
                        }

                        val isGame = if (!isUninstalled) com.battery.analysis.manager.PowerUsageManager.getInstance(context).isGameApp(effectivePkg) else false
                        val (fgEnergyWh, bgEnergyWh, safeBgMs) = if (enableBackgroundStats) {
                            decoupleAppEnergyAndTimes(
                                totalEnergy = totalDirectEnergyWh,
                                foregroundMs = foregroundMs,
                                backgroundMs = maxOf(backgroundMs, baseBg),
                                cpuMs = realCpuMs,
                                dischargeMs = dischargeDurationMs,
                                isGame = isGame
                            )
                        } else {
                            Triple(totalDirectEnergyWh, 0f, 0L)
                        }
                        val effectiveBackgroundMs = if (enableBackgroundStats) safeBgMs else 0L

                        // 运行平均功耗计算：独立核算前台与后台，并避免微小时长除法放大
                        val fgHours = if (foregroundMs > 0L) foregroundMs / 3600000.0 else 0.0
                        val bgHours = if (effectiveBackgroundMs > 0L) effectiveBackgroundMs / 3600000.0 else 0.0
                        val fgWatts = if (fgHours > 0.0 && fgEnergyWh > 0f) (fgEnergyWh / fgHours).toFloat() else 0f
                        val bgWatts = if (bgHours > 0.0 && bgEnergyWh > 0f) (bgEnergyWh / bgHours).toFloat() else 0f
                        val avgWatts = if (fgWatts > 0f) fgWatts else bgWatts

                        val appTemp = tempCelsius
                        val maxTemp = tempCelsius

                        val realNetBytes = hw?.networkBytes ?: 0L
                        val realWakeMs = hw?.wakelockMs ?: 0L
                        val realGpsMs = hw?.gpsMs ?: 0L
                        val realFgsMs = hw?.fgsMs ?: 0L

                        val appName = getAppName(effectivePkg, pm)
                        val newItem = AppPowerUsageItem(
                            packageName = effectivePkg,
                            appName = appName,
                            icon = null,
                            foregroundTimeMs = foregroundMs,
                            avgPowerWatts = avgWatts,
                            avgTemperature = appTemp,
                            maxTemperature = maxTemp,
                            lastUsedTimeMs = System.currentTimeMillis(),
                            directEnergyWh = totalDirectEnergyWh,
                            backgroundTimeMs = effectiveBackgroundMs,
                            foregroundEnergyWh = fgEnergyWh,
                            backgroundEnergyWh = bgEnergyWh,
                            cpuTimeMs = realCpuMs,
                            networkBytes = realNetBytes,
                            wakelockTimeMs = realWakeMs,
                            gpsTimeMs = realGpsMs,
                            foregroundPowerWatts = fgWatts,
                            backgroundPowerWatts = bgWatts,
                            fgsDurationMs = realFgsMs,
                            isUninstalled = isUninstalled
                        )

                        // 核心：若同一包名已存在于列表（例如卸载重装前后产生了多个不同 UID），执行物理守恒合并
                        val existing = parsedAppMap[effectivePkg]
                        if (existing != null) {
                            parsedAppMap[effectivePkg] = existing.mergeWith(newItem)
                            pkgDrainMahMap[effectivePkg] = (pkgDrainMahMap[effectivePkg] ?: 0f) + drainMah
                        } else {
                            parsedAppMap[effectivePkg] = newItem
                            pkgDrainMahMap[effectivePkg] = drainMah
                        }
                    }
                }
            }
        }

        // 4.1 融合时序温度点：优先使用 dumpsys 提取的时序温度，若为空则由本地放电时序采样点兜底
        val effectiveTempPoints = if (historyTempPoints.isNotEmpty()) {
            historyTempPoints
        } else {
            localHistoryTempPoints
        }
        val effectiveTempList = if (historyTempList.isNotEmpty()) {
            historyTempList
        } else {
            effectiveTempPoints.map { it.second }
        }

        // 计算放电周期内的真实电池温度统计指标（平均温度与最高温度）
        val cycleAvgTemp = if (effectiveTempList.isNotEmpty()) {
            ((Math.round(effectiveTempList.average() * 10.0) / 10.0).toFloat())
        } else {
            (Math.round(tempCelsius * 10f) / 10f)
        }
        val cycleMaxTemp = if (effectiveTempList.isNotEmpty()) {
            val maxRecorded = effectiveTempList.maxOrNull() ?: tempCelsius
            (Math.round(maxRecorded * 10f) / 10f).coerceAtLeast(cycleAvgTemp)
        } else {
            cycleAvgTemp
        }

        // 校准已从 dumpsys 解析出的应用温度，确保严格对齐放电周期的真实温度统计
        for (key in parsedAppMap.keys.toList()) {
            val item = parsedAppMap[key] ?: continue
            parsedAppMap[key] = item.copy(
                avgTemperature = cycleAvgTemp,
                maxTemperature = cycleMaxTemp
            )
        }

        // 5. 智能融合：仅针对 dumpsys 遗漏但系统确实有前台记录的应用进行补全，不覆盖 dumpsys 原始前台时间与功率
        val userAppList = mergeWithUsageStatsUserApps(
            parsedAppMap,
            pkgDrainMahMap,
            dischargeDurationMs,
            voltageVolts,
            cycleAvgTemp,
            cycleMaxTemp,
            unplugTime,
            hwStatsMap,
            enableBackgroundStats
        )

        // 6. 若仍未匹配到亮屏时长，通过所有前台应用的累计活跃时长进行真实计算
        if (screenOnDurationMs <= 0L) {
            val sumFg = userAppList.map { it.foregroundTimeMs }.sum()
            screenOnDurationMs = if (sumFg > 0) sumFg.coerceAtMost(dischargeDurationMs) else 0L
        }

        // 上限以本次放电周期的实际总时长 dischargeDurationMs 为准，单应用前台与后台总耗时不可超过整机放电总时长
        val maxAllowedTimeMs = dischargeDurationMs
        val validatedList = userAppList.map { item ->
            val safeFg = item.foregroundTimeMs.coerceIn(0L, maxAllowedTimeMs)
            val maxBgForApp = if (enableBackgroundStats) (maxAllowedTimeMs - safeFg).coerceAtLeast(0L) else 0L
            val safeBg = if (enableBackgroundStats) item.backgroundTimeMs.coerceIn(0L, maxBgForApp) else 0L
            if (safeFg != item.foregroundTimeMs || safeBg != item.backgroundTimeMs) {
                item.copy(foregroundTimeMs = safeFg, backgroundTimeMs = safeBg)
            } else {
                item
            }
        }.filter {
            if (enableBackgroundStats) {
                it.foregroundTimeMs > 0L || it.backgroundTimeMs > 0L || it.energyWh > 0.001f || ((it.directEnergyWh ?: 0f) > 0.001f)
            } else {
                it.foregroundTimeMs > 0L || (it.isUninstalledApp() && it.hasEffectiveEnergy()) || ((it.directEnergyWh ?: 0f) > 0.001f)
            }
        }.toMutableList()

        // 7. 校验最近一次拔电起点与消除长段充满待机平线
        // 遵循物理客观真值原则：若未探测到真实断开充电事件，拔电时间戳与电量如实为 null，绝不伪造保底
        var finalUnplugTs = detectedUnplugTs
        var finalUnplugLevel = detectedUnplugLevel


        var filteredHistoryPoints = historyPoints
        val targetUnplugTs = finalUnplugTs
        if (targetUnplugTs != null && (lastPluggedTs == null || targetUnplugTs >= lastPluggedTs)) {
            val afterUnplug = historyPoints.filter { it.first >= targetUnplugTs }
            if (afterUnplug.isNotEmpty()) {
                filteredHistoryPoints = afterUnplug.toMutableList()
            }
            val realElapsed = (now - targetUnplugTs).coerceAtLeast(1000L)
            if (realElapsed < dischargeDurationMs) {
                dischargeDurationMs = realElapsed
            }
        } else if (historyPoints.size > 2) {
            val firstDropIdx = historyPoints.indexOfFirst { it.second < (historyPoints.firstOrNull()?.second ?: 100) }
            if (firstDropIdx > 1) {
                val dropPoint = historyPoints[firstDropIdx]
                val prevPoint = historyPoints[firstDropIdx - 1]
                if (dropPoint.first - historyPoints.first().first > 1800000L) {
                    filteredHistoryPoints = historyPoints.subList(firstDropIdx - 1, historyPoints.size).toMutableList()
                    if (finalUnplugLevel == null) {
                        finalUnplugLevel = prevPoint.second
                    }
                    if (finalUnplugTs == null) {
                        finalUnplugTs = prevPoint.first
                    }
                }
            }
        }

        // 8. 总放电量：忠实保留 dumpsys 提供的原始 computedDrainMah，若 dumpsys 未提供（<= 0f）则取应用及屏幕实耗之和
        val totalAppWh = validatedList.sumOf { it.energyWh.toDouble() }.toFloat()
        val appMah = if (voltageVolts > 0f) (totalAppWh * 1000f) / voltageVolts else 0f
        val sumAppScreenMah = appMah + screenDrainMah
        if (computedDrainMah <= 0f && validatedList.isNotEmpty()) {
            computedDrainMah = sumAppScreenMah
        }

        // 9. 息屏待机放电量严格反映系统真实测量，严禁将整机总放电扣除前台应用后的结余残差按时间分摊给息屏，
        // 彻底杜绝全局总能量向息屏倒灌导致息屏能耗与唤醒功耗严重失真；若底层未记录则保持真实 0f，由高精度 1Hz 微积分客观结算。

        // 10. 排序策略：用户安装的常用三方应用（带启动图标或非系统应用）排在最前，系统底层进程排在后方
        validatedList.sortWith(compareByDescending<AppPowerUsageItem> { isUserInstalledApp(it.packageName) }
            .thenByDescending { it.foregroundTimeMs }
            .thenByDescending { it.avgPowerWatts })

        return BatteryStatsResult(
            capacityMah = capacityMah,
            computedDrainMah = computedDrainMah,
            dischargeDurationMs = dischargeDurationMs,
            screenOnDurationMs = screenOnDurationMs,
            screenOffDurationMs = screenOffDurationMs,
            screenOffDrainMah = screenOffDrainMah,
            screenOffAwakeDurationMs = screenOffAwakeDurationMs,
            screenOffDeepSleepDurationMs = screenOffDeepSleepDurationMs,
            screenOffAwakeDrainMah = screenOffAwakeDrainMah,
            screenOffDeepSleepDrainMah = screenOffDeepSleepDrainMah,
            appList = validatedList,
            screenDrainMah = screenDrainMah,
            cellularDrainMah = cellularDrainMah,
            wifiDrainMah = wifiDrainMah,
            bluetoothDrainMah = bluetoothDrainMah,
            idleDrainMah = idleDrainMah,
            historyLevelPoints = filteredHistoryPoints,
            historyTempPoints = effectiveTempPoints,
            detectedUnplugTs = finalUnplugTs,
            detectedUnplugLevel = finalUnplugLevel,
            totalWakeupCount = summary.totalWakeupCount,
            screenOnCount = summary.screenOnCount
        )
    }

    /**
     * 异步在后台线程中通过 Shizuku 执行 pm list packages -U 并合并至全局 UID 缓存，避免冷启动下拉刷新被此命令阻塞数秒。
     */
    /**
     * 将已知的 UID 到包名映射异步持久化至本地存储，确保进程重启后历史放电周期的 UID 映射关系依然可追溯。
     */
    private fun persistUidPackageMapAsync() {
        ioScope.launch {
            try {
                val prefs = context.getSharedPreferences("battery_uid_pkg_cache", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                for ((uid, pkg) in cachedUidPkgMap) {
                    editor.putString(uid.toString(), pkg)
                }
                editor.apply()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 从本地存储中恢复历史 UID 到包名映射字典。
     */
    private fun restoreUidPackageMapFromPrefs() {
        try {
            val prefs = context.getSharedPreferences("battery_uid_pkg_cache", Context.MODE_PRIVATE)
            val all = prefs.all
            for ((key, value) in all) {
                val uid = key.toIntOrNull()
                val pkg = value as? String
                if (uid != null && !pkg.isNullOrBlank()) {
                    cachedUidPkgMap.putIfAbsent(uid, pkg)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 通过 Shizuku 异步执行 pm list packages -U 完善多用户与隐藏包名的 UID 映射，并持久化到本地。
     */
    private fun loadUidPackageMapViaShizukuAsync() {
        ioScope.launch {
            try {
                // 优先使用 --user all 完整获取所有用户空间（多用户、双开分身、工作资料等）下的应用 UID 映射
                var output = executeShizukuCommand("pm list packages -U --user all")
                if (output.isBlank() || output.contains("Error", ignoreCase = true) || output.contains("Unknown option", ignoreCase = true)) {
                    output = executeShizukuCommand("pm list packages -U")
                }
                if (output.isNotBlank()) {
                    val pattern = Pattern.compile("package:([^\\s]+)\\s+uid:(\\d+)")
                    for (line in output.split('\n')) {
                        val matcher = pattern.matcher(line.trim())
                        if (matcher.find()) {
                            val pkg = matcher.group(1) ?: continue
                            val uid = matcher.group(2)?.toIntOrNull() ?: continue
                            cachedUidPkgMap[uid] = pkg
                        }
                    }
                    persistUidPackageMapAsync()
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 加载全系统所有已安装应用的 UID 到包名映射表。
     * 优先直接读取全局静态内存缓存与本地持久化历史映射；冷启动首次未命中时，优先利用本地 PackageManager 毫秒级极速构建基底映射，
     * 并通过后台异步执行 pm list packages -U 完善多用户与特殊 UID 映射，彻底杜绝冷启动下拉刷新阻塞数秒。
     *
     * @return UID 到包名的映射字典 [Map<Int, String>]
     */
    private fun loadUidPackageMap(): Map<Int, String> {
        if (cachedUidPkgMap.isNotEmpty()) {
            return cachedUidPkgMap
        }
        synchronized(cachedUidPkgMap) {
            if (cachedUidPkgMap.isNotEmpty()) {
                return cachedUidPkgMap
            }
            // 1. 优先从本地历史缓存恢复以往已记录的 UID 映射（保障卸载前 App 的 UID 追溯）
            restoreUidPackageMapFromPrefs()

            // 2. 优先使用本地 PackageManager 毫秒级填充当前已安装应用映射（已声明 QUERY_ALL_PACKAGES 权限）
            try {
                val apps = context.packageManager.getInstalledApplications(0)
                for (app in apps) {
                    cachedUidPkgMap[app.uid] = app.packageName
                }
            } catch (_: Exception) {
            }

            // 3. 异步在后台线程中通过 Shizuku 补充完整的 pm list packages -U（包含系统多用户与不可见包名）
            loadUidPackageMapViaShizukuAsync()
            persistUidPackageMapAsync()

            // 4. 异步在后台线程中增量预热全系统应用的原生小图标与显示名称，确保卸载后 100% 完整保留
            AppIconCacheManager.warmUpInstalledAppsAsync(context)

            return cachedUidPkgMap
        }
    }

    /**
     * 将 Uid 字符串转换为整型 UID，完整兼容纯数字（如 "10234"）与各类 Linux 用户名格式（如 "u0_a234"、"u0a234"、"u10_a56"）。
     *
     * @param uidRaw 原始 UID 字符串
     * @return 转换后的标准整数 UID，失败返回 -1
     */
    private fun convertUidStringToNumeric(uidRaw: String): Int {
        val direct = uidRaw.toIntOrNull()
        if (direct != null) return direct

        // 匹配各类形如 u0_a234, u0a234, u10_a56 的 Android 格式
        val match = REGEX_ANDROID_UID.matcher(uidRaw)
        if (match.find()) {
            val userId = match.group(1)?.toIntOrNull() ?: 0
            val appId = match.group(2)?.toIntOrNull() ?: 0
            return userId * 100000 + 10000 + appId
        }
        return -1
    }

    /**
     * 判断指定包名是否属于负一屏系统组件（如荣耀/华为 hiboard、小米 personalassistant、OPPO assistantscreen、vivo assistant 等）。
     * 统一委托给 [com.battery.analysis.util.AssistantScreenHelper.isAssistantScreenPackage]，
     * 严格排除 YOYO 建议 / 智慧感知后台服务与桌面卡片引擎。
     *
     * @param packageName 待检查的应用程序包名
     * @return 若属于负一屏前台界面返回 true，否则返回 false
     */
    fun isAssistantScreenApp(packageName: String?): Boolean {
        return com.battery.analysis.util.AssistantScreenHelper.isAssistantScreenPackage(packageName)
    }

    /**
     * 检查指定包名是否为用户具有明确前台交互 UI 的系统级组件（如系统设置、相机、图库、通话界面与文档选择器）。
     * 严格排除 ADB Shell、权限控制器、YOYO建议等无独立前台交互界面的系统后台守护进程。
     *
     * @param packageName 待检查的应用程序包名
     * @return 若属于用户前台交互系统组件返回 true，否则返回 false
     */
    fun isInteractiveSystemApp(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val lower = packageName.lowercase()
        // 排除系统底层守护、ADB Shell、权限控制器、YOYO 建议后台服务、游戏管家等
        if (com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(packageName)) {
            return false
        }
        // 电话通话前台界面
        val isInCallApp = lower == "com.android.incallui" ||
                lower == "com.google.android.dialer" ||
                lower == "com.samsung.android.incallui" ||
                lower.contains(".incallui") ||
                lower.contains(".dialer")
        // 负一屏界面
        val isAssistant = isAssistantScreenApp(packageName)
        // 核心系统工具与前台组件
        val isCarProjection = com.battery.analysis.util.MultiDisplayUsageEngine.isCarProjectionPackage(packageName)
        val isSystemUtility = lower.contains("settings") ||
                lower.contains("camera") ||
                lower.contains("gallery") ||
                lower.contains("share") ||
                lower.contains("intentresolver") ||
                lower.contains("documentsui") ||
                lower.contains("packageinstaller") ||
                lower.contains("filemanager")

        return isInCallApp || isAssistant || isCarProjection || isSystemUtility
    }

    /**
     * 判断指定包名是否为用户应用（三方应用、可更新系统应用、有桌面图标、属于桌面启动器或具备前台交互的系统组件）。
     *
     * @param packageName 目标应用包名
     * @return 若属于用户交互应用返回 true，否则返回 false
     */
    private fun isUserInstalledApp(packageName: String): Boolean {
        if (AppPowerUsageItem.isUninstalledPackage(packageName)) {
            return true
        }
        val cached = userInstalledAppCache[packageName]
        if (cached != null) return cached

        val result = try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isInteractiveSys = isInteractiveSystemApp(packageName)
            if (!isSystem || isUpdatedSystem || isInteractiveSys) {
                true
            } else {
                pm.getLaunchIntentForPackage(packageName) != null || isHomeLauncher(packageName)
            }
        } catch (_: Exception) {
            // 若系统已无此包（已被卸载），若在本地磁盘有图标/名称持久化缓存或属于有效第三方包名，如实判定为用户应用
            if (AppIconCacheManager.getSavedAppName(context, packageName) != null ||
                AppIconCacheManager.hasAppIcon(context, packageName) ||
                (packageName.contains(".") && !packageName.startsWith("android") && !packageName.startsWith("com.android."))) {
                !isInteractiveSystemApp(packageName)
            } else {
                isInteractiveSystemApp(packageName)
            }
        }
        userInstalledAppCache[packageName] = result
        return result
    }

    /**
     * 检查指定包名是否为系统内置或当前的桌面启动器（Launcher / Home）。
     * 统一委托给 [com.battery.analysis.util.AssistantScreenHelper.isHomeLauncherPackage]，
     * 杜绝宽泛 `contains("home")` 将智能家居或汽车之家等普通应用误判为桌面启动器。
     *
     * @param packageName 目标应用包名
     * @return 若为桌面启动器返回 true，否则返回 false
     */
    fun isHomeLauncher(packageName: String): Boolean {
        return try {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolveInfos = pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val resolvedHomePkgs = resolveInfos.mapNotNull { it.activityInfo?.packageName }.toSet()
            com.battery.analysis.util.AssistantScreenHelper.isHomeLauncherPackage(
                packageName = packageName,
                resolvedHomePackages = resolvedHomePkgs
            )
        } catch (_: Exception) {
            com.battery.analysis.util.AssistantScreenHelper.isHomeLauncherPackage(packageName)
        }
    }

    /**
     * 将解析到的 App 列表与系统 UsageStats 中的前台三方应用进行深度融合。
     *
     * @param existingMap 已解析的 App 映射字典
     * @param dischargeMs 总放电时长
     * @param voltage 电池电压
     * @param baseTemp 基础温度
     * @return 融合后的完整应用耗电列表 [MutableList<AppPowerUsageItem>]
     */
    /**
     * 基于 UsageEvents 精准提取指定时间区间 [startTime, endTime] 内各应用的前台活跃毫秒数。
     * 采用严格的单前台应用生命周期状态机，仅认准 ACTIVITY_RESUMED 至 ACTIVITY_PAUSED，
     * 并向前回溯探测区间开始时刻处于活跃的应用，彻底杜绝孤立事件或后台被杀（ACTIVITY_STOPPED）导致的误判与虚高。
     *
     * @param usm UsageStatsManager 实例
     * @param startTime 统计起始时间戳（毫秒）
     * @param endTime 统计结束时间戳（毫秒）
     * @return 包名对应的前台活跃时长（毫秒）映射表
     */
    /**
     * 基于多显示屏并发事件状态机查询指定时间区间内各应用的前台活跃时长（毫秒）。
     * 统一复用 [PowerUsageManager.queryPreciseForegroundTimes]，消除普通模式与 Shizuku 模式的状态机口径漂移，
     * 完整支持荣耀车联（HiCar / CarLife 虚拟屏导航）在手机主屏熄屏或双屏并发时的精确时长统计。
     *
     * @param usm 系统 UsageStatsManager 实例
     * @param startTime 统计起始时间戳（毫秒）
     * @param endTime 统计结束时间戳（毫秒）
     * @return 包名对应的前台活跃时长（毫秒）映射表
     */
    private fun queryPreciseForegroundTimes(
        usm: UsageStatsManager,
        startTime: Long,
        endTime: Long
    ): Map<String, Long> {
        return com.battery.analysis.manager.PowerUsageManager.getInstance(context)
            .queryPreciseForegroundTimes(usm, startTime, endTime)
    }

    /**
     * 结合系统应用使用情况管理器与底层硬件指标，对 dumpsys 数据进行前台时间与硬件开销辅助补全。
     * 当 dumpsys 详情中未携带具体前台时间（top/fg 字段缺省）时，通过 UsageStats 增量精准补全前台时长并重新解耦前后台能量与亮屏功耗；
     * 并结合 [hwStatsMap] 与 [NetworkStatsHelper] 补足应用真实 CPU、网络流量、唤醒锁与 GPS 定位消耗。
     *
     * @param existingMap 已通过 dumpsys batterystats 解析得到的应用映射字典
     * @param pkgDrainMahMap 各应用由 dumpsys 解析得到的真实放电量（mAh）字典
     * @param dischargeMs 本次放电周期的实际放电时长毫秒数
     * @param voltage 电池电压（V）
     * @param cycleAvgTemp 放电周期内测得的电池平均温度（℃）
     * @param cycleMaxTemp 放电周期内测得的电池最高温度（℃）
     * @param unplugTime 最近一次断开充电或手动重置的时间戳（毫秒），默认为 0L
     * @param hwStatsMap 各应用 UID 硬件指标映射表
     * @return 融合校准后的应用耗电列表 [MutableList<AppPowerUsageItem>]
     */
    private fun mergeWithUsageStatsUserApps(
        existingMap: MutableMap<String, AppPowerUsageItem>,
        pkgDrainMahMap: Map<String, Float>,
        dischargeMs: Long,
        voltage: Float,
        cycleAvgTemp: Float,
        cycleMaxTemp: Float,
        unplugTime: Long = 0L,
        hwStatsMap: Map<Int, UidHardwareStats> = emptyMap(),
        enableBackgroundStats: Boolean = false
    ): MutableList<AppPowerUsageItem> {
        val pm = context.packageManager
        val endTime = System.currentTimeMillis()
        val startTime = if (unplugTime > 0L) unplugTime else (endTime - dischargeMs).coerceAtLeast(0L)

        val powerUsageManager = com.battery.analysis.manager.PowerUsageManager.getInstance(context)
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        val hasUsageStats = usm != null && powerUsageManager.hasUsageStatsPermission()
        val (preciseTimes, assistantDeductedFromLauncherMs) = if (hasUsageStats && usm != null) {
            powerUsageManager.queryPreciseForegroundTimesWithAssistantDeduction(usm, startTime, endTime)
        } else {
            powerUsageManager.queryRealtimeAssistantFallbackDurations(startTime, endTime)
        }
        val preciseFgsTimes = if (hasUsageStats && usm != null) {
            powerUsageManager.queryPreciseForegroundServiceTimes(usm, startTime, endTime)
        } else {
            emptyMap()
        }
        val hasExternalDisplaySession = com.battery.analysis.util.DisplaySessionDetector
            .getExternalDisplaySessions(context, startTime, endTime).isNotEmpty()

        // 下拉刷新时仅提取基础使用时间数据，网络流量按需在列表项点击时单应用查询，避免高频全量 IPC 查询
        val allUidsNetMap = emptyMap<Int, Long>()

        // 1. 对 dumpsys 原本提取的应用进行前台时长、后台活跃时长与硬件开销的精准补全
        val existingKeys = existingMap.keys.toList()
        for (pkg in existingKeys) {
            val old = existingMap[pkg] ?: continue
            val uid = try { pm.getApplicationInfo(pkg, 0).uid } catch (_: Exception) { -1 }
            val hw = hwStatsMap[uid]

            val isCarProj = com.battery.analysis.util.MultiDisplayUsageEngine.isCarProjectionPackage(pkg)
            val isLauncher = isHomeLauncher(pkg)
            val mergedFgsMs = maxOf(hw?.fgsMs ?: 0L, preciseFgsTimes[pkg] ?: 0L, old.fgsDurationMs).coerceAtMost(dischargeMs)

            // 结合多屏事件引擎与 dumpsys 实测 top/fg，杜绝主屏息屏残值无条件覆盖车联虚拟屏真实前台时长，
            // 同时对桌面启动器应用同步落实负一屏覆盖时段的精准扣减，杜绝负一屏与桌面重复双算
            val preciseFg = preciseTimes[pkg]
            val effectiveFg = com.battery.analysis.util.MultiDisplayUsageEngine.resolveEffectiveForegroundMs(
                dumpsysFgMs = old.foregroundTimeMs,
                preciseFgMs = preciseFg,
                hasExternalDisplaySession = hasExternalDisplaySession,
                dischargeMs = dischargeMs,
                isHomeLauncher = isLauncher,
                assistantDeductedFromLauncherMs = if (isLauncher) assistantDeductedFromLauncherMs else 0L
            )
            var effectiveBg = if (enableBackgroundStats || (isCarProj && mergedFgsMs > 0L)) {
                maxOf(old.backgroundTimeMs, if (isCarProj) mergedFgsMs else 0L)
            } else {
                0L
            }

            // 若未开启后台统计且前台时长为 0（如桌面时长已全额扣减归还给负一屏，或纯后台系统服务），
            // 只要非车联活跃投屏宿主且非具备有效能耗的已卸载应用，均从前台列表移除，杜绝残留 00s 的桌面或后台空壳条目
            if (!enableBackgroundStats &&
                effectiveFg <= 0L &&
                !(isCarProj && mergedFgsMs > 0L) &&
                !(old.isUninstalledApp() && old.hasEffectiveEnergy())
            ) {
                existingMap.remove(pkg)
                continue
            }

            val realCpuMs = hw?.getTotalCpuMs() ?: old.cpuTimeMs
            val includeBg = enableBackgroundStats || (isCarProj && mergedFgsMs > 0L)
            val baseBg = if (hw != null && includeBg) {
                val bgCpu = (hw.getTotalCpuMs() - effectiveFg).coerceAtLeast(0L)
                maxOf(bgCpu, hw.cpuBackgroundMs, if (isCarProj) mergedFgsMs else 0L) + hw.wakelockMs
            } else {
                effectiveBg
            }

            // 依据真实补全后的前后台时长，重新科学解耦前台消耗能量、后台消耗能量以及亮屏平均功耗
            val totalEnergy = old.directEnergyWh ?: ((pkgDrainMahMap[pkg] ?: 0f) * voltage / 1000f)
            val isGame = powerUsageManager.isGameApp(pkg)
            val (fgEnergyWh, bgEnergyWh, safeBgMs) = if (includeBg) {
                decoupleAppEnergyAndTimes(
                    totalEnergy = totalEnergy,
                    foregroundMs = effectiveFg,
                    backgroundMs = maxOf(effectiveBg, baseBg),
                    cpuMs = realCpuMs,
                    dischargeMs = dischargeMs,
                    isGame = isGame
                )
            } else {
                Triple(totalEnergy, 0f, 0L)
            }
            val maxAllowedBg = if (includeBg) (dischargeMs - effectiveFg).coerceAtLeast(0L) else 0L
            val effectiveFinalBg = if (includeBg) {
                val rawFinal = if (isCarProj) maxOf(safeBgMs, mergedFgsMs) else safeBgMs
                rawFinal.coerceIn(0L, maxAllowedBg)
            } else {
                0L
            }

            val fgHours = if (effectiveFg > 0L) effectiveFg / 3600000.0 else 0.0
            val bgHours = if (effectiveFinalBg > 0L) effectiveFinalBg / 3600000.0 else 0.0
            val fgWatts = if (fgHours > 0.0 && fgEnergyWh > 0f) (fgEnergyWh / fgHours).toFloat() else 0f
            val bgWatts = if (bgHours > 0.0 && bgEnergyWh > 0f) (bgEnergyWh / bgHours).toFloat() else 0f
            val avgWatts = if (fgWatts > 0f) fgWatts else bgWatts

            var netBytes = if (hw != null && hw.networkBytes > 0L) hw.networkBytes else old.networkBytes
            if (netBytes <= 0L && uid > 0) {
                netBytes = allUidsNetMap[uid] ?: 0L
            }

            existingMap[pkg] = old.copy(
                foregroundTimeMs = effectiveFg,
                backgroundTimeMs = effectiveFinalBg,
                foregroundEnergyWh = fgEnergyWh,
                backgroundEnergyWh = bgEnergyWh,
                avgPowerWatts = avgWatts,
                foregroundPowerWatts = fgWatts,
                backgroundPowerWatts = bgWatts,
                cpuTimeMs = realCpuMs,
                networkBytes = netBytes,
                wakelockTimeMs = hw?.wakelockMs ?: old.wakelockTimeMs,
                gpsTimeMs = hw?.gpsMs ?: old.gpsTimeMs,
                fgsDurationMs = mergedFgsMs
            )
        }

        // 2. 补充 dumpsys 遗漏但系统事件中确实在前台运行的用户应用
        // 严格遵循真实物理数据原则：严禁使用整机平均功耗对单应用进行伪造保底，
        // 应用能耗与平均功耗仅来源于其自身在底层硬件解析出的放电电量。
        for ((pkgName, fgTime) in preciseTimes) {
            val safeFgTime = fgTime.coerceAtMost(dischargeMs)
            if (safeFgTime > 0L && isUserInstalledApp(pkgName) && !existingMap.containsKey(pkgName)) {
                val appName = getAppName(pkgName, pm)
                val uid = try { pm.getApplicationInfo(pkgName, 0).uid } catch (_: Exception) { -1 }
                val hw = if (uid > 0) hwStatsMap[uid] else null

                var netBytes = hw?.networkBytes ?: 0L
                if (netBytes <= 0L && uid > 0) {
                    netBytes = allUidsNetMap[uid] ?: 0L
                }
                val realCpu = hw?.getTotalCpuMs() ?: 0L
                val realWake = hw?.wakelockMs ?: 0L
                val realGps = hw?.gpsMs ?: 0L
                val bgTime = if (hw != null && enableBackgroundStats) {
                    ((realCpu - safeFgTime).coerceAtLeast(0L) + realWake).coerceAtMost(dischargeMs)
                } else {
                    0L
                }

                val rawDrainMah = pkgDrainMahMap[pkgName] ?: 0f
                val fgEnergy = if (rawDrainMah > 0f) (rawDrainMah * voltage / 1000f) else 0f
                val fgHours = safeFgTime / 3600000.0
                val fgWatts = if (fgHours > 0.0 && fgEnergy > 0f) (fgEnergy / fgHours).toFloat() else 0f

                existingMap[pkgName] = AppPowerUsageItem(
                    packageName = pkgName,
                    appName = appName,
                    icon = null,
                    foregroundTimeMs = safeFgTime,
                    avgPowerWatts = fgWatts,
                    avgTemperature = cycleAvgTemp,
                    maxTemperature = cycleMaxTemp,
                    lastUsedTimeMs = endTime,
                    directEnergyWh = fgEnergy,
                    backgroundTimeMs = bgTime,
                    foregroundEnergyWh = fgEnergy,
                    backgroundEnergyWh = 0f,
                    cpuTimeMs = realCpu,
                    networkBytes = netBytes,
                    wakelockTimeMs = realWake,
                    gpsTimeMs = realGps,
                    foregroundPowerWatts = fgWatts,
                    backgroundPowerWatts = 0f,
                    fgsDurationMs = hw?.fgsMs ?: 0L
                )
            }
        }

        // 2.5 补充 dumpsys 遗漏但确实通过 FGS 全程承载投屏通道的车联宿主应用（如荣耀车联）
        for ((pkgName, fgsTime) in preciseFgsTimes) {
            if (existingMap.containsKey(pkgName)) continue
            if (fgsTime <= 0L || !com.battery.analysis.util.MultiDisplayUsageEngine.isCarProjectionPackage(pkgName)) continue
            val safeFgsMs = fgsTime.coerceAtMost(dischargeMs)
            if (safeFgsMs <= 0L) continue
            val appName = getAppName(pkgName, pm)
            val uid = try { pm.getApplicationInfo(pkgName, 0).uid } catch (_: Exception) { -1 }
            val hw = if (uid > 0) hwStatsMap[uid] else null
            val rawDrainMah = pkgDrainMahMap[pkgName] ?: 0f
            val totalEnergy = if (rawDrainMah > 0f) (rawDrainMah * voltage / 1000f) else 0f
            val bgHours = safeFgsMs / 3600000.0
            val bgWatts = if (bgHours > 0.0 && totalEnergy > 0f) (totalEnergy / bgHours).toFloat() else 0f

            existingMap[pkgName] = AppPowerUsageItem(
                packageName = pkgName,
                appName = appName,
                icon = null,
                foregroundTimeMs = 0L,
                avgPowerWatts = bgWatts,
                avgTemperature = cycleAvgTemp,
                maxTemperature = cycleMaxTemp,
                lastUsedTimeMs = endTime,
                directEnergyWh = totalEnergy,
                backgroundTimeMs = safeFgsMs,
                foregroundEnergyWh = 0f,
                backgroundEnergyWh = totalEnergy,
                cpuTimeMs = hw?.getTotalCpuMs() ?: 0L,
                networkBytes = hw?.networkBytes ?: 0L,
                wakelockTimeMs = hw?.wakelockMs ?: 0L,
                gpsTimeMs = hw?.gpsMs ?: 0L,
                foregroundPowerWatts = 0f,
                backgroundPowerWatts = bgWatts,
                fgsDurationMs = maxOf(safeFgsMs, hw?.fgsMs ?: 0L).coerceAtMost(dischargeMs)
            )
        }

        // 3. 若开启后台统计，补充 dumpsys Estimated power use 遗漏但确实有后台 CPU 工时的应用
        if (enableBackgroundStats && hwStatsMap.isNotEmpty()) {
            val uidPkg = loadUidPackageMap()
            for ((uid, hw) in hwStatsMap) {
                if (uid <= 0) continue
                val totalCpu = hw.getTotalCpuMs()
                val bgCpu = hw.cpuBackgroundMs
                val wakeMs = hw.wakelockMs
                val bgWorkMs = maxOf(totalCpu, bgCpu) + wakeMs
                if (bgWorkMs <= 0L) continue

                val pkgName = uidPkg[uid]
                    ?: (if (uid > 0) cachedUidPkgMap[uid] else null)
                    ?: (if (uid >= 100000) uidPkg[uid % 100000] ?: cachedUidPkgMap[uid % 100000] else null)
                    ?: (if (uid > 0) getPackagesForUidSafely(pm, uid) else null)
                if (pkgName.isNullOrBlank() || existingMap.containsKey(pkgName)) continue

                if (!isUserInstalledApp(pkgName)) continue

                val safeBgTime = bgWorkMs.coerceAtMost(dischargeMs)
                if (safeBgTime <= 0L) continue

                val appName = getAppName(pkgName, pm)
                val rawDrainMah = pkgDrainMahMap[pkgName] ?: 0f
                val totalEnergy = if (rawDrainMah > 0f) (rawDrainMah * voltage / 1000f) else 0f
                val bgHours = safeBgTime / 3600000.0
                val bgWatts = if (bgHours > 0.0 && totalEnergy > 0f) (totalEnergy / bgHours).toFloat() else 0f

                existingMap[pkgName] = AppPowerUsageItem(
                    packageName = pkgName,
                    appName = appName,
                    icon = null,
                    foregroundTimeMs = 0L,
                    avgPowerWatts = bgWatts,
                    avgTemperature = cycleAvgTemp,
                    maxTemperature = cycleMaxTemp,
                    lastUsedTimeMs = endTime,
                    directEnergyWh = totalEnergy,
                    backgroundTimeMs = safeBgTime,
                    foregroundEnergyWh = 0f,
                    backgroundEnergyWh = totalEnergy,
                    cpuTimeMs = totalCpu,
                    networkBytes = hw.networkBytes,
                    wakelockTimeMs = wakeMs,
                    gpsTimeMs = hw.gpsMs,
                    foregroundPowerWatts = 0f,
                    backgroundPowerWatts = bgWatts,
                    fgsDurationMs = hw.fgsMs
                )
            }
        }

        return if (enableBackgroundStats) {
            existingMap.values.toMutableList()
        } else {
            existingMap.values.filter {
                it.foregroundTimeMs > 0L ||
                        isAssistantScreenApp(it.packageName) ||
                        (com.battery.analysis.util.MultiDisplayUsageEngine.isCarProjectionPackage(it.packageName) && it.fgsDurationMs > 0L) ||
                        (it.isUninstalledApp() && it.hasEffectiveEnergy()) ||
                        ((it.directEnergyWh ?: 0f) > 0.001f)
            }.toMutableList()
        }
    }

    /**
     * 科学解耦应用的真实前台能量、后台能量与有效后台活跃时长。
     * 根据应用真实的前台工作时长与后台活跃工时（CPU 算力与持锁等），按物理实际占比科学分配 dumpsys 采集到的总放电能量，
     * 消除常驻后台核心应用（如 System UI、GKD 等）因偶发几毫秒前台记录而被误扣全天后台能耗、导致除法放大为数万瓦荒谬功耗的缺陷。
     *
     * @param totalEnergy 应用程序从系统底层采集到的总放电能量（单位：瓦时 Wh）
     * @param foregroundMs 应用程序前台活跃运行时长（单位：毫秒）
     * @param backgroundMs 应用程序后台运行活跃时长（单位：毫秒）
     * @param cpuMs 应用程序净 CPU 消耗时长（单位：毫秒）
     * @param dischargeMs 本次放电周期总时长（单位：毫秒）
     * @param isGame 是否为 3D 图形游戏应用
     * @return 包含解耦后的前台能量（Wh）、后台能量（Wh）与有效后台活跃时长（毫秒）的三元组 [Triple]
     */
    fun decoupleAppEnergyAndTimes(
        totalEnergy: Float,
        foregroundMs: Long,
        backgroundMs: Long,
        cpuMs: Long,
        dischargeMs: Long,
        isGame: Boolean = false
    ): Triple<Float, Float, Long> {
        return Companion.decoupleAppEnergyAndTimes(totalEnergy, foregroundMs, backgroundMs, cpuMs, dischargeMs, isGame)
    }

    /**
     * 从 Uid 详情中提取应用在前台的运行活跃耗时（top 或 fg）、后台运行耗时（bg）以及实际 CPU 算力耗时（cpu）。
     *
     * @param details 详情括号内的字符串（如 "cpu=2m15s top=1m10s bg=15m5s"）
     * @param totalDischargeMs 整机总放电时长（毫秒）
     * @param isHistoricalOutput dumpsys 是否包含超越当前周期的历史累积输出
     * @return 包含前台时长、后台时长与 CPU 耗时的三元组 [Triple<Long, Long, Long>]
     */
    private fun parseAppTimesFromDetails(
        details: String,
        totalDischargeMs: Long,
        isHistoricalOutput: Boolean = false
    ): Triple<Long, Long, Long> {
        var fgMs = 0L
        var bgMs = 0L
        var cpuMs = 0L

        // 1. 优先匹配前台运行耗时 top
        val topMatch = REGEX_TOP_TIME.matcher(details)
        if (topMatch.find()) {
            val tStr = topMatch.group(1)
            if (!tStr.isNullOrBlank()) {
                fgMs = parseDurationStringToMs(tStr)
            }
        }

        // 2. 次选匹配前台运行耗时 fg
        if (fgMs <= 0L) {
            val fgMatch = REGEX_FG_TIME.matcher(details)
            if (fgMatch.find()) {
                val fStr = fgMatch.group(1)
                if (!fStr.isNullOrBlank()) {
                    fgMs = parseDurationStringToMs(fStr)
                }
            }
        }

        // 3. 匹配后台运行耗时 bg
        val bgMatch = REGEX_BG_TIME.matcher(details)
        if (bgMatch.find()) {
            val bStr = bgMatch.group(1)
            if (!bStr.isNullOrBlank()) {
                bgMs = parseDurationStringToMs(bStr)
            }
        }

        // 4. 匹配 CPU 真实计算耗时 cpu
        val cpuMatch = REGEX_CPU_TIME.matcher(details)
        if (cpuMatch.find()) {
            val cStr = cpuMatch.group(1)
            if (!cStr.isNullOrBlank()) {
                cpuMs = parseDurationStringToMs(cStr)
            }
        }

        if (isHistoricalOutput) {
            if (fgMs > totalDischargeMs) fgMs = 0L
            if (bgMs > totalDischargeMs) bgMs = 0L
            if (cpuMs > totalDischargeMs * 8) cpuMs = 0L
        }

        val safeFg = fgMs.coerceAtMost(totalDischargeMs.coerceAtLeast(1000L))
        var safeBg = bgMs.coerceAtMost(totalDischargeMs.coerceAtLeast(1000L))
        val safeCpu = cpuMs.coerceAtLeast(0L)

        // 若底层 dumpsys 未明确输出 bg= 字段（Android 对常驻系统服务与后台广播通常仅以 cpu= 记录计算耗时），
        // 且前台耗时为 0（纯后台服务进程），则将其 CPU 计算耗时客观确认为其后台活跃运行时间；
        // 若既有前台时间又有 CPU 耗时且 cpuMs > safeFg，超出的计算耗时即为后台计算时间
        if (safeBg <= 0L) {
            if (safeFg <= 0L && safeCpu > 0L) {
                safeBg = safeCpu.coerceAtMost(totalDischargeMs.coerceAtLeast(1000L))
            } else if (safeCpu > safeFg) {
                safeBg = (safeCpu - safeFg).coerceAtMost(totalDischargeMs.coerceAtLeast(1000L))
            }
        }

        return Triple(safeFg, safeBg, safeCpu)
    }


    /**
     * 解析 dumpsys batterystats --checkin 原始输出，提取所有 UID 的硬件消耗细节（CPU、网络、唤醒锁、GPS、前台服务）。
     *
     * @param checkinText dumpsys batterystats --checkin 命令的原始文本输出
     * @return 按 UID 索引的硬件资源消耗映射表 [Map<Int, UidHardwareStats>]
     */
    fun parseHardwareStatsFromCheckin(checkinText: String): Map<Int, UidHardwareStats> {
        if (checkinText.isBlank()) return emptyMap()
        val resultMap = mutableMapOf<Int, UidHardwareStats>()

        checkinText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach

            val parts = trimmed.split(",")
            if (parts.size < 4) return@forEach

            val uid = parts[1].toIntOrNull() ?: return@forEach
            if (uid < 0) return@forEach

            val aggType = parts[2]
            // 只关切自上次拔电/充饱电以来的增量聚合段 ("l" 代表 since last charged, "u" 代表 unplugged)
            if (aggType != "l" && aggType != "u") return@forEach

            val tag = parts[3]
            val stats = resultMap.getOrPut(uid) { UidHardwareStats(uid) }

            when (tag) {
                "cpu" -> {
                    // 格式: vers,uid,l,cpu,userTime,systemTime,...
                    val user = parts.getOrNull(4)?.toLongOrNull() ?: 0L
                    val sys = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                    stats.cpuUserMs += user
                    stats.cpuSystemMs += sys
                }
                "nt" -> {
                    // 格式: vers,uid,l,nt,mobileRx,mobileTx,wifiRx,wifiTx,...
                    val mRx = parts.getOrNull(4)?.toLongOrNull() ?: 0L
                    val mTx = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                    val wRx = parts.getOrNull(6)?.toLongOrNull() ?: 0L
                    val wTx = parts.getOrNull(7)?.toLongOrNull() ?: 0L
                    stats.networkBytes += (mRx + mTx + wRx + wTx).coerceAtLeast(0L)
                }
                "wl" -> {
                    // 格式: vers,uid,l,wl,tag,fullTime,fullCount,partialTime,partialCount,...
                    var idx = 4
                    while (idx + 3 < parts.size) {
                        val partialTime = parts.getOrNull(idx + 3)?.toLongOrNull() ?: 0L
                        if (partialTime > 0L) {
                            stats.wakelockMs += partialTime
                        }
                        idx += 6
                    }
                }
                "g" -> {
                    // 格式: vers,uid,l,g,gpsTimeMs,gpsCount
                    val gpsTime = parts.getOrNull(4)?.toLongOrNull() ?: 0L
                    stats.gpsMs += gpsTime
                }
                "fgs" -> {
                    // 格式: vers,uid,l,fgs,fgsTimeMs,fgsCount
                    val fgsTime = parts.getOrNull(4)?.toLongOrNull() ?: 0L
                    stats.fgsMs += fgsTime
                }
                "pr" -> {
                    // 格式: vers,uid,l,pr,procName,userTime,systemTime,starts,numCrashes,numAnrs,fgTime
                    val user = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                    val sys = parts.getOrNull(6)?.toLongOrNull() ?: 0L
                    val fg = parts.getOrNull(10)?.toLongOrNull() ?: 0L
                    if (stats.cpuUserMs == 0L && stats.cpuSystemMs == 0L) {
                        stats.cpuUserMs += user
                        stats.cpuSystemMs += sys
                    }
                    if (fg > 0L) {
                        stats.cpuForegroundMs += fg
                    }
                }
            }
        }
        return resultMap
    }

    /**
     * 从常规文本格式的 dumpsys batterystats 输出中扫描提取各 UID 的硬件指标（作为 Checkin 缺失时的兜底补充）。
     *
     * @param rawText 常规 dumpsys batterystats 文本内容
     * @return 按 UID 索引的硬件资源消耗映射表 [Map<Int, UidHardwareStats>]
     */
    fun parseHardwareStatsFromPlainText(rawText: String): Map<Int, UidHardwareStats> {
        if (rawText.isBlank()) return emptyMap()
        val resultMap = mutableMapOf<Int, UidHardwareStats>()
        var currentUid = -1

        val uidHeaderRegex = Pattern.compile("^\\s{2,4}(?:Uid\\s+)?([\\w]+):\\s*$", Pattern.CASE_INSENSITIVE)
        val cpuLineRegex = Pattern.compile("CPU:\\s*(?:([\\d\\w\\s]+?)\\s*usr)?(?:\\s*\\+\\s*([\\d\\w\\s]+?)\\s*krn)?(?:\\s*;\\s*([\\d\\w\\s]+?)\\s*fg)?(?:\\s*;\\s*([\\d\\w\\s]+?)\\s*bg)?", Pattern.CASE_INSENSITIVE)
        val wakeLineRegex = Pattern.compile("(?:TOTAL wake|Wake lock [^:]+):\\s*([\\d\\w\\s]+?)\\s*partial", Pattern.CASE_INSENSITIVE)
        val gpsLineRegex = Pattern.compile("(?:GPS|Sensor GPS):\\s*([\\d\\w\\s]+?)(?:\\s+realtime|\\s*\\(|$)", Pattern.CASE_INSENSITIVE)
        val netLineRegex = Pattern.compile("(?:Mobile|Wi-Fi|WiFi) network:\\s*([\\d\\w\\s.]+?)\\s*received,\\s*([\\d\\w\\s.]+?)\\s*sent", Pattern.CASE_INSENSITIVE)

        rawText.lineSequence().forEach { line ->
            val uMatch = uidHeaderRegex.matcher(line)
            if (uMatch.find()) {
                val rawStr = uMatch.group(1) ?: ""
                currentUid = convertUidStringToNumeric(rawStr)
                return@forEach
            }

            if (currentUid <= 0) return@forEach
            val trimmed = line.trim()

            if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                currentUid = -1
                return@forEach
            }

            val stats = resultMap.getOrPut(currentUid) { UidHardwareStats(currentUid) }

            val cpuMatch = cpuLineRegex.matcher(trimmed)
            if (cpuMatch.find()) {
                val usr = cpuMatch.group(1)?.let { parseDurationStringToMs(it) } ?: 0L
                val krn = cpuMatch.group(2)?.let { parseDurationStringToMs(it) } ?: 0L
                val fg = cpuMatch.group(3)?.let { parseDurationStringToMs(it) } ?: 0L
                val bg = cpuMatch.group(4)?.let { parseDurationStringToMs(it) } ?: 0L
                if (usr > 0L || krn > 0L) {
                    stats.cpuUserMs = maxOf(stats.cpuUserMs, usr)
                    stats.cpuSystemMs = maxOf(stats.cpuSystemMs, krn)
                }
                if (fg > 0L) stats.cpuForegroundMs = maxOf(stats.cpuForegroundMs, fg)
                if (bg > 0L) stats.cpuBackgroundMs = maxOf(stats.cpuBackgroundMs, bg)
            }

            val wakeMatch = wakeLineRegex.matcher(trimmed)
            if (wakeMatch.find()) {
                val wakeMs = wakeMatch.group(1)?.let { parseDurationStringToMs(it) } ?: 0L
                if (wakeMs > 0L) {
                    stats.wakelockMs = maxOf(stats.wakelockMs, wakeMs)
                }
            }

            val gpsMatch = gpsLineRegex.matcher(trimmed)
            if (gpsMatch.find()) {
                val gpsMs = gpsMatch.group(1)?.let { parseDurationStringToMs(it) } ?: 0L
                if (gpsMs > 0L) {
                    stats.gpsMs = maxOf(stats.gpsMs, gpsMs)
                }
            }

            val netMatch = netLineRegex.matcher(trimmed)
            if (netMatch.find()) {
                val rxBytes = parseNetworkBytes(netMatch.group(1) ?: "")
                val txBytes = parseNetworkBytes(netMatch.group(2) ?: "")
                stats.networkBytes += (rxBytes + txBytes)
            }
        }
        return resultMap
    }

    /**
     * 解析网络流量文本为字节数（如 "12.50KB"、"1.20MB"、"345B"）。
     *
     * @param text 流量文本
     * @return 转换后的字节总数
     */
    private fun parseNetworkBytes(text: String): Long {
        val clean = text.trim()
        val numMatch = Pattern.compile("([\\d.]+)\\s*([a-zA-Z]+)?").matcher(clean)
        if (!numMatch.find()) return 0L
        val value = numMatch.group(1)?.toDoubleOrNull() ?: return 0L
        val unit = numMatch.group(2)?.uppercase() ?: "B"
        return when {
            unit.startsWith("G") -> (value * 1024 * 1024 * 1024).toLong()
            unit.startsWith("M") -> (value * 1024 * 1024).toLong()
            unit.startsWith("K") -> (value * 1024).toLong()
            else -> value.toLong()
        }
    }

    /**
     * 通过 Shizuku 反射执行底层 Shell 命令并获取输出结果。
     *
     * @param command 要执行的 Shell 命令字符串
     * @return 命令标准输出文本
     */
    /**
     * 通过 Shizuku 反射执行底层 Shell 命令并获取输出结果，内部复用已缓存的反射 Method 并完整读取输出流。
     *
     * @param command 要执行的 Shell 命令字符串
     * @return 命令标准输出文本
     */
    fun executeShizukuShellCommand(command: String): String {
        return try {
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return ""
            }
            val method = getNewProcessMethod() ?: return ""
            val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process ?: return ""
            try {
                val reader = BufferedReader(InputStreamReader(process.inputStream), 8192)
                val sb = StringBuilder()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    sb.append(line).append('\n')
                }
                reader.close()
                process.waitFor()
                sb.toString()
            } finally {
                process.safeDestroy()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            ""
        }
    }

    /**
     * 获取或缓存 Shizuku.newProcess 反射 Method 引用，消除反复 Class.forName 与 getDeclaredMethod 开销。
     *
     * @return 可调用的 [java.lang.reflect.Method] 实例，若反射失败则返回 null
     */
    private fun getNewProcessMethod(): java.lang.reflect.Method? {
        if (hasInitMethod) return newProcessMethod
        synchronized(ShizukuBatteryStatsParser::class.java) {
            if (hasInitMethod) return newProcessMethod
            newProcessMethod = try {
                val shizukuClass = Class.forName("rikka.shizuku.Shizuku")
                shizukuClass.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                ).apply { isAccessible = true }
            } catch (e: Exception) {
                null
            }
            hasInitMethod = true
            return newProcessMethod
        }
    }

    /**
     * 获取指定包名的应用可读名称。
     * 优先从轻量级应用名缓存中获取，避免在频繁解析时重复执行 PackageManager Binder IPC，不缓存任何图片对象以节省内存。
     *
     * @param pkgName 目标应用包名
     * @param pm 系统的 PackageManager 实例
     * @return 应用程序的可读展示名称 [String]
     */
    private fun getAppName(pkgName: String, pm: PackageManager): String {
        val cached = appNameCache[pkgName]
        if (cached != null) return cached

        // 0. 若为系统底层守护进程虚拟包名
        if (pkgName.startsWith("system:daemon_")) {
            val uidStr = pkgName.removePrefix("system:daemon_")
            val name = "系统服务 ($uidStr)"
            appNameCache[pkgName] = name
            return name
        }

        // 1. 若为已卸载汇总或 UID 虚拟已卸载包名
        if (pkgName == "uninstalled_app_summary") {
            val name = context.getString(com.battery.analysis.R.string.power_uninstalled_app)
            appNameCache[pkgName] = name
            return name
        }

        if (AppPowerUsageItem.isUninstalledPackage(pkgName)) {
            val uid = if (pkgName.startsWith(AppPowerUsageItem.PACKAGE_UNINSTALLED_PREFIX)) {
                pkgName.removePrefix(AppPowerUsageItem.PACKAGE_UNINSTALLED_PREFIX).toIntOrNull()
            } else if (pkgName.startsWith("uninstalled_uid_")) {
                pkgName.removePrefix("uninstalled_uid_").toIntOrNull()
            } else {
                null
            }
            val savedName = if (uid != null && uid > 0) {
                AppIconCacheManager.getSavedAppNameByUid(context, uid)
            } else {
                null
            }
            val name = if (!savedName.isNullOrBlank()) {
                context.getString(com.battery.analysis.R.string.power_uninstalled_app_with_pkg, savedName)
            } else if (uid != null && uid > 0) {
                context.getString(com.battery.analysis.R.string.power_uninstalled_app_with_uid, uid.toString())
            } else {
                context.getString(com.battery.analysis.R.string.power_uninstalled_app)
            }
            appNameCache[pkgName] = name
            return name
        }

        // 2. 真实包名优先尝试从 PackageManager 获取并自动持久化
        val name = try {
            val appInfo = pm.getApplicationInfo(pkgName, 0)
            val rawLabel = pm.getApplicationLabel(appInfo).toString()
            val label = com.battery.analysis.util.AssistantScreenHelper.resolveDisplayName(pkgName, rawLabel)
            AppIconCacheManager.saveAppName(context, pkgName, label)
            label
        } catch (_: Exception) {
            if (isAssistantScreenApp(pkgName)) {
                com.battery.analysis.util.AssistantScreenHelper.resolveDisplayName(pkgName, null)
            } else {
                // 3. 查本地持久化存储中的原应用名称，实现已卸载应用的原名毫秒级还原
                val savedName = AppIconCacheManager.getSavedAppName(context, pkgName)
                if (!savedName.isNullOrBlank()) {
                    context.getString(com.battery.analysis.R.string.power_uninstalled_app_with_pkg, savedName)
                } else if (pkgName.contains(".")) {
                    context.getString(com.battery.analysis.R.string.power_uninstalled_app_with_pkg, pkgName.substringAfterLast('.'))
                } else {
                    context.getString(com.battery.analysis.R.string.power_uninstalled_app)
                }
            }
        }
        appNameCache[pkgName] = name
        return name
    }

    /**
     * 通过 Shizuku 执行 Shell 命令。
     *
     * @param command 要执行的命令字符串
     * @return 执行输出文本
     */
    private fun executeShizukuCommand(command: String): String = executeShizukuShellCommand(command)

    /**
     * 查询指定包名及 UID 在系统底层 batterystats 中的实时硬件消耗详情（CPU、唤醒锁、GPS、常驻服务）。
     * 通过向 Shizuku 发送指定包名的 dumpsys 命令定向获取单应用的硬件开销，杜绝全量扫描的高额 IPC 与内存消耗。
     *
     * @param packageName 目标应用程序包名
     * @param uid 目标应用程序系统数值 UID
     * @return 解析得到的单应用硬件资源消耗实体 [UidHardwareStats]，查询失败返回 null
     */
    fun querySingleAppHardwareStats(packageName: String, uid: Int): UidHardwareStats? {
        if (packageName.isBlank() || uid <= 0) return null
        try {
            // 优先通过 checkin 定向查询单个包名，开销极小且字段明确
            val checkinOutput = executeShizukuCommand("dumpsys batterystats --checkin $packageName")
            if (checkinOutput.isNotBlank()) {
                val checkinMap = parseHardwareStatsFromCheckin(checkinOutput)
                val stats = checkinMap[uid]
                if (stats != null) {
                    return stats
                }
            }
            // 若 checkin 未提取到有效指标，回退查询常规文本并提取
            val cmdOutput = executeShizukuCommand("dumpsys batterystats $packageName")
            if (cmdOutput.isNotBlank()) {
                val hwMap = parseHardwareStatsFromPlainText(cmdOutput)
                return hwMap[uid]
            }
        } catch (_: Exception) {
            // 如实处理异常，返回 null
        }
        return null
    }

    /**
     * 通过 Shizuku 提权执行 dumpsys batterystats --reset 重置系统底层的放电统计账本。
     */
    fun resetBatteryStats() {
        rawBatterystatsCache = null
        rawBatterystatsCacheTime = 0L
        unresolvedUidSet.clear()
        executeShizukuShellCommand("dumpsys batterystats --reset")
    }

    /**
     * 安全地根据系统 UID 查询对应的应用程序包名，彻底杜绝跨用户查询时抛出 SecurityException 导致应用崩溃。
     * 当应用运行在 User 0 且无 INTERACT_ACROSS_USERS 等系统特权时，直接查询跨用户 UID（如 User 100 的分身应用或工作资料）
     * 会被系统 PackageManagerService 拒绝并抛出 SecurityException。
     * 本方法首先对系统 API 进行安全调用与全异常捕获；若目标 UID 属于跨用户多空间（uid >= 100000），
     * 则按 Android 多用户架构规范换算为主用户对应 appId 进行二次溯源查询。
     *
     * @param pm 系统的 [PackageManager] 实例
     * @param uid 目标应用系统的 UID
     * @return 解析成功的真实包名，若无法获取或未安装则返回 null
     */
    private fun getPackagesForUidSafely(pm: PackageManager, uid: Int): String? {
        if (uid <= 0) return null

        // 1. 优先尝试直接通过 PackageManager 查询目标 UID
        try {
            val pkgs = pm.getPackagesForUid(uid)
            val first = pkgs?.firstOrNull()
            if (!first.isNullOrBlank()) {
                return first
            }
        } catch (_: Throwable) {
            // 捕获跨用户访问抛出的 SecurityException 及各类 IPC 异常
        }

        // 2. 若目标 UID 属于跨用户多空间（User 100、工作资料、分身应用等，uid >= 100000），换算为主用户对应 appId 进行溯源查询
        if (uid >= 100000) {
            val appId = uid % 100000
            if (appId >= android.os.Process.FIRST_APPLICATION_UID) {
                val cached = cachedUidPkgMap[appId]
                    ?: AppIconCacheManager.getPackageNameByUid(context, appId)
                if (!cached.isNullOrBlank()) {
                    return cached
                }
                try {
                    val pkgs = pm.getPackagesForUid(appId)
                    val first = pkgs?.firstOrNull()
                    if (!first.isNullOrBlank()) {
                        return first
                    }
                } catch (_: Throwable) {
                }
            }
        }

        // 3. 尝试通过 getNameForUid 查询
        try {
            val name = pm.getNameForUid(uid)
            if (!name.isNullOrBlank()) {
                return if (name.contains(":")) name.substringAfter(":") else name
            }
        } catch (_: Throwable) {
        }

        // 4. 若为跨用户多空间，尝试通过主用户 appId 的 getNameForUid 查询
        if (uid >= 100000) {
            val appId = uid % 100000
            if (appId > 0) {
                try {
                    val name = pm.getNameForUid(appId)
                    if (!name.isNullOrBlank()) {
                        return if (name.contains(":")) name.substringAfter(":") else name
                    }
                } catch (_: Throwable) {
                }
            }
        }

        return null
    }

    /**
     * 当常规 PackageManager 查询失效时，通过内存缓存或跨用户换算查询特定 UID 对应的包名。
     *
     * @param uid 目标应用系统 UID
     * @return 解析出的包名，失败返回 null
     */
    private fun resolvePackageNameForUid(uid: Int): String? {
        if (uid <= 0) return null
        if (unresolvedUidSet.contains(uid)) return null
        val cached = cachedUidPkgMap[uid]
        if (!cached.isNullOrEmpty()) return cached
        if (uid >= 100000) {
            val appId = uid % 100000
            val appCached = cachedUidPkgMap[appId]
            if (!appCached.isNullOrEmpty()) {
                cachedUidPkgMap[uid] = appCached
                return appCached
            }
        }
        unresolvedUidSet.add(uid)
        return null
    }

    companion object {
        @Volatile
        private var newProcessMethod: java.lang.reflect.Method? = null

        @Volatile
        private var hasInitMethod = false

        /** 最近一次缓存的标准 dumpsys batterystats 文本 */
        @Volatile
        private var rawBatterystatsCache: String? = null

        /** 最近一次 dumpsys batterystats 缓存时间戳（毫秒） */
        @Volatile
        private var rawBatterystatsCacheTime: Long = 0L

        /** 未解析 UID 负缓存表（记录已确认为未知/已卸载的 UID，避免循环执行 Shell 查询） */
        private val unresolvedUidSet = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

        /** 全局 UID 到包名映射内存缓存，消除下拉刷新重复执行 pm list packages -U */
        private val cachedUidPkgMap = java.util.concurrent.ConcurrentHashMap<Int, String>()

        /** 全局应用名称轻量级内存缓存，消除高频 Binder IPC 开销，不持有任何图片 Drawable 引用 */
        private val appNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        /** 全局是否三方应用判定内存缓存，消除快速排序时的海量 Intent 查询 */
        private val userInstalledAppCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private val REGEX_CAP_DRAIN = Pattern.compile("Capacity:\\s*([\\d.]+).*?Computed drain:\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_COMPUTED_DRAIN_ALONE = Pattern.compile("Computed drain:\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_DRAIN_LINE = Pattern.compile("^\\s*Screen:\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_CELLULAR_DRAIN = Pattern.compile("(?:Cellular|Cellular standby|Mobile radio):\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_WIFI_DRAIN = Pattern.compile("(?:Wifi|Wi-Fi):\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_BLUETOOTH_DRAIN = Pattern.compile("Bluetooth:\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_TIME_ON_BATTERY = Pattern.compile("Time on battery:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_TIME_ON_BATTERY_REALTIME_UPTIME = Pattern.compile("Time on battery:\\s*([^\\n\\(,]+?)(?:\\s*\\([^)]+\\))?\\s*realtime,\\s*([^\\n\\(]+?)(?:\\s*\\([^)]+\\))?\\s*uptime", Pattern.CASE_INSENSITIVE)
        private val REGEX_DISCHARGE_TIME = Pattern.compile("Discharge:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_ON = Pattern.compile("Screen on:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_TIME = Pattern.compile("Time on battery screen off:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_REALTIME_UPTIME = Pattern.compile("Time on battery screen off:\\s*([^\\n\\(,]+?)(?:\\s*\\([^)]+\\))?\\s*realtime,\\s*([^\\n\\(]+?)(?:\\s*\\([^)]+\\))?\\s*uptime", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_REALTIME_UPTIME_MODERN = Pattern.compile("Screen off:\\s*([^\\n\\(,]+?)(?:\\s*\\([^)]+\\))?\\s*realtime,\\s*([^\\n\\(]+?)(?:\\s*\\([^)]+\\))?\\s*uptime", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_AWAKE_ALONE = Pattern.compile("Screen off was also awake:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_SLEEPING_ALONE = Pattern.compile("Screen off was also sleeping:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_SIMPLE = Pattern.compile("Screen off:\\s*([^\\n\\(]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_DISCHARGE_MAH = Pattern.compile("Screen off discharge:\\s*([\\d.]+)\\s*mAh", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_OFF_DISCHARGE_AMOUNT = Pattern.compile("Amount discharged while screen off:\\s*(\\d+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_IDLE_DRAIN = Pattern.compile("(?:Idle|Device standby):\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_UID_POWER = Pattern.compile("(?:Uid\\s+([\\w]+)|(?:Uid\\s+)?\\(?uninstalled\\)?)(?:\\s*\\(([^\\)]+)\\))?:\\s*([\\d.]+)(?:\\s*\\((.*?)\\))?", Pattern.CASE_INSENSITIVE)
        private val REGEX_TOP_TIME = Pattern.compile("(?:top|fg)[=:]\\s*([\\d\\w\\s]+?)(?=\\s+[a-zA-Z_-]+[=:]|\\)|$)", Pattern.CASE_INSENSITIVE)
        private val REGEX_FG_TIME = Pattern.compile("fg[=:]\\s*([\\d\\w\\s]+?)(?=\\s+[a-zA-Z_-]+[=:]|\\)|$)", Pattern.CASE_INSENSITIVE)
        private val REGEX_BG_TIME = Pattern.compile("(?:bg|fgs|service)[=:]\\s*([\\d\\w\\s]+?)(?=\\s+[a-zA-Z_-]+[=:]|\\)|$)", Pattern.CASE_INSENSITIVE)
        private val REGEX_CPU_TIME = Pattern.compile("cpu[=:]\\s*([\\d\\w\\s]+?)(?=\\s+[a-zA-Z_-]+[=:]|\\)|$)", Pattern.CASE_INSENSITIVE)
        private val REGEX_ANDROID_UID = Pattern.compile("^u(\\d+)_?a(\\d+)$", Pattern.CASE_INSENSITIVE)
        private val REGEX_RESET_TIME = Pattern.compile("RESET:TIME:\\s*(\\d{4})-(\\d{2})-(\\d{2})-(\\d{2})-(\\d{2})-(\\d{2})", Pattern.CASE_INSENSITIVE)
        private val REGEX_BATTERY_HISTORY_LINE = Pattern.compile("^(?:([+-]?[\\w\\d]+)\\s+)?\\(\\d+\\)\\s*(\\d{1,3})\\b", Pattern.CASE_INSENSITIVE)
        private val REGEX_HISTORY_TIME_DELTA = Pattern.compile("^\\s*([+-]?[\\w\\d]+)\\b", Pattern.CASE_INSENSITIVE)
        private val REGEX_HISTORY_LEVEL = Pattern.compile("\\(\\d+\\)\\s*(\\d{1,3})\\b", Pattern.CASE_INSENSITIVE)
        private val REGEX_HISTORY_TEMP = Pattern.compile("(?:^|\\s)[+-]?temp=(\\d+)", Pattern.CASE_INSENSITIVE)
        private val REGEX_DISCHARGE_STEP = Pattern.compile("#\\d+:\\s*\\+([\\w\\d]+)\\s+to\\s+(\\d{1,3})", Pattern.CASE_INSENSITIVE)
        private val REGEX_SCREEN_ON_TIMES = Pattern.compile("Screen on:\\s*[^\\n\\(]+?(?:\\s*\\([^)]+\\))?\\s*(\\d+)x", Pattern.CASE_INSENSITIVE)
        /**
         * 匹配 dumpsys batterystats 真实系统内核硬件唤醒原因及唤醒次数的正则表达式。
         * 兼容 "Wakeup reason 200:qpnp_rtc_alarm: 15m 30s (12 times) real" 以及 "Wakeup reason foo: 12 times" 等标准 Android 内核格式。
         */
        private val REGEX_WAKEUP_REASON_LINE = Pattern.compile(
            "(?m)^\\s*Wakeup reason\\b.*?(?:\\((\\d+)\\s*times\\)|:\\s*(\\d+)\\s*times)",
            Pattern.CASE_INSENSITIVE
        )

        /** 已废弃：按需求移除人为物理功耗上限，不再进行人工截断 */
        @Deprecated("已按用户要求移除人为物理功耗上限")
        const val MAX_STANDBY_POWER_WATTS = 3.0f

        /** 手机息屏待机状态下在缺少可靠实测样本时的默认初始先验功率（单位：W，DEFAULT_STANDBY_PRIOR） */
        const val DEFAULT_STANDBY_BASE_WATTS = 0.15f

        /**
         * dumpsys batterystats 原始文本中放电时序与能量消耗宏观概要的数据实体类。
         *
         * @property capacityMah 电池满电/设计容量（毫安时 mAh）
         * @property computedDrainMah 系统计算得到的总放电量（毫安时 mAh）
         * @property dischargeDurationMs 自断开充电以来的真实放电总时长（毫秒 ms）
         * @property screenOnDurationMs 自断开充电以来的真实亮屏时长（毫秒 ms）
         * @property screenOffDurationMs 自断开充电以来的真实息屏时长（毫秒 ms）
         * @property screenOffAwakeDurationMs 息屏期间处于唤醒状态的时长（毫秒 ms）
         * @property screenOffDeepSleepDurationMs 息屏期间处于深度睡眠状态的时长（毫秒 ms）
         * @property screenOffDrainMah 自断开充电以来的真实息屏放电量（毫安时 mAh）
         * @property screenOffAwakeDrainMah 息屏唤醒期间放电量（毫安时 mAh）
         * @property screenOffDeepSleepDrainMah 息屏深度睡眠期间放电量（毫安时 mAh）
         * @property idleDrainMah 纯待机/空闲底噪放电量（毫安时 mAh）
         * @property cellularDrainMah 蜂窝网络放电量（毫安时 mAh）
         * @property wifiDrainMah Wi-Fi 放电量（毫安时 mAh）
         * @property bluetoothDrainMah 蓝牙放电量（毫安时 mAh）
         * @property screenDrainMah 屏幕硬件放电量（毫安时 mAh）
         * @property totalWakeupCount 自断开充电以来的系统内核或唤醒锁总唤醒次数（若无法获取为 null）
         * @property screenOnCount 自断开充电以来的屏幕点亮次数（若无法获取为 null）
         */
        data class DischargeSummary(
            val capacityMah: Float,
            val computedDrainMah: Float,
            val dischargeDurationMs: Long,
            val screenOnDurationMs: Long,
            val screenOffDurationMs: Long,
            val screenOffAwakeDurationMs: Long,
            val screenOffDeepSleepDurationMs: Long,
            val screenOffDrainMah: Float,
            val screenOffAwakeDrainMah: Float,
            val screenOffDeepSleepDrainMah: Float,
            val idleDrainMah: Float,
            val cellularDrainMah: Float,
            val wifiDrainMah: Float,
            val bluetoothDrainMah: Float,
            val screenDrainMah: Float,
            val totalWakeupCount: Int? = null,
            val screenOnCount: Int? = null
        )

        /**
         * 从 dumpsys batterystats 原始文本中提取放电宏观时序与能量消耗概要信息（纯文本解析，不依赖 Android Context）。
         *
         * @param rawText dumpsys batterystats 原始文本
         * @param unplugTime 断开外部电源时间戳（毫秒 ms，默认 0L）
         * @return 宏观时序与能量消耗概要解析结果 [DischargeSummary]
         */
        fun parseDischargeSummaryFromText(
            rawText: String,
            unplugTime: Long = 0L
        ): DischargeSummary {
            var capacityMah = 4500f
            var computedDrainMah = 0f
            var screenDrainMah = 0f
            var cellularDrainMah = 0f
            var wifiDrainMah = 0f
            var bluetoothDrainMah = 0f
            var idleDrainMah = 0f
            var dischargeDurationMs = 0L
            var screenOnDurationMs = 0L

            // 1. 匹配整机容量与放电量
            val capMatcher = REGEX_CAP_DRAIN.matcher(rawText)
            if (capMatcher.find()) {
                capacityMah = capMatcher.group(1)?.toFloatOrNull() ?: capacityMah
                computedDrainMah = capMatcher.group(2)?.toFloatOrNull() ?: 0f
            } else {
                val compAloneMatcher = REGEX_COMPUTED_DRAIN_ALONE.matcher(rawText)
                if (compAloneMatcher.find()) {
                    computedDrainMah = compAloneMatcher.group(1)?.toFloatOrNull() ?: 0f
                }
            }

            // 2. 匹配自断电以来的总放电耗时
            // 2. 匹配自断电以来的总放电耗时与全局物理时钟（realtime / uptime）
            var totalRealtimeMs = 0L
            var totalUptimeMs = 0L
            val globalRealtimeUptimeMatcher = REGEX_TIME_ON_BATTERY_REALTIME_UPTIME.matcher(rawText)
            if (globalRealtimeUptimeMatcher.find()) {
                val rStr = globalRealtimeUptimeMatcher.group(1)?.trim() ?: ""
                val uStr = globalRealtimeUptimeMatcher.group(2)?.trim() ?: ""
                totalRealtimeMs = parseDurationStringToMs(rStr)
                totalUptimeMs = parseDurationStringToMs(uStr)
                if (totalRealtimeMs > 0L) {
                    dischargeDurationMs = totalRealtimeMs
                }
            }
            if (dischargeDurationMs <= 0L) {
                val timeMatcher = REGEX_TIME_ON_BATTERY.matcher(rawText)
                if (timeMatcher.find()) {
                    val timeStr = timeMatcher.group(1) ?: ""
                    dischargeDurationMs = parseDurationStringToMs(timeStr)
                }
            }
            if (dischargeDurationMs <= 0L) {
                val disMatcher = REGEX_DISCHARGE_TIME.matcher(rawText)
                if (disMatcher.find()) {
                    val timeStr = disMatcher.group(1) ?: ""
                    dischargeDurationMs = parseDurationStringToMs(timeStr)
                }
            }

            val now = System.currentTimeMillis()
            val elapsedSinceUnplug = if (unplugTime > 0L) (now - unplugTime).coerceAtLeast(1000L) else 0L
            if (unplugTime > 0L && dischargeDurationMs > elapsedSinceUnplug) {
                dischargeDurationMs = elapsedSinceUnplug
            }

            // 3. 匹配自断电以来的真实亮屏时长与真实息屏时长
            val screenMatcher = REGEX_SCREEN_ON.matcher(rawText)
            if (screenMatcher.find()) {
                val screenStr = screenMatcher.group(1) ?: ""
                screenOnDurationMs = parseDurationStringToMs(screenStr)
            }

            var screenOffDurationMs = 0L
            var screenOffAwakeDurationMs = 0L
            var screenOffDeepSleepDurationMs = 0L
            var screenOffDrainMah = 0f
            var screenOffAwakeDrainMah = 0f
            var screenOffDeepSleepDrainMah = 0f

            // 优先匹配标准与现代化息屏 realtime/uptime（如 "Time on battery screen off: ... realtime, ... uptime" 或 "Screen off: ... realtime, ... uptime"）
            val realtimeUptimeMatcher = REGEX_SCREEN_OFF_REALTIME_UPTIME.matcher(rawText)
            val modernRealtimeUptimeMatcher = if (!realtimeUptimeMatcher.find()) REGEX_SCREEN_OFF_REALTIME_UPTIME_MODERN.matcher(rawText) else null
            val hasMatchedOffRealtimeUptime = if (modernRealtimeUptimeMatcher != null) modernRealtimeUptimeMatcher.find() else true

            if (hasMatchedOffRealtimeUptime) {
                val activeMatcher = modernRealtimeUptimeMatcher ?: realtimeUptimeMatcher
                val realtimeStr = activeMatcher.group(1)?.trim() ?: ""
                val uptimeStr = activeMatcher.group(2)?.trim() ?: ""
                screenOffDurationMs = parseDurationStringToMs(realtimeStr)
                screenOffAwakeDurationMs = parseDurationStringToMs(uptimeStr)
                screenOffDeepSleepDurationMs = (screenOffDurationMs - screenOffAwakeDurationMs).coerceAtLeast(0L)
            } else {
                val screenOffMatcher = REGEX_SCREEN_OFF_TIME.matcher(rawText)
                if (screenOffMatcher.find()) {
                    val screenOffStr = screenOffMatcher.group(1) ?: ""
                    screenOffDurationMs = parseDurationStringToMs(screenOffStr)
                }
            }

            if (screenOffAwakeDurationMs <= 0L) {
                val awakeMatcher = REGEX_SCREEN_OFF_AWAKE_ALONE.matcher(rawText)
                if (awakeMatcher.find()) {
                    screenOffAwakeDurationMs = parseDurationStringToMs(awakeMatcher.group(1) ?: "")
                }
            }
            if (screenOffDeepSleepDurationMs <= 0L) {
                val sleepMatcher = REGEX_SCREEN_OFF_SLEEPING_ALONE.matcher(rawText)
                if (sleepMatcher.find()) {
                    screenOffDeepSleepDurationMs = parseDurationStringToMs(sleepMatcher.group(1) ?: "")
                }
            }
            if (screenOffDurationMs <= 0L) {
                val simpleOffMatcher = REGEX_SCREEN_OFF_SIMPLE.matcher(rawText)
                if (simpleOffMatcher.find()) {
                    val screenOffStr = simpleOffMatcher.group(1) ?: ""
                    screenOffDurationMs = parseDurationStringToMs(screenOffStr)
                }
            }
            if (screenOffDurationMs <= 0L && dischargeDurationMs > screenOnDurationMs) {
                screenOffDurationMs = (dischargeDurationMs - screenOnDurationMs).coerceAtLeast(0L)
            }

            // 若息屏独立唤醒/深睡字段均缺失，但全局提取到了有效断电 realtime 与 uptime：
            // 根据 Linux 内核调度第一性原理，系统挂起（Suspend / Deep Sleep）必然且仅能发生于息屏态（亮屏时 CPU 必然保持 running），
            // 故整机挂起时长 (totalRealtime - totalUptime) 即为物理息屏深度休眠时长
            if (screenOffDeepSleepDurationMs <= 0L && screenOffAwakeDurationMs <= 0L && totalRealtimeMs > 0L && totalUptimeMs > 0L) {
                val globalDeepSleep = (totalRealtimeMs - totalUptimeMs).coerceAtLeast(0L)
                screenOffDeepSleepDurationMs = if (screenOffDurationMs > 0L) globalDeepSleep.coerceAtMost(screenOffDurationMs) else globalDeepSleep
                screenOffAwakeDurationMs = (screenOffDurationMs - screenOffDeepSleepDurationMs).coerceAtLeast(0L)
            } else if (screenOffDurationMs > 0L && screenOffDeepSleepDurationMs <= 0L && screenOffAwakeDurationMs > 0L) {
                screenOffDeepSleepDurationMs = (screenOffDurationMs - screenOffAwakeDurationMs).coerceAtLeast(0L)
            } else if (screenOffDurationMs > 0L && screenOffAwakeDurationMs <= 0L && screenOffDeepSleepDurationMs > 0L) {
                screenOffAwakeDurationMs = (screenOffDurationMs - screenOffDeepSleepDurationMs).coerceAtLeast(0L)
            }

            // 匹配系统底层真实息屏放电量 (mAh)
            val offDrainMatcher = REGEX_SCREEN_OFF_DISCHARGE_MAH.matcher(rawText)
            if (offDrainMatcher.find()) {
                screenOffDrainMah = offDrainMatcher.group(1)?.toFloatOrNull() ?: 0f
            }

            val totalOffMs = if (screenOffDurationMs > 0L) {
                screenOffDurationMs
            } else {
                screenOffDeepSleepDurationMs + screenOffAwakeDurationMs
            }

            // 结合系统底层真实掉电百分比进行多源物理校准（Amount discharged while screen off: \d+）：
            val offAmountMatcher = REGEX_SCREEN_OFF_DISCHARGE_AMOUNT.matcher(rawText)
            if (offAmountMatcher.find()) {
                val offPercent = offAmountMatcher.group(1)?.toIntOrNull() ?: 0
                if (offPercent > 0 && capacityMah > 0f) {
                    val percentDrainMah = (offPercent / 100f) * capacityMah
                    val offHours = totalOffMs / 3600_000f
                    val impliedWatts = if (offHours > 0f) (percentDrainMah * 3.85f / 1000f) / offHours else 0f
                    // 物理合理性门禁：
                    // 1. 若息屏掉电 >= 2%，说明具备完整跨度的息屏放电，只要折算平均功耗处于真实待机/活跃区间（<= 2.5W）即可采纳；
                    // 2. 若息屏掉电为 1%，为防止熄屏初期（< 15分钟）前序亮屏阶段消耗步进导致量化虚高假象，要求息屏时长必须 >= 15分钟且功耗 <= 2.5W；
                    // 3. 杜绝熄屏瞬间（如 15 秒或数十秒）将离散步进除以微小时长导致待机功耗虚高爆表。
                    val isPlausibleDischarge = if (offPercent >= 2) {
                        impliedWatts in 0.015f..2.5f
                    } else {
                        offHours >= 0.25f && impliedWatts in 0.015f..2.5f
                    }
                    if (isPlausibleDischarge && percentDrainMah > screenOffDrainMah) {
                        screenOffDrainMah = percentDrainMah
                    }
                }
            }

            val idleMatcher = REGEX_IDLE_DRAIN.matcher(rawText)
            val rawIdleDrain = if (idleMatcher.find()) {
                idleMatcher.group(1)?.toFloatOrNull() ?: 0f
            } else {
                0f
            }
            if (rawIdleDrain > 0f) {
                idleDrainMah = rawIdleDrain
            }
            if (screenOffDrainMah <= 0f && rawIdleDrain > 0f) {
                screenOffDrainMah = rawIdleDrain
            }
            val rawCellMatcher = REGEX_CELLULAR_DRAIN.matcher(rawText)
            if (rawCellMatcher.find()) {
                cellularDrainMah = rawCellMatcher.group(1)?.toFloatOrNull() ?: 0f
            }
            val rawWifiMatcher = REGEX_WIFI_DRAIN.matcher(rawText)
            if (rawWifiMatcher.find()) {
                wifiDrainMah = rawWifiMatcher.group(1)?.toFloatOrNull() ?: 0f
            }
            val rawBtMatcher = REGEX_BLUETOOTH_DRAIN.matcher(rawText)
            if (rawBtMatcher.find()) {
                bluetoothDrainMah = rawBtMatcher.group(1)?.toFloatOrNull() ?: 0f
            }
            if (screenOffDrainMah > 0f && totalOffMs > 0L) {
                val deepSleepHours = screenOffDeepSleepDurationMs / 3600000f
                val impliedIdleWatts = if (deepSleepHours > 0f) (rawIdleDrain * 3.85f / 1000f) / deepSleepHours else 0f
                val isIdlePlausible = rawIdleDrain > 0f && (screenOffDeepSleepDurationMs < 60_000L || impliedIdleWatts >= 0.015f)

                if (isIdlePlausible) {
                    screenOffDeepSleepDrainMah = rawIdleDrain.coerceAtMost(screenOffDrainMah)
                    screenOffAwakeDrainMah = (screenOffDrainMah - screenOffDeepSleepDrainMah).coerceAtLeast(0f)
                } else if (screenOffDeepSleepDurationMs <= 0L && screenOffAwakeDurationMs > 0L) {
                    screenOffAwakeDrainMah = screenOffDrainMah
                    screenOffDeepSleepDrainMah = 0f
                } else if (screenOffAwakeDurationMs <= 0L && screenOffDeepSleepDurationMs > 0L) {
                    screenOffDeepSleepDrainMah = screenOffDrainMah
                    screenOffAwakeDrainMah = 0f
                } else {
                    screenOffDeepSleepDrainMah = 0f
                    screenOffAwakeDrainMah = 0f
                }
            } else if (rawIdleDrain > 0f) {
                screenOffDeepSleepDrainMah = rawIdleDrain
            }

            var screenOnCount: Int? = null
            val screenOnTimesMatcher = REGEX_SCREEN_ON_TIMES.matcher(rawText)
            if (screenOnTimesMatcher.find()) {
                screenOnCount = screenOnTimesMatcher.group(1)?.toIntOrNull()
            }

            var wakeupSum = 0
            var hasWakeup = false
            val wakeupReasonMatcher = REGEX_WAKEUP_REASON_LINE.matcher(rawText)
            while (wakeupReasonMatcher.find()) {
                val times = (wakeupReasonMatcher.group(1) ?: wakeupReasonMatcher.group(2))?.toIntOrNull() ?: 0
                if (times > 0) {
                    wakeupSum += times
                    hasWakeup = true
                }
            }
            // 忠实反映系统真实状态：仅在获取到系统真实的内核硬件中断唤醒原因时统计唤醒总次数；
            // 严禁使用全系统软件 Partial Wake Lock 申请次数进行冒充与脏数据兜底（全局准则：缺失时如实返回 null）。
            val totalWakeupCount: Int? = if (hasWakeup) wakeupSum else null

            return DischargeSummary(
                capacityMah = capacityMah,
                computedDrainMah = computedDrainMah,
                dischargeDurationMs = dischargeDurationMs,
                screenOnDurationMs = screenOnDurationMs,
                screenOffDurationMs = screenOffDurationMs,
                screenOffAwakeDurationMs = screenOffAwakeDurationMs,
                screenOffDeepSleepDurationMs = screenOffDeepSleepDurationMs,
                screenOffDrainMah = screenOffDrainMah,
                screenOffAwakeDrainMah = screenOffAwakeDrainMah,
                screenOffDeepSleepDrainMah = screenOffDeepSleepDrainMah,
                idleDrainMah = idleDrainMah,
                cellularDrainMah = cellularDrainMah,
                wifiDrainMah = wifiDrainMah,
                bluetoothDrainMah = bluetoothDrainMah,
                screenDrainMah = screenDrainMah,
                totalWakeupCount = totalWakeupCount,
                screenOnCount = screenOnCount
            )
        }

        /**
         * 科学解耦应用的真实前台能量、后台能量与有效后台活跃时长。
         * 根据应用真实的前台工作时长与后台活跃工时（CPU 算力与持锁等），按物理实际占比科学分配 dumpsys 采集到的总放电能量，
         * 消除常驻后台核心应用（如 System UI、GKD 等）因偶发几毫秒前台记录而被误扣全天后台能耗、导致除法放大为数万瓦荒谬功耗的缺陷。
         *
         * @param totalEnergy 应用程序从系统底层采集到的总放电能量（单位：瓦时 Wh）
         * @param foregroundMs 应用程序前台活跃运行时长（单位：毫秒）
         * @param backgroundMs 应用程序后台运行活跃时长（单位：毫秒）
         * @param cpuMs 应用程序净 CPU 消耗时长（单位：毫秒）
         * @param dischargeMs 本次放电周期总时长（单位：毫秒）
         * @param isGame 是否为 3D 图形游戏应用
         * @return 包含解耦后的前台能量（Wh）、后台能量（Wh）与有效后台活跃时长（毫秒）的三元组 [Triple]
         */
        @Suppress("UNUSED_PARAMETER")
        fun decoupleAppEnergyAndTimes(
            totalEnergy: Float,
            foregroundMs: Long,
            backgroundMs: Long,
            cpuMs: Long,
            dischargeMs: Long,
            isGame: Boolean = false
        ): Triple<Float, Float, Long> {
            val effectiveBg = if (backgroundMs > 0L) {
                backgroundMs.coerceAtMost(dischargeMs)
            } else if (cpuMs > foregroundMs) {
                (cpuMs - foregroundMs).coerceAtMost(dischargeMs)
            } else {
                0L
            }

            if (totalEnergy <= 0.0001f) {
                return Triple(0f, 0f, effectiveBg)
            }

            // 1. 纯后台应用：前台无运行时长，总能量如实归属于后台消耗
            if (foregroundMs <= 0L) {
                return Triple(0f, totalEnergy, effectiveBg)
            }

            // 2. 纯前台应用（无后台活跃工时）：能量全部归属于前台物理放电
            if (effectiveBg <= 0L) {
                return Triple(totalEnergy, 0f, 0L)
            }

            // 3. 既有前台也有后台的混合应用（如微信、系统服务、GKD等）：
            // 依据前台活跃时长与后台有效工时的客观真实比例科学解耦分配能量，杜绝将整天后台能耗全扣在毫秒级前台头上
            val totalWorkMs = (foregroundMs + effectiveBg).toDouble()
            val fgRatio = (foregroundMs.toDouble() / totalWorkMs).toFloat()
            val fgEnergyWh = (totalEnergy * fgRatio).coerceAtLeast(0f)
            val bgEnergyWh = (totalEnergy - fgEnergyWh).coerceAtLeast(0f)

            return Triple(fgEnergyWh, bgEnergyWh, effectiveBg)
        }

        /**
         * 将持续时间文本（如 "1d 2h 30m 45s"、"58m45s"、"19m 38s" 或 "500ms"）解析为毫秒数。
         * 使用严谨的正则 Token 匹配，杜绝毫秒 ms 的 'm' 被当做分钟误匹配。
         *
         * @param durationStr 时间文本字符串
         * @return 解析得到的毫秒数值
         */
        fun parseDurationStringToMs(durationStr: String): Long {
            var totalMs = 0L
            val clean = durationStr.trim()
            if (clean.isBlank()) return 0L

            // 优先匹配 ms，再匹配 d, h, m, s，防止 ms 的 'm' 被当做分钟误匹配
            val regex = Regex("(\\d+)\\s*(ms|d|h|m|s)", RegexOption.IGNORE_CASE)
            val matches = regex.findAll(clean)
            var matchedAny = false
            for (match in matches) {
                matchedAny = true
                val value = match.groupValues[1].toLongOrNull() ?: continue
                val unit = match.groupValues[2].lowercase()
                when (unit) {
                    "d" -> totalMs += value * 86400000L
                    "h" -> totalMs += value * 3600000L
                    "m" -> totalMs += value * 60000L
                    "s" -> totalMs += value * 1000L
                    "ms" -> totalMs += value
                }
            }

            if (!matchedAny) {
                val pureNumber = clean.toLongOrNull()
                if (pureNumber != null) {
                    totalMs = pureNumber
                }
            }

            return totalMs
        }

        /**
         * 从 dumpsys batterystats 的 Battery History 文本中解析最近一次真实断电（拔电）时刻与电量。
         * 遵循客观真实数据原则，若未探测到底层断电事件（-plugged）则如实返回 null，严禁利用步进最大值虚构保底。
         *
         * @param rawText dumpsys batterystats 原始文本
         * @param unplugTime 外部传入的断电时间戳基准（毫秒，默认 0L）
         * @return 包含拔电时间戳（毫秒）与拔电电量百分比的配对实体 [Pair]，若未探测到则字段对应为 null
         */
        fun extractDetectedUnplugFromHistory(rawText: String, unplugTime: Long = 0L): Pair<Long?, Int?> {
            var currentHistoryTs = if (unplugTime > 0L) unplugTime else 0L
            var detectedUnplugTs: Long? = null
            var detectedUnplugLevel: Int? = null
            var inBatteryHistorySection = false

            for (line in rawText.lineSequence()) {
                val trimmed = line.trim()
                val resetMatcher = REGEX_RESET_TIME.matcher(trimmed)
                if (resetMatcher.find()) {
                    try {
                        val cal = java.util.Calendar.getInstance()
                        cal.set(
                            resetMatcher.group(1)!!.toInt(),
                            resetMatcher.group(2)!!.toInt() - 1,
                            resetMatcher.group(3)!!.toInt(),
                            resetMatcher.group(4)!!.toInt(),
                            resetMatcher.group(5)!!.toInt(),
                            resetMatcher.group(6)!!.toInt()
                        )
                        currentHistoryTs = cal.timeInMillis
                    } catch (_: Exception) {}
                }

                if (trimmed.startsWith("Battery History", ignoreCase = true)) {
                    inBatteryHistorySection = true
                    continue
                }

                if (inBatteryHistorySection) {
                    if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                        if (trimmed.startsWith("Statistics since", ignoreCase = true) ||
                            trimmed.startsWith("Estimated power use", ignoreCase = true) ||
                            trimmed.startsWith("Per-app", ignoreCase = true)) {
                            inBatteryHistorySection = false
                        }
                    }
                    if (inBatteryHistorySection) {
                        var deltaMs = 0L
                        val hMatcher = REGEX_BATTERY_HISTORY_LINE.matcher(trimmed)
                        if (hMatcher.find()) {
                            val deltaStr = hMatcher.group(1) ?: ""
                            if (deltaStr.isNotEmpty() && deltaStr != "0") {
                                deltaMs = parseDurationStringToMs(deltaStr)
                            }
                            val level = hMatcher.group(2)?.toIntOrNull()
                            if (level != null && level in 1..100) {
                                currentHistoryTs += deltaMs
                                deltaMs = 0L
                                val isUnplug = trimmed.contains("-plugged", ignoreCase = true)
                                if (isUnplug) {
                                    detectedUnplugTs = currentHistoryTs
                                    detectedUnplugLevel = level
                                }
                            }
                        } else {
                            val deltaMatcher = REGEX_HISTORY_TIME_DELTA.matcher(trimmed)
                            if (deltaMatcher.find()) {
                                val deltaStr = deltaMatcher.group(1) ?: ""
                                if (deltaStr.isNotEmpty() && deltaStr != "0" && (deltaStr.startsWith("+") || deltaStr.startsWith("-") || deltaStr.contains("ms") || deltaStr.contains("s") || deltaStr.contains("m") || deltaStr.contains("h"))) {
                                    deltaMs = parseDurationStringToMs(deltaStr)
                                }
                            }
                            val levelMatcher = REGEX_HISTORY_LEVEL.matcher(trimmed)
                            if (levelMatcher.find()) {
                                val level = levelMatcher.group(1)?.toIntOrNull()
                                if (level != null && level in 1..100) {
                                    currentHistoryTs += deltaMs
                                    deltaMs = 0L
                                    val isUnplug = trimmed.contains("-plugged", ignoreCase = true)
                                    if (isUnplug) {
                                        detectedUnplugTs = currentHistoryTs
                                        detectedUnplugLevel = level
                                    }
                                }
                            }
                        }
                        if (deltaMs > 0L) {
                            currentHistoryTs += deltaMs
                        }
                    }
                }
            }

            return Pair(detectedUnplugTs, detectedUnplugLevel)
        }
    }
}
