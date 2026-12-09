package com.battery.analysis.manager

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.battery.analysis.db.HistoryDbHelper
import com.battery.analysis.db.PowerUsageDbHelper
import com.battery.analysis.model.AppPowerUsageItem
import com.battery.analysis.model.PowerDischargePoint
import com.battery.analysis.model.PowerUsageRecord
import com.battery.analysis.model.CurrentSource
import com.battery.analysis.model.CurrentPolarity
import com.battery.analysis.model.DischargeDataProvenance
import com.battery.analysis.provider.NormalApiProvider
import com.battery.analysis.provider.ShizukuBatteryStatsParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.battery.analysis.timeline.domain.AppTimelineEvent
import com.battery.analysis.timeline.domain.BatterySample
import com.battery.analysis.timeline.domain.ConfidenceLevel
import com.battery.analysis.timeline.domain.EnergyCalculator
import com.battery.analysis.timeline.domain.EnergySource
import com.battery.analysis.timeline.domain.ScreenEvent
import com.battery.analysis.timeline.presentation.BatteryTimelineState
import com.battery.analysis.timeline.presentation.TimelineMetric
import com.battery.analysis.util.AppIconCacheManager
import com.battery.analysis.util.BatteryEnergyCalculator
import com.battery.analysis.util.NetworkStatsHelper
import com.battery.analysis.util.SysfsBatterySampler
import android.os.PowerManager
import com.battery.analysis.service.KeepAliveAccessibilityService
import com.battery.analysis.util.ShizukuForegroundAppDetector
import rikka.shizuku.Shizuku
import java.io.File
import java.util.Calendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 耗电统计与应用使用场景业务管理器。
 * 负责调度 Shizuku 高精度模式与标准模式两种数据源，从系统底层提取各应用真实放电消耗、前台时长、
 * 计算实时平均功耗与理论续航，并生成放电过程走势轨迹点。
 */
class PowerUsageManager private constructor(private val context: Context) {

    /**
     * 应用前台活动与亮屏运行时间区间数据类。
     *
     * @property packageName 目标应用包名
     * @property startTs 前台活跃起始时间戳（毫秒）
     * @property endTs 前台活跃结束时间戳（毫秒）
     */
    internal data class AppActivityInterval(
        val packageName: String,
        val startTs: Long,
        val endTs: Long
    )

    /**
     * 屏幕点亮交互时间区间数据类。
     *
     * @property startTs 屏幕点亮起始时间戳（毫秒）
     * @property endTs 屏幕关闭熄灭时间戳（毫秒）
     */
    internal data class ScreenInteractiveInterval(
        val startTs: Long,
        val endTs: Long
    )

    companion object {
        const val MODE_SHIZUKU = 0
        const val MODE_NORMAL = 1

        private const val PREF_KEY_POWER_MODE = "pref_power_stats_mode"
        private const val PREF_KEY_POWER_CONFIGURED = "pref_power_mode_configured"
        const val PREF_KEY_LAST_UNPLUG_TIME = "pref_last_unplug_time"
        const val PREF_KEY_LAST_UNPLUG_LEVEL = "pref_last_unplug_level"
        const val PREF_KEY_LAST_UNPLUG_ENERGY = "pref_last_unplug_energy"
        const val PREF_KEY_LAST_UNPLUG_CHARGE_COUNTER = "pref_last_unplug_charge_counter"
        private const val PREF_KEY_UNPLUG_USAGE_SNAPSHOT = "pref_unplug_usage_snapshot"
        private const val PREF_KEY_UNPLUG_BG_SERVICE_SNAPSHOT = "pref_unplug_bg_service_snapshot"
        private const val PREF_KEY_REALTIME_SAMPLES_JSON = "pref_discharge_realtime_samples_json"

        /** 放电自学习有效数据掉电百分比门限持久化键（默认 15%） */
        const val PREF_KEY_DISCHARGE_SOC_THRESHOLD = "pref_discharge_effective_soc_threshold"
        const val DEFAULT_DISCHARGE_SOC_THRESHOLD = 15

        /** 放电自学习有效历史数据条数限制持久化键（默认最新 10 条） */
        const val PREF_KEY_DISCHARGE_SAMPLE_COUNT_LIMIT = "pref_discharge_effective_sample_count"
        const val DEFAULT_DISCHARGE_SAMPLE_COUNT_LIMIT = 10

        /** 连续时序微积分单微元最大有效跨度门限（单位：毫秒，默认 2 分钟，杜绝息屏 Deep Sleep 断层插值放大） */
        const val MAX_INTEGRATION_INTERVAL_MS = 120_000L

        /** 静态纯净待机底噪功率的合理上限物理门限（单位：瓦特 W，默认 0.25W，防止弱信号待机底噪被误弃，同时杜绝将关屏过渡尖峰与高负荷后台唤醒采样误当休眠底噪） */
        const val MAX_QUIESCENT_STANDBY_WATTS = 0.25f

        /**
         * 纯净深度休眠（Deep Sleep / Suspend）静态物理底噪天花板门限（单位：瓦特 W，默认 0.12W）。
         *
         * @deprecated 已废除死板的 0.12W 绝对上限。真实硬件（如双卡、5G SA、弱信号、平板/折叠屏）静态底噪
         * 完全可能处于 0.12W~0.25W。算法已全面升级为基于真实时序分布的自适应稳态基线识别。
         */
        @Deprecated(
            message = "已废除死板的 0.12W 绝对上限，算法已升级为基于样本真实分布的自适应稳态基线识别",
            level = DeprecationLevel.WARNING
        )
        const val MAX_PURE_DEEP_SLEEP_WATTS = 0.12f

        /** 息屏未结算时间窗待机功率补偿的合理性上限物理门限（单位：瓦特 W，默认 0.35W，超过此值判定基准账本异常回退默认待机功率） */
        const val MAX_STANDBY_COMPENSATION_WATTS = 0.35f

        /** 最小 Checkpoint 检查点写入间隔阈值（单位：毫秒，默认 30 秒，避免短时间内连续写盘与硬件能耗开销） */
        const val MIN_CHECKPOINT_INTERVAL_MS = 30_000L

        /** 自动触发放电 Checkpoint 检查点的电量下降百分比阈值（默认 5%） */
        const val CHECKPOINT_LEVEL_DROP_THRESHOLD = 5

        @Volatile
        private var instance: PowerUsageManager? = null

        /**
         * 获取 PowerUsageManager 单例实例。
         *
         * @param context 应用程序上下文
         * @return 单例实例 [PowerUsageManager]
         */
        fun getInstance(context: Context): PowerUsageManager {
            return instance ?: synchronized(this) {
                instance ?: PowerUsageManager(context.applicationContext).also { instance = it }
            }
        }

        /**
         * 线程安全的时间格式化器，采用 ThreadLocal 实现每线程单例，
         * 避免在高频调用方法（如 archiveDischargeSession）内部重复创建 SimpleDateFormat 对象，
         * 降低 GC 分配压力。SimpleDateFormat 非线程安全，ThreadLocal 保证每线程独占实例。
         */
        val dateFormatter: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        }

        /**
         * 基于硬件放电时序采样点（时间戳、瞬时电压、瞬时电流）的时间切片数值微积分模型。
         * 遵循物理能量守恒定律与微积分定义（硬件放电积分实现）：
         * E = ∫ P(t) dt = Σ [ ((P(i) + P(i+1)) / 2) * Δt ]
         * 采用梯形数值积分法，计算放电过程中的真实物理能耗与平均放电功率。
         *
         * @param points 时序采样点三元组列表（Triple(时间戳毫秒, 瞬时电压伏特 V, 瞬时放电电流毫安 mA)）
         * @return 计算得到的放电能量（单位：瓦时 Wh）与平均放电功率（单位：瓦特 W）的 [Pair]
         */
        fun calculatePhysicalIntegratedEnergyAndPower(
            points: List<Triple<Long, Float, Float>>
        ): Pair<Float, Float> {
            if (points.size < 2) {
                if (points.size == 1) {
                    val p = (points[0].second * (points[0].third / 1000f)).coerceAtLeast(0f)
                    return Pair(0f, p)
                }
                return Pair(0f, 0f)
            }

            var totalEnergyJoules = 0.0
            var totalDurationSeconds = 0.0

            for (i in 0 until points.size - 1) {
                val p1 = points[i]
                val p2 = points[i + 1]

                val dtMillis = p2.first - p1.first
                if (dtMillis <= 0L || dtMillis > MAX_INTEGRATION_INTERVAL_MS) continue

                val dtSeconds = dtMillis / 1000.0
                // 瞬时功率 P = U (V) * I (A)，电流为 mA 时需除以 1000
                val power1Watts = (p1.second * (p1.third / 1000f)).coerceAtLeast(0f)
                val power2Watts = (p2.second * (p2.third / 1000f)).coerceAtLeast(0f)

                // 梯形面积微元积分: dE = ((P1 + P2) / 2) * dt (焦耳 J)
                val avgSegmentPower = (power1Watts + power2Watts) / 2.0
                val segmentJoules = avgSegmentPower * dtSeconds

                totalEnergyJoules += segmentJoules
                totalDurationSeconds += dtSeconds
            }

            // 1 瓦时 (Wh) = 3600 焦耳 (J)
            val energyWh = (totalEnergyJoules / 3600.0).toFloat()
            val avgWatts = if (totalDurationSeconds > 0.0) {
                (totalEnergyJoules / totalDurationSeconds).toFloat()
            } else {
                0f
            }

            return Pair(energyWh, avgWatts)
        }

        /**
         * 加权功率样本数据类，用于按切片持续时长加权统计功率分位数。
         *
         * @property powerWatts 该时间切片内的平均放电功率（单位：瓦特 W）
         * @property durationMs 该时间切片的持续时长（单位：毫秒）
         */
        data class WeightedPowerSample(
            val powerWatts: Double,
            val durationMs: Long
        )

        /**
         * 息屏休眠长间隔断层样本数据类。
         *
         * @property energyWh 该长间隔端点梯形积分能量（单位：瓦时 Wh）
         * @property durationMs 该长间隔持续时长（单位：毫秒）
         */
        data class LongIntervalSample(
            val energyWh: Double,
            val durationMs: Long
        )

        /**
         * 放电时序微积分与工况功率统计结果数据类。
         * 工业标准设计：能量与各工况平均功耗完全由真实微积分与稳健基线外推闭环产生。
         *
         * @property totalDisplayEnergyWh 总消耗能量（单位：瓦时 Wh）
         * @property screenOnDisplayEnergyWh 亮屏消耗能量（单位：瓦时 Wh）
         * @property screenOffDisplayEnergyWh 息屏消耗能量（单位：瓦时 Wh）
         * @property averagePowerWatts 总平均放电功耗（单位：瓦特 W）
         * @property screenOnPowerWatts 亮屏平均放电功耗（单位：瓦特 W）
         * @property screenOffPowerWatts 息屏平均放电功耗（单位：瓦特 W）
         * @property totalDurationMs 总放电时长（单位：毫秒）
         * @property screenOnDurationMs 亮屏放电时长（单位：毫秒）
         * @property screenOffDurationMs 息屏放电时长（单位：毫秒）
         */
        data class DischargePowerStats(
            val totalDisplayEnergyWh: Float,
            val screenOnDisplayEnergyWh: Float,
            val screenOffDisplayEnergyWh: Float,
            val averagePowerWatts: Float,
            val screenOnPowerWatts: Float,
            val screenOffPowerWatts: Float,
            val totalDurationMs: Long,
            val screenOnDurationMs: Long,
            val screenOffDurationMs: Long
        )

        /**
         * 按真实物理采样点序列计算放电工况功耗与能量统计。
         *
         * 核心设计：
         * 1. 彻底废除人为主观百分比门限（如 80% 覆盖率），以真实的物理时钟步进为准；
         * 2. 亮屏能量采用梯形微积分累加；
         * 3. 息屏能量区分连续置信采样区间与系统 Deep Sleep 休眠长断层（> 30x 采样周期）。
         *    从短采样置信区间提取时长加权的稳健待机基线功率（P30~P50 分位数），对休眠长断层按自身覆盖率进行弱外推补偿，
         *    彻底解决系统待机休眠导致采样缺失、能量缩水为 0.006Wh 的致命缺陷；
         * 4. 亮屏、息屏与全局平均放电功耗严格由展示能量除以对应真实时长回推，保证能量与功耗 100% 物理闭环。
         *
         * @param samples 瞬时放电采样点序列
         * @param recordIntervalMs 底层采样轮询基础周期（默认 1000L 毫秒）
         * @return 计算得到的放电能量与功耗统计结果 [DischargePowerStats]，若采样点不足 2 个则返回 null
         */
        fun computeDischargePowerStats(
            samples: List<PowerDischargePoint>,
            recordIntervalMs: Long = 1000L
        ): DischargePowerStats? {
            if (samples.size < 2) return null

            val positiveDts = ArrayList<Long>(samples.size)
            for (i in 1 until samples.size) {
                val gap = samples[i].timestamp - samples[i - 1].timestamp
                if (gap > 0L) positiveDts.add(gap)
            }
            val medianIntervalMs = if (positiveDts.isNotEmpty()) {
                positiveDts.sort()
                positiveDts[positiveDts.size / 2]
            } else {
                recordIntervalMs
            }
            val screenOnConfidenceThresholdMs = maxOf(300_000L, medianIntervalMs * 4L)
            val confidenceThresholdMs = maxOf((recordIntervalMs * 30L).coerceAtLeast(30_000L), medianIntervalMs * 3L)
            var totalDurationMs = 0L
            var screenOnDurationMs = 0L
            var screenOnEnergyWh = 0.0
            var screenOnConfidentEnergyWh = 0.0

            var screenOffDurationMs = 0L
            var screenOffEnergyWh = 0.0
            var screenOffConfidentEnergyWh = 0.0
            var screenOffConfidentDurationMs = 0L
            val screenOffShortIntervalPowers = mutableListOf<WeightedPowerSample>()
            val screenOffLongIntervals = mutableListOf<LongIntervalSample>()

            var previous: PowerDischargePoint? = null
            for (current in samples) {
                val prev = previous
                previous = current
                if (prev == null) continue

                val dt = current.timestamp - prev.timestamp
                if (dt <= 0L) continue

                val avgWatts = ((prev.powerWatts + current.powerWatts) / 2.0).coerceAtLeast(0.0)
                val segmentEnergyWh = avgWatts * (dt.toDouble() / 3600000.0)
                totalDurationMs += dt

                val isPrevOn = prev.isScreenOn
                val isCurrOn = current.isScreenOn

                if (isPrevOn && isCurrOn) {
                    // 双亮屏切片：在 5 分钟合理连续门限内均视为真实连续亮屏（杜绝时间网格抽稀后的采样点被误判为大断层）
                    if (dt <= screenOnConfidenceThresholdMs) {
                        // 高置信连续亮屏切片
                        screenOnDurationMs += dt
                        screenOnEnergyWh += segmentEnergyWh
                        screenOnConfidentEnergyWh += segmentEnergyWh
                    } else {
                        // 亮屏长间隔大断层（> 5 分钟）：中间可能发生关屏深度休眠或后台服务暂停
                        val edgeOnMs = minOf(recordIntervalMs, dt / 2)
                        val edgeOnEnergyWh = (prev.powerWatts * (edgeOnMs / 3600000.0)) + (current.powerWatts * (edgeOnMs / 3600000.0))
                        screenOnDurationMs += (edgeOnMs * 2)
                        screenOnEnergyWh += edgeOnEnergyWh
                        val gapOffMs = dt - (edgeOnMs * 2)
                        if (gapOffMs > 0L) {
                            screenOffDurationMs += gapOffMs
                            screenOffLongIntervals.add(LongIntervalSample(0.0, gapOffMs))
                        }
                    }
                } else if (isPrevOn && !isCurrOn) {
                    // 亮屏转息屏（灭屏过渡切片）
                    val onMs = if (dt <= screenOnConfidenceThresholdMs) minOf(dt / 2, maxOf(recordIntervalMs, 1000L)) else minOf(recordIntervalMs, dt)
                    val onEnergy = prev.powerWatts * (onMs / 3600000.0)
                    screenOnDurationMs += onMs
                    screenOnEnergyWh += onEnergy
                    val offMs = dt - onMs
                    if (offMs > 0L) {
                        screenOffDurationMs += offMs
                        if (offMs <= confidenceThresholdMs) {
                            val offEnergy = current.powerWatts * (offMs / 3600000.0)
                            screenOffEnergyWh += offEnergy
                            screenOffConfidentEnergyWh += offEnergy
                            screenOffConfidentDurationMs += offMs
                            screenOffShortIntervalPowers.add(WeightedPowerSample(current.powerWatts.toDouble(), offMs))
                        } else {
                            // 灭屏长断层（进入深度睡眠）：仅记录断层时长供分位数待机功率外推，不将关屏瞬态高功率放大到整个休眠期
                            val edgeMs = minOf(recordIntervalMs, offMs)
                            val edgeEnergy = current.powerWatts * (edgeMs / 3600000.0)
                            screenOffEnergyWh += edgeEnergy
                            screenOffLongIntervals.add(LongIntervalSample(0.0, offMs))
                        }
                    }
                } else if (!isPrevOn && isCurrOn) {
                    // 息屏转亮屏（唤醒过渡切片）
                    val onMs = if (dt <= screenOnConfidenceThresholdMs) minOf(dt / 2, maxOf(recordIntervalMs, 1000L)) else minOf(recordIntervalMs, dt)
                    val onEnergy = current.powerWatts * (onMs / 3600000.0)
                    screenOnDurationMs += onMs
                    screenOnEnergyWh += onEnergy
                    val offMs = dt - onMs
                    if (offMs > 0L) {
                        screenOffDurationMs += offMs
                        if (offMs <= confidenceThresholdMs) {
                            val offEnergy = prev.powerWatts * (offMs / 3600000.0)
                            screenOffEnergyWh += offEnergy
                            screenOffConfidentEnergyWh += offEnergy
                            screenOffConfidentDurationMs += offMs
                            screenOffShortIntervalPowers.add(WeightedPowerSample(prev.powerWatts.toDouble(), offMs))
                        } else {
                            // 息屏长断层后亮屏：仅记录断层时长供分位数待机功率外推
                            val edgeMs = minOf(recordIntervalMs, offMs)
                            val edgeEnergy = prev.powerWatts * (edgeMs / 3600000.0)
                            screenOffEnergyWh += edgeEnergy
                            screenOffLongIntervals.add(LongIntervalSample(0.0, offMs))
                        }
                    }
                } else {
                    // 纯息屏切片
                    screenOffDurationMs += dt
                    if (dt <= confidenceThresholdMs) {
                        screenOffEnergyWh += segmentEnergyWh
                        screenOffConfidentEnergyWh += segmentEnergyWh
                        screenOffConfidentDurationMs += dt
                        val intervalWatts = if (dt > 0L) (segmentEnergyWh / (dt.toDouble() / 3600000.0)) else avgWatts
                        screenOffShortIntervalPowers.add(WeightedPowerSample(intervalWatts, dt))
                    } else {
                        // 纯息屏长断层（深度睡眠，CPU 挂起停止采样）：仅记录长断层供待机分位数功率外推，不加入短样本污染置信度
                        screenOffLongIntervals.add(LongIntervalSample(0.0, dt))
                    }
                }
            }

            if (totalDurationMs <= 0L) return null

            val screenOffDisplayEnergyWh = computeScreenOffDisplayEnergyWh(
                screenOffDurationMs = screenOffDurationMs,
                screenOffEnergyWh = screenOffEnergyWh,
                screenOffConfidentDurationMs = screenOffConfidentDurationMs,
                screenOffConfidentEnergyWh = screenOffConfidentEnergyWh,
                screenOffShortIntervalPowers = screenOffShortIntervalPowers,
                screenOffLongIntervals = screenOffLongIntervals,
                samples = samples,
                recordIntervalMs = recordIntervalMs
            )

            val screenOnDisplayEnergyWh = screenOnEnergyWh

            val totalDisplayEnergyWh = screenOnDisplayEnergyWh + screenOffDisplayEnergyWh

            val screenOnPowerWatts = if (screenOnDurationMs > 0L) {
                (screenOnDisplayEnergyWh / (screenOnDurationMs.toDouble() / 3600000.0)).toFloat()
            } else {
                0f
            }

            val screenOffPowerWatts = if (screenOffDurationMs > 0L) {
                (screenOffDisplayEnergyWh / (screenOffDurationMs.toDouble() / 3600000.0)).toFloat()
            } else {
                0f
            }

            val averagePowerWatts = if (totalDurationMs > 0L) {
                (totalDisplayEnergyWh / (totalDurationMs.toDouble() / 3600000.0)).toFloat()
            } else {
                0f
            }

            return DischargePowerStats(
                totalDisplayEnergyWh = totalDisplayEnergyWh.toFloat(),
                screenOnDisplayEnergyWh = screenOnDisplayEnergyWh.toFloat(),
                screenOffDisplayEnergyWh = screenOffDisplayEnergyWh.toFloat(),
                averagePowerWatts = averagePowerWatts,
                screenOnPowerWatts = screenOnPowerWatts,
                screenOffPowerWatts = screenOffPowerWatts,
                totalDurationMs = totalDurationMs,
                screenOnDurationMs = screenOnDurationMs,
                screenOffDurationMs = screenOffDurationMs
            )
        }

        /**
         * 计算息屏展示能量。
         * 采用时间窗口聚合、窗口级 P10 分位数与多窗口支持度校验，彻底杜绝单点偶然噪点支配基线。
         *
         * @param screenOffDurationMs 总息屏时长（毫秒）
         * @param screenOffEnergyWh 原始息屏梯形积分总能量（瓦时）
         * @param screenOffConfidentDurationMs 落在置信阈值内的息屏时长（毫秒）
         * @param screenOffConfidentEnergyWh 落在置信阈值内的息屏积分能量（瓦时）
         * @param screenOffShortIntervalPowers 置信区间加权功率样本列表
         * @param screenOffLongIntervals 休眠长间隔断层列表
         * @param samples 原始放电瞬态采样点列表（默认 emptyList）
         * @param recordIntervalMs 底层采样轮询基础周期（毫秒，默认 1000ms）
         * @return 最终用于展示的真实息屏能量（瓦时 Wh）
         */
        private fun computeScreenOffDisplayEnergyWh(
            screenOffDurationMs: Long,
            screenOffEnergyWh: Double,
            screenOffConfidentDurationMs: Long,
            screenOffConfidentEnergyWh: Double,
            screenOffShortIntervalPowers: List<WeightedPowerSample>,
            screenOffLongIntervals: List<LongIntervalSample>,
            samples: List<PowerDischargePoint> = emptyList(),
            recordIntervalMs: Long = 1000L
        ): Double {
            if (screenOffDurationMs <= 0L) return 0.0
            if (screenOffConfidentDurationMs <= 0L && screenOffLongIntervals.isEmpty()) return screenOffEnergyWh
            if (screenOffLongIntervals.isEmpty()) return screenOffConfidentEnergyWh

            val confidentCoverage = if (screenOffDurationMs > 0L) {
                (screenOffConfidentDurationMs.toDouble() / screenOffDurationMs.toDouble()).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val durationScore = (screenOffConfidentDurationMs.toDouble() / 7_200_000.0).coerceIn(0.0, 1.0)
            val sampleScore = (screenOffShortIntervalPowers.size.toDouble() / 1_000.0).coerceIn(0.0, 1.0)
            val confidenceScore = kotlin.math.sqrt(durationScore * sampleScore) * kotlin.math.sqrt(confidentCoverage)

            val validPowers = screenOffShortIntervalPowers.map { it.powerWatts }.filter { it > 0.0 }
            val minPower = validPowers.minOrNull()

            // 优先通过 StandbyBaselineEstimator 进行时间窗口聚合、稳健 P13-P18 分位数计算与多窗口支持度验证，
            // 彻底杜绝单次偶然极小值（如 I2C 总线抖动 0.01W）直接支配整夜长断层，并消除高频唤醒选择偏差
            val stableQuiescentSamplesForGap = filterStableQuiescentSamples(samples)
            val baselineEstimate = if (stableQuiescentSamplesForGap.isNotEmpty()) {
                com.battery.analysis.domain.estimator.StandbyBaselineEstimator.estimate(
                    samples = stableQuiescentSamplesForGap,
                    recordIntervalMs = recordIntervalMs
                )
            } else {
                null
            }

            var baselinePowerWatts = if (baselineEstimate != null &&
                baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.LOW &&
                baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.UNAVAILABLE
            ) {
                baselineEstimate.baselinePowerWatts
            } else {
                val baselinePercentile = 0.05 + (0.10 - 0.05) * confidenceScore
                var fallbackWatts = computeWeightedPercentilePower(screenOffShortIntervalPowers, baselinePercentile)
                    ?: (minPower ?: ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS.toDouble())

                if (minPower != null && minPower <= 0.20) {
                    if (fallbackWatts > 0.20 || minPower < fallbackWatts) {
                        fallbackWatts = minPower
                    }
                } else if (fallbackWatts > 0.20) {
                    fallbackWatts = ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS.toDouble()
                }
                fallbackWatts
            }

            var extrapolatedLongGapEnergyWh = 0.0
            for (interval in screenOffLongIntervals) {
                extrapolatedLongGapEnergyWh += baselinePowerWatts * (interval.durationMs.toDouble() / 3600000.0)
            }

            // 物理真实性门禁：熄屏工况下屏幕背光已熄灭，整机放电主要由低频 CPU 与基带维系，
            // 软件采样瞬态易受 CPU 瞬间提频与观察者效应脉冲污染（偶发 1.5W~3.0W 尖峰）。
            // 若原始梯形微积分折算的短区间平均功率超过熄屏唤醒物理常理（> 1.0W），
            // 采用真实短样本加权中位数功率（P50）滤除离群瞬态尖峰，杜绝将瞬态高功耗向整个唤醒时长放大。
            val shortHours = screenOffConfidentDurationMs.toDouble() / 3600000.0
            val rawShortWatts = if (shortHours > 0.0) screenOffConfidentEnergyWh / shortHours else 0.0
            val effectiveConfidentEnergyWh = if (shortHours > 0.0 && rawShortWatts > 1.0) {
                val medianAwakeWatts = computeWeightedPercentilePower(screenOffShortIntervalPowers, 0.50)
                if (medianAwakeWatts != null && medianAwakeWatts > 0.0) {
                    minOf(screenOffConfidentEnergyWh, medianAwakeWatts * shortHours)
                } else {
                    screenOffConfidentEnergyWh
                }
            } else {
                screenOffConfidentEnergyWh
            }

            return effectiveConfidentEnergyWh + extrapolatedLongGapEnergyWh
        }

        /**
         * 按样本区间时长加权计算功率分位数
         *
         * @param samples 加权功率样本列表
         * @param percentile 目标分位比例（0.0 ~ 1.0）
         * @return 加权分位数对应的功率（瓦特 W），若无有效样本则返回 null
         */
        private fun computeWeightedPercentilePower(
            samples: List<WeightedPowerSample>,
            percentile: Double
        ): Double? {
            if (samples.isEmpty()) return null
            val sorted = samples.sortedBy { it.powerWatts }
            val totalWeight = sorted.sumOf { it.durationMs.toDouble() }
            if (totalWeight <= 0.0) return null

            val targetWeight = totalWeight * percentile.coerceIn(0.0, 1.0)
            var accumulatedWeight = 0.0
            for (sample in sorted) {
                accumulatedWeight += sample.durationMs.toDouble()
                if (accumulatedWeight >= targetWeight) {
                    return sample.powerWatts
                }
            }
            return sorted.last().powerWatts
        }

        /**
         * 硬件微积分与芯片库仑计双重物理锚定计算结果数据类。
         *
         * @property onEnergyWh 对齐后的亮屏实耗能量（瓦时 Wh）
         * @property offEnergyWh 对齐后的息屏实耗能量（瓦时 Wh，含深度休眠硬件漏电补偿）
         * @property totalEnergyWh 严格物理守恒的整机放电总能量（瓦时 Wh，等于 onEnergyWh + offEnergyWh）
         * @property screenOnWatts 亮屏平均功耗（瓦特 W）
         * @property screenOffWatts 息屏平均功耗（瓦特 W）
         * @property avgWatts 全局平均功耗（瓦特 W）
         * @property realDischargedMah 折算后的真实物理放电电量（毫安时 mAh）
         */
        data class DualAnchorPowerStats(
            val onEnergyWh: Float,
            val offEnergyWh: Float,
            val totalEnergyWh: Float,
            val screenOnWatts: Float,
            val screenOffWatts: Float,
            val avgWatts: Float,
            val realDischargedMah: Float
        )

        /**
         * 基于硬件微积分与底层芯片库仑计/掉电百分比双重物理锚定，计算整机放电能量与各工况平均功耗。
         *
         * 针对 Android 系统在息屏状态下进入 Deep Sleep（深度休眠）导致 CPU 暂停、软件无采样点的问题，
         * 保持亮屏高频微积分真值绝对置信度的同时，将硬件层持续统计的物理放电能量（库仑计或掉电容量）
         * 与软件积分差值作为深度休眠漏电精准补偿至息屏能耗中，实现 $E = P \times T$ 100% 物理闭环守恒。
         *
         * @param intOnEnergyWh 软件高频微积分亮屏能量（瓦时 Wh）
         * @param intOffEnergyWh 软件微积分息屏能量（瓦时 Wh）
         * @param intTotalEnergyWh 软件微积分整机总能量（瓦时 Wh）
         * @param intOnPowerWatts 软件微积分亮屏基础功耗（瓦特 W）
         * @param intOffPowerWatts 软件微积分息屏基础功耗（瓦特 W）
         * @param intTotalPowerWatts 软件微积分整机基础平均功耗（瓦特 W）
         * @param physicalTotalEnergyWh 硬件芯片库仑计或电量百分比折算的总物理能量（瓦时 Wh）
         * @param screenOnHours 亮屏总时长（小时 h）
         * @param screenOffHours 息屏总时长（小时 h）
         * @param dischargeHours 放电总时长（小时 h）
         * @param screenOffMs 息屏总时长（毫秒 ms）
         * @param nominalVoltageVolts 标称工作电压（伏特 V）
         * @param minScreenOffEnergyWh 当前放电周期已确认的历史息屏能量下限（瓦时 Wh，用于单调性保护，默认 0f）
         * @return 包含对齐后的亮屏能量、息屏能量、总能量、亮屏功耗、息屏功耗、全局平均功耗与实际放电毫安时的结果对象 [DualAnchorPowerStats]
         */
        fun calculateDualAnchorEnergyAndPower(
            intOnEnergyWh: Float,
            intOffEnergyWh: Float,
            intTotalEnergyWh: Float,
            intOnPowerWatts: Float,
            intOffPowerWatts: Float,
            intTotalPowerWatts: Float,
            physicalTotalEnergyWh: Float,
            screenOnHours: Float,
            screenOffHours: Float,
            dischargeHours: Float,
            screenOffMs: Long,
            nominalVoltageVolts: Float,
            minScreenOffEnergyWh: Float = 0f
        ): DualAnchorPowerStats {
            var onEnergyWh = intOnEnergyWh
            val offEnergyWh: Float
            val realTotalEnergyWh: Float

            if (screenOffHours <= 0f || screenOffMs < 1000L) {
                // 全亮屏工况：息屏能耗与功耗严格为 0，亮屏能耗对齐整机总能耗
                offEnergyWh = 0f
                realTotalEnergyWh = if (physicalTotalEnergyWh > onEnergyWh) {
                    physicalTotalEnergyWh
                } else {
                    if (intTotalEnergyWh > 0f) intTotalEnergyWh else onEnergyWh
                }
                onEnergyWh = realTotalEnergyWh
            } else if (screenOnHours <= 0f) {
                // 全息屏工况：亮屏能耗严格为 0，息屏能耗对齐整机总能耗
                onEnergyWh = 0f
                offEnergyWh = if (physicalTotalEnergyWh > 0f) {
                    maxOf(physicalTotalEnergyWh, intOffEnergyWh, minScreenOffEnergyWh)
                } else {
                    val candidate = if (intTotalEnergyWh > 0f) intTotalEnergyWh else intOffEnergyWh
                    maxOf(candidate, minScreenOffEnergyWh)
                }
                realTotalEnergyWh = offEnergyWh
            } else {
                // 亮息混合工况：
                // 1. 基础息屏能量基线：依据物理学第一性原理 E = P * T，有效平均功耗与有效时长必对应真实的能量消耗
                val measuredOffWatts = if (screenOffHours > 0f && intOffEnergyWh > 0f) {
                    intOffEnergyWh / screenOffHours
                } else if (intOffPowerWatts > 0f) {
                    intOffPowerWatts
                } else {
                    0f
                }
                var baseOffEnergyWh = if (intOffEnergyWh > 0f) {
                    intOffEnergyWh
                } else if (measuredOffWatts > 0f && screenOffHours > 0f) {
                    measuredOffWatts * screenOffHours
                } else {
                    0f
                }
                // 历史单调性保护：若历史已固化过更高的息屏能耗且当前仍处于同一周期，息屏基础能耗不倒退
                if (minScreenOffEnergyWh > 0f && baseOffEnergyWh < minScreenOffEnergyWh) {
                    baseOffEnergyWh = minScreenOffEnergyWh
                }

                // 2. 纯微积分客观自然闭环（彻底废除库仑计硬上限倒灌与残差注入）：
                // 亮屏期间 CPU 活跃且高频（1Hz）连续采样，瞬时电压电流微积分具备最高物理真值置信度；
                // 息屏期间实测能耗坚守采样与硬件测量真值，绝不从整机掉电量中强行抽取残差灌水；
                // 全局整机总能量始终等于亮屏实测能量与息屏实测能量之和（E_total = E_on + E_off），100% 物理自然闭环。
                offEnergyWh = baseOffEnergyWh
                onEnergyWh = intOnEnergyWh
                realTotalEnergyWh = onEnergyWh + offEnergyWh
            }

            val screenOnWatts = if (screenOnHours > 0f && onEnergyWh > 0f) {
                onEnergyWh / screenOnHours
            } else if (intOnPowerWatts > 0f) {
                intOnPowerWatts
            } else {
                0f
            }

            val screenOffWatts = if (screenOffHours > 0f && offEnergyWh > 0f) {
                offEnergyWh / screenOffHours
            } else if (intOffPowerWatts > 0f) {
                intOffPowerWatts
            } else {
                0f
            }

            val avgWatts = if (dischargeHours > 0f && realTotalEnergyWh > 0f) {
                realTotalEnergyWh / dischargeHours
            } else if (intTotalPowerWatts > 0f) {
                intTotalPowerWatts
            } else {
                0f
            }

            val realDischargedMah = if (nominalVoltageVolts > 0f) {
                (realTotalEnergyWh * 1000f) / nominalVoltageVolts
            } else {
                0f
            }

            return DualAnchorPowerStats(
                onEnergyWh = onEnergyWh,
                offEnergyWh = offEnergyWh,
                totalEnergyWh = realTotalEnergyWh,
                screenOnWatts = screenOnWatts,
                screenOffWatts = screenOffWatts,
                avgWatts = avgWatts,
                realDischargedMah = realDischargedMah
            )
        }

        /**
         * 息屏物理能量综合评估与未结算时序增量融合结果数据类。
         *
         * @property offEnergyWh 最终结算出的息屏物理总能量（瓦时 Wh）
         * @property offPowerWatts 最终结算出的息屏平均物理功耗（瓦特 W）
         * @property isDeltaCompensated 是否针对系统底层账本未覆盖的新增待机时间窗执行了增量物理时序补偿
         */
        data class ScreenOffIntegratedResult(
            val offEnergyWh: Float,
            val offPowerWatts: Float,
            val isDeltaCompensated: Boolean
        )

        /**
         * 基于物理第一性原理与能量守恒微积分模型，多源融合系统底层基准账本、本地 1Hz 瞬时放电微积分与未结算时间窗增量，
         * 精确评估息屏能量与平均放电功耗。
         *
         * 核心设计：
         * 1. 息屏时长无实质增加（当前处于亮屏使用阶段）：严格锁定已确认的历史息屏真值，彻底隔离亮屏高频采样的任何干扰；
         * 2. 当系统 dumpsys 尚未记录到息屏能耗（baselineEnergyWh <= 0f，如刚拔电数分钟、短时间息屏）：
         *    优先采信本地 1Hz 瞬时采样真实微积分（accOffEnergyWh / sampleIntegratedOffEnergyWh）或硬件库仑计快照差分，
         *    若无采样则由实测静态待机底噪按真实物理时间积分，彻底杜绝短息屏显示为 0.000Wh 的物理矛盾；
         * 3. 当系统底层 dumpsys 具备已确认基准账本（baselineEnergyWh > 0f）：
         *    以 dumpsys 为基准底座，识别未结算新增息屏时间窗（pendingDeltaMs > 10s），
         *    优先采信硬件库仑计或实测静态待机底噪的时钟微积分增量，解决息屏数分钟刷新数值停滞卡死的问题；
         * 4. 当 dumpsys 稍后步进更新时，新基准自动平滑吸收增量，杜绝断崖跳变；
         * 5. 息屏平均放电功率严格由有效能耗除以真实息屏时间物理闭环计算。
         *
         * @param screenOffMs 当前放电周期实际物理息屏总时长（毫秒 ms）
         * @param baselineDurationMs 系统底层或历史确认的基准息屏时长（毫秒 ms）
         * @param baselineEnergyWh 系统底层或历史确认的基准息屏放电能量（瓦时 Wh）
         * @param accOffEnergyWh 本地 1Hz 瞬时采样常驻累加器计算出的息屏微积分能量（瓦时 Wh）
         * @param sampleIntegratedOffEnergyWh 最近采样窗口瞬时放电采样点梯形积分能量（瓦时 Wh）
         * @param localScreenOffHwEnergyWh 本地硬件库仑计快照差分计算出的息屏能量（瓦时 Wh）
         * @param quiescentStandbyWatts 放电周期真实瞬时采样序列中提取出的静态物理待机底噪功率（瓦特 W，若无为 null）
         * @param confirmedScreenOffEnergyWh 当前放电周期已确认的历史息屏能量下限（瓦时 Wh，用于单调性保护）
         * @param confirmedScreenOffDurationMs 当前放电周期已确认的历史息屏时长下限（毫秒 ms）
         * @return 包含融合后的息屏总能量、平均功耗与增量标记的评估结果 [ScreenOffIntegratedResult]
         */
        fun calculateScreenOffEnergyWithDeltaCompensation(
            screenOffMs: Long,
            baselineDurationMs: Long,
            baselineEnergyWh: Float,
            accOffEnergyWh: Float = 0f,
            sampleIntegratedOffEnergyWh: Float = 0f,
            localScreenOffHwEnergyWh: Float = 0f,
            quiescentStandbyWatts: Float? = null,
            confirmedScreenOffEnergyWh: Float = 0f,
            confirmedScreenOffDurationMs: Long = 0L
        ): ScreenOffIntegratedResult {
            if (screenOffMs <= 0L) {
                return ScreenOffIntegratedResult(0f, 0f, false)
            }

            val screenOffHours = screenOffMs / 3600_000f

            // 1. 本地高置信度物理采样与硬件测量聚合真值（1Hz 瞬时放电微积分、时序采样加权积分、硬件库仑计快照差分）
            val localRealtimeOffEnergyWh = maxOf(
                if (accOffEnergyWh > 0f) accOffEnergyWh else 0f,
                if (sampleIntegratedOffEnergyWh > 0f) sampleIntegratedOffEnergyWh else 0f,
                if (localScreenOffHwEnergyWh > 0f) localScreenOffHwEnergyWh else 0f
            )

            val isScreenOffDurationUnchanged = confirmedScreenOffEnergyWh > 0f &&
                    confirmedScreenOffDurationMs > 0L &&
                    Math.abs(screenOffMs - confirmedScreenOffDurationMs) <= 5000L

            // 2. 若息屏时长无实质增加（当前处于亮屏使用阶段），锁定已确认的息屏真值，彻底隔离亮屏高频采样波动
            if (isScreenOffDurationUnchanged) {
                val effectiveEnergy = if (localRealtimeOffEnergyWh > 0f) {
                    maxOf(localRealtimeOffEnergyWh, confirmedScreenOffEnergyWh)
                } else if (baselineEnergyWh > 0f) {
                    maxOf(baselineEnergyWh, confirmedScreenOffEnergyWh)
                } else {
                    confirmedScreenOffEnergyWh
                }
                val lockedWatts = if (screenOffHours > 0f && effectiveEnergy > 0f) effectiveEnergy / screenOffHours else 0f
                return ScreenOffIntegratedResult(
                    offEnergyWh = effectiveEnergy,
                    offPowerWatts = lockedWatts,
                    isDeltaCompensated = false
                )
            }

            // 3. 核心物理优先级 1：若本地具备 1Hz 瞬时放电微积分或硬件库仑计测量真值，采纳最高置信度实测真值
            if (localRealtimeOffEnergyWh > 0f) {
                val finalEnergy = if (confirmedScreenOffEnergyWh > 0f && screenOffMs >= (confirmedScreenOffDurationMs - 10000L).coerceAtLeast(0L)) {
                    maxOf(localRealtimeOffEnergyWh, confirmedScreenOffEnergyWh)
                } else {
                    localRealtimeOffEnergyWh
                }
                val watts = if (screenOffHours > 0f && finalEnergy > 0f) finalEnergy / screenOffHours else 0f
                return ScreenOffIntegratedResult(
                    offEnergyWh = finalEnergy,
                    offPowerWatts = watts,
                    isDeltaCompensated = false
                )
            }

            // 4. 核心物理优先级 2：当本地缺乏高频微积分采样点，但系统底层 dumpsys 具备已确认基准账本时
            if (baselineEnergyWh > 0f || confirmedScreenOffEnergyWh > 0f) {
                val useConfirmed = confirmedScreenOffEnergyWh > baselineEnergyWh && confirmedScreenOffDurationMs > 0L
                val baseEnergyWh = if (useConfirmed) confirmedScreenOffEnergyWh else baselineEnergyWh
                val effectiveBaseDurationMs = if (useConfirmed) {
                    confirmedScreenOffDurationMs
                } else if (baselineEnergyWh > 0f && baselineDurationMs > 0L) {
                    baselineDurationMs
                } else {
                    confirmedScreenOffDurationMs
                }

                val baseHours = effectiveBaseDurationMs / 3600_000f
                val baseWatts = if (baseHours > 0f && baseEnergyWh > 0f) baseEnergyWh / baseHours else 0f

                // 识别基准账本未覆盖的未结算新增息屏时间窗
                val pendingDeltaMs = (screenOffMs - effectiveBaseDurationMs).coerceAtLeast(0L)
                var deltaEnergyWh = 0f
                var isCompensated = false

                if (pendingDeltaMs >= 5_000L) {
                    val deltaHours = pendingDeltaMs / 3600_000f
                    val maxCompensationWatts = maxOf(
                        MAX_STANDBY_COMPENSATION_WATTS,
                        quiescentStandbyWatts ?: 0f,
                        (baseWatts * 1.05f).coerceAtMost(0.45f)
                    )
                    val effectiveStandbyWatts = when {
                        baseWatts in 0.015f..maxCompensationWatts -> baseWatts
                        quiescentStandbyWatts != null && quiescentStandbyWatts in 0.015f..maxCompensationWatts -> quiescentStandbyWatts
                        else -> ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS
                    }
                    if (effectiveStandbyWatts > 0f) {
                        deltaEnergyWh = effectiveStandbyWatts * deltaHours
                        isCompensated = true
                    }
                }

                val totalEnergy = maxOf(baseEnergyWh + deltaEnergyWh, confirmedScreenOffEnergyWh)
                val totalWatts = if (screenOffHours > 0f && totalEnergy > 0f) totalEnergy / screenOffHours else 0f
                return ScreenOffIntegratedResult(
                    offEnergyWh = totalEnergy,
                    offPowerWatts = totalWatts,
                    isDeltaCompensated = isCompensated
                )
            }

            // 5. 核心物理优先级 3：既无本地微积分亦无底层 dumpsys 账本时，依据实测静态底噪计算，否则如实返回 0f
            if (quiescentStandbyWatts != null && quiescentStandbyWatts > 0f) {
                val estimatedEnergy = quiescentStandbyWatts * screenOffHours
                val watts = if (screenOffHours > 0f && estimatedEnergy > 0f) estimatedEnergy / screenOffHours else quiescentStandbyWatts
                return ScreenOffIntegratedResult(
                    offEnergyWh = estimatedEnergy,
                    offPowerWatts = watts,
                    isDeltaCompensated = true
                )
            } else {
                return ScreenOffIntegratedResult(0f, 0f, false)
            }
        }

        /**
         * 息屏唤醒活跃能耗与深度休眠挂起能耗的物理分解结果数据类。
         * 严格遵循唤醒统计冻结、深睡多阶指标分离与模型推算明确标记原则。
         *
         * @property awakeEnergyWh 息屏唤醒活跃期间的能量消耗（瓦时 Wh，由唤醒时序有效采样或底层硬件独立核算）
         * @property deepSleepEnergyWh 深度休眠挂起期间的能量消耗（瓦时 Wh，由可信连续观测积分或固定窗口基线推算得出）
         * @property awakeWatts 息屏唤醒期间的平均功耗（瓦特 W）
         * @property deepSleepWatts 深度休眠期间的平均功耗（瓦特 W，观测均值或基线推算）
         * @property isDecomposedAvailable 是否具备真实底层依据并成功完成物理细分分解
         * @property observedSleepMeanWatts 连续观测区间内的实测平均功耗（瓦特 W，覆盖不足时为 null，绝不伪造）
         * @property isDeepSleepInferred 深睡能量是否为模型推算值（true: 覆盖不足使用基线外推; false: 全量连续实测积分）
         * @property crossValidationResidualWh 库仑计硬件差分与合成总能耗的交叉验证残差（单位：瓦时 Wh，仅供诊断）
         */
        data class ScreenOffDecomposedEnergy(
            val awakeEnergyWh: Float,
            val deepSleepEnergyWh: Float,
            val awakeWatts: Float,
            val deepSleepWatts: Float,
            val isDecomposedAvailable: Boolean = true,
            val observedSleepMeanWatts: Float? = null,
            val isDeepSleepInferred: Boolean = false,
            val crossValidationResidualWh: Float? = null
        )

        /**
         * 从放电时序采样点序列中提取稳定的深度休眠物理采样点。
         * 自动识别亮屏转灭屏的时序边界，遵循物理第一性原则：彻底摒弃死板写死的 0.12W 绝对上限，自适应识别当前设备的静默待机底噪。
         * 灭屏初期（前 180 秒内）若采样点已收敛至稳态待机基线，坚决予以保留；
         * 仅对高于稳态基线的过渡期活跃高功耗样本（> quiescentThreshold 且处于灭屏初期 180 秒内）予以剔除。
         *
         * @param samples 原始放电瞬态采样点序列
         * @param quiescentThreshold 允许判别为静默稳态的动态功耗门限（单位：瓦特 W，可选；若为 null 则基于样本真实分布自适应推导）
         * @return 过滤过渡震荡后的稳定息屏物理采样点列表 [List<PowerDischargePoint>]
         */
        internal fun filterStableQuiescentSamples(
            samples: List<PowerDischargePoint>,
            quiescentThreshold: Float? = null
        ): List<PowerDischargePoint> {
            val sortedSamples = samples.sortedBy { it.timestamp }
            val validOffSamples = sortedSamples.filter { !it.isScreenOn && it.powerWatts > 0f }
            if (validOffSamples.size < 3) return validOffSamples

            val screenOffMoments = mutableListOf<Long>()
            for (i in 0 until sortedSamples.size - 1) {
                val curr = sortedSamples[i]
                val next = sortedSamples[i + 1]
                if (curr.isScreenOn && !next.isScreenOn) {
                    screenOffMoments.add(next.timestamp)
                }
            }

            if (screenOffMoments.isEmpty()) {
                val firstOff = validOffSamples.firstOrNull()
                if (firstOff != null) {
                    screenOffMoments.add(firstOff.timestamp)
                }
            }

            // 自适应稳态静默基准功率（若外部未显式传入动态上限，则从有效息屏样本中提取稳态基准）
            // 物理第一性原则：对于弱网/双卡/平板等高底噪设备（底噪 0.13W~0.22W），其真实稳态样本绝不应被误判为过渡期活跃尖峰。
            val effectiveQuiescentThreshold = quiescentThreshold ?: run {
                if (validOffSamples.size >= 4) {
                    val sortedPowers = validOffSamples.map { it.powerWatts }.sorted()
                    val p25 = sortedPowers[(sortedPowers.size * 0.25).toInt().coerceIn(0, sortedPowers.size - 1)]
                    val adaptiveBase = maxOf(p25 * 1.5f, p25 + 0.05f)
                    minOf(adaptiveBase, MAX_QUIESCENT_STANDBY_WATTS)
                } else {
                    MAX_QUIESCENT_STANDBY_WATTS
                }
            }

            val stableSamples = validOffSamples.filter { pt ->
                // 物理第一性原则：若采样点功率已处于当前设备的稳态待机基线范围（<= effectiveQuiescentThreshold），
                // 证明硬件已进入安静休眠状态，坚决保留；
                // 仅对高于稳态基线的过渡期活跃高功耗样本（> effectiveQuiescentThreshold 且处于灭屏初期 180s）予以剔除。
                val isQuiescent = pt.powerWatts <= effectiveQuiescentThreshold
                if (isQuiescent) {
                    true
                } else {
                    screenOffMoments.none { offTs ->
                        pt.timestamp in offTs..(offTs + 180_000L)
                    }
                }
            }

            return if (stableSamples.size >= 3) stableSamples else validOffSamples
        }

        /**
         * 从时序放电物理采样点序列中提取纯净静态待机底噪功率（Quiescent Standby Watts）。
         * 排除活跃唤醒尖峰（如后台网络通信、数据同步），提取真实的硬件物理待机功耗基线（P10 分位数）。
         * 允许合理的待机底噪门限范围（<= maxStandbyWatts），防止弱信号待机底噪被误弃，同时杜绝将关屏过渡尖峰与高负荷后台唤醒采样误当休眠底噪。
         *
         * @param samples 时序瞬时放电物理采样点列表
         * @param maxStandbyWatts 允许采纳的待机静态底噪物理上限门限（瓦特 W，默认 [MAX_QUIESCENT_STANDBY_WATTS] 为 0.25W）
         * @return 提取得到的纯净静态待机底噪功率（瓦特 W），若无有效息屏采样点或全为高功耗活跃样本则返回 null
         */
        internal fun extractQuiescentStandbyWatts(
            samples: List<PowerDischargePoint>,
            maxStandbyWatts: Float = MAX_QUIESCENT_STANDBY_WATTS
        ): Float? {
            val stableSamples = filterStableQuiescentSamples(samples, maxStandbyWatts)
            val validOffSamples = if (stableSamples.isNotEmpty()) stableSamples else samples.filter { !it.isScreenOn && it.powerWatts > 0f }
            if (validOffSamples.isEmpty()) return null

            // 优先通过 StandbyBaselineEstimator 进行时间窗口聚合与多窗口支持度校验
            val dynamicConfig = com.battery.analysis.domain.estimator.model.StandbyBaselineConfig(
                suspiciousPollutionThresholdWatts = maxStandbyWatts.toDouble()
            )
            val baselineEstimate = com.battery.analysis.domain.estimator.StandbyBaselineEstimator.estimate(
                samples = validOffSamples,
                config = dynamicConfig
            )
            if (baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.LOW &&
                baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.UNAVAILABLE
            ) {
                val watts = (baselineEstimate.sleepMeanWatts ?: baselineEstimate.baselinePowerWatts).toFloat()
                if (watts in 0.015f..maxStandbyWatts) {
                    return watts
                }
            }

            return if (validOffSamples.size >= 3) {
                val sortedPowers = validOffSamples.map { it.powerWatts }.sorted()
                val p10Index = (sortedPowers.size * 0.10).toInt().coerceIn(0, sortedPowers.size - 1)
                val candidateWatts = sortedPowers[p10Index]
                if (candidateWatts in 0.015f..maxStandbyWatts) {
                    candidateWatts
                } else if (candidateWatts < 0.015f) {
                    sortedPowers.firstOrNull { it in 0.015f..maxStandbyWatts } ?: (if (candidateWatts > 0f) candidateWatts else null)
                } else {
                    val minPower = sortedPowers.first()
                    if (minPower <= maxStandbyWatts) minPower else null
                }
            } else {
                val validPowers = validOffSamples.map { it.powerWatts }.filter { it <= maxStandbyWatts }
                validPowers.minOrNull()
            }
        }

        /**
         * 从时序放电物理采样点序列中提取息屏唤醒活跃状态的典型放电功耗（瓦特 W）。
         * 选取息屏样本中高于纯净底噪的高位观测值（如上四分位数 P75），忠实反映后台活跃状态的物理功耗特征。
         *
         * @param samples 瞬时放电采样点列表
         * @param quiescentWatts 已提取的纯净静态待机底噪功耗（瓦特 W）
         * @return 息屏唤醒活跃状态的典型放电功耗（瓦特 W），若无有效活跃样本则返回 null
         */
        /**
         * 从瞬时物理采样点序列中提取息屏唤醒（Active Standby / Wakelock）状态的典型平均功耗（瓦特 W）。
         * 先过滤亮屏转息屏后 3 秒内硬件背光/余温过渡拖尾，再按采样点覆盖时长计算加权中位数（P50），
         * 避免短暂高功耗过渡尖峰凭借样本点数量优势虚高拉抬整段息屏唤醒能耗。
         *
         * @param samples 瞬时放电采样点列表
         * @param quiescentWatts 已提取的纯净静态待机底噪功耗（瓦特 W）
         * @return 息屏唤醒活跃状态的典型放电功耗（瓦特 W），若无有效活跃样本则返回 null
         */
        /**
         * 计算息屏或亮灭屏过渡切片在待机阶段的真实物理放电功耗（瓦特 W）。
         * 当相邻采样间隔落在最大连续积分上限 [MAX_INTEGRATION_INTERVAL_MS] 内且实测功率有效时，直接采信硬件采样值；
         * 当间隔跨过系统挂起深睡长断层时，按静态待机底噪功率结算，彻底杜绝将瞬态唤醒高功率乘满整夜休眠时长。
         *
         * @param durationMs 该段息屏有效时长（毫秒）
         * @param measuredWatts 硬件观测到的瞬态功率（瓦特 W）
         * @return 物理守恒的待机段有效功率（瓦特 W）
         */
        internal fun resolveStandbyDurationWatts(durationMs: Long, measuredWatts: Double): Double {
            return if (durationMs <= MAX_INTEGRATION_INTERVAL_MS && measuredWatts > 0.0) {
                measuredWatts
            } else {
                ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS.toDouble()
            }
        }

        internal fun extractActiveStandbyWatts(
            samples: List<PowerDischargePoint>,
            quiescentWatts: Float?
        ): Float? {
            if (samples.isEmpty()) return null
            val sortedSamples = samples.sortedBy { it.timestamp }
            val base = quiescentWatts ?: 0f

            val screenOffMoments = mutableListOf<Long>()
            for (i in 1 until sortedSamples.size) {
                if (sortedSamples[i - 1].isScreenOn && !sortedSamples[i].isScreenOn) {
                    screenOffMoments.add(sortedSamples[i].timestamp)
                }
            }

            val weightedCandidates = mutableListOf<WeightedPowerSample>()
            val fallbackCandidates = mutableListOf<WeightedPowerSample>()
            for (i in sortedSamples.indices) {
                val pt = sortedSamples[i]
                if (pt.isScreenOn || pt.powerWatts <= 0f || pt.powerWatts <= base + 0.03f) continue
                val nextDt = if (i + 1 < sortedSamples.size) {
                    (sortedSamples[i + 1].timestamp - pt.timestamp).coerceIn(500L, MAX_INTEGRATION_INTERVAL_MS)
                } else {
                    1_000L
                }
                val item = WeightedPowerSample(pt.powerWatts.toDouble(), nextDt)
                fallbackCandidates.add(item)
                val isTransitionTail = screenOffMoments.any { offTs ->
                    pt.timestamp in offTs..(offTs + 3_000L)
                }
                if (!isTransitionTail) {
                    weightedCandidates.add(item)
                }
            }

            val effective = if (weightedCandidates.isNotEmpty()) weightedCandidates else fallbackCandidates
            if (effective.isEmpty()) return null

            val sortedByPower = effective.sortedBy { it.powerWatts }
            val totalWeight = sortedByPower.sumOf { it.durationMs }
            if (totalWeight <= 0L) return null
            var accWeight = 0L
            val halfWeight = totalWeight / 2.0
            for (item in sortedByPower) {
                accWeight += item.durationMs
                if (accWeight >= halfWeight) {
                    return item.powerWatts.toFloat()
                }
            }
            return sortedByPower.last().powerWatts.toFloat()
        }

        /**
         * 息屏唤醒与深度休眠细分能耗科学核算。
         *
         * 严格遵循四大实施原则：
         * 1. 唤醒统计完全冻结：保留现有已验证的采样、积分与能耗计算，在具备唤醒实测样本时严格锚定实测活跃功耗，
         *    任何深睡样本的变化均不会反向污染唤醒统计；
         * 2. 深睡基线 P13 候选：固定长度窗口第 13 百分位数作为典型基线候选，有效穿透 15%~20% 边缘唤醒杂波，不凭稀疏离散数据伪造窗口；
         * 3. 深睡积分连续累加：梯形积分仅累计可信、连续观测区间（<= 30秒），拒绝跨大断层插值，覆盖不足时如实置空实测均值；
         * 4. 外推结果明确标记：观测均值与整段深睡能量估计采用不同字段，使用基线外推时显式标注 isDeepSleepInferred = true，绝不冒充实测。
         *
         * @param offEnergyWh 息屏总能耗（瓦时 Wh，主要作为外部宏观参考与交叉验证）
         * @param screenOffMs 息屏总时长（毫秒 ms）
         * @param deepSleepMs 深度休眠时长（毫秒 ms，来自系统硬件时钟差分）
         * @param awakeMs 息屏唤醒时长（毫秒 ms，来自系统硬件时钟差分）
         * @param rawSleepDrainMah 系统底层 dumpsys 上报的独立纯待机电量（毫安时 mAh，若有）
         * @param rawAwakeDrainMah 系统底层 dumpsys 上报的独立唤醒电量（毫安时 mAh，若有）
         * @param samples 瞬时物理采样点列表（若有）
         * @param nominalVoltageVolts 电池标称电压（伏特 V）
         * @param allCycleSamples 放电全周期物理采样点列表（用于提取硬件周期的稳态底噪）
         * @param confirmedDeepSleepEnergyWh 当前放电周期已确认的深度睡眠能量下限（瓦时 Wh）
         * @param confirmedDeepSleepDurationMs 当前放电周期已确认深睡能量对应的深睡时长（毫秒 ms）
         * @param confirmedAwakeEnergyWh 当前放电周期已确认的唤醒能量下限（瓦时 Wh）
         * @param confirmedAwakeDurationMs 当前放电周期已确认唤醒能量对应的唤醒时长（毫秒 ms）
         * @return 包含细分后的唤醒能耗、深度休眠能耗、观测均值与模型推算标识的结果对象 [ScreenOffDecomposedEnergy]
         */
        fun calculateScreenOffAwakeAndDeepSleepEnergy(
            offEnergyWh: Float,
            screenOffMs: Long,
            deepSleepMs: Long,
            awakeMs: Long,
            rawSleepDrainMah: Float = 0f,
            rawAwakeDrainMah: Float = 0f,
            samples: List<PowerDischargePoint> = emptyList(),
            nominalVoltageVolts: Float = 3.85f,
            allCycleSamples: List<PowerDischargePoint> = emptyList(),
            confirmedDeepSleepEnergyWh: Float = 0f,
            confirmedDeepSleepDurationMs: Long = 0L,
            confirmedAwakeEnergyWh: Float = 0f,
            confirmedAwakeDurationMs: Long = 0L
        ): ScreenOffDecomposedEnergy {
            if (offEnergyWh <= 0f || screenOffMs <= 0L) {
                return ScreenOffDecomposedEnergy(0f, 0f, 0f, 0f, isDecomposedAvailable = false)
            }
            if (awakeMs <= 0L && deepSleepMs <= 0L) {
                return ScreenOffDecomposedEnergy(0f, 0f, 0f, 0f, isDecomposedAvailable = false)
            }
            if (deepSleepMs <= 0L) {
                val awakeWatts = if (awakeMs > 0L) (offEnergyWh / (awakeMs.toFloat() / 3600000f)) else (offEnergyWh / (screenOffMs.toFloat() / 3600000f))
                return ScreenOffDecomposedEnergy(offEnergyWh, 0f, awakeWatts, 0f, isDecomposedAvailable = true)
            }
            if (awakeMs <= 0L) {
                val sleepWatts = offEnergyWh / (deepSleepMs.toFloat() / 3600000f)
                return ScreenOffDecomposedEnergy(0f, offEnergyWh, 0f, sleepWatts, isDecomposedAvailable = true)
            }

            val deepSleepHours = deepSleepMs.toDouble() / 3600000.0
            val awakeHours = awakeMs.toDouble() / 3600000.0
            val offHours = screenOffMs.toDouble() / 3600000.0
            val offAvgWatts = if (offHours > 0.0) (offEnergyWh.toDouble() / offHours).toFloat() else 0f

            val maxSleepRatio = if (deepSleepHours > 0.0 && awakeHours > 0.0) {
                (deepSleepHours / (deepSleepHours + awakeHours * 1.15)).coerceIn(0.0, 0.999)
            } else {
                1.0
            }
            val maxAllowedSleepWh = minOf(
                (offAvgWatts * deepSleepHours).toFloat().coerceAtMost(offEnergyWh),
                (offEnergyWh * maxSleepRatio).toFloat()
            )

            var deepSleepEnergyWh: Float
            var awakeEnergyWh: Float
            var observedSleepMeanWatts: Float? = null
            var isDeepSleepInferred: Boolean
            val isDecomposedAvailable: Boolean

            // 1. 尝试提取真实物理静止底噪与唤醒活跃功耗
            val dynamicMaxStandbyWatts = maxOf(MAX_QUIESCENT_STANDBY_WATTS, (offAvgWatts * 0.95f).coerceAtMost(0.45f))
            val baselineSleepWatts: Float? = extractQuiescentStandbyWatts(samples, dynamicMaxStandbyWatts)
                ?: if (allCycleSamples.isNotEmpty()) extractQuiescentStandbyWatts(allCycleSamples, dynamicMaxStandbyWatts) else null

            // 获取 StandbyBaselineEstimator 的估计结果（前置自适应剔除关屏初期过渡震荡态，确保纯净稳态）
            val stableQuiescentSamples = filterStableQuiescentSamples(samples, dynamicMaxStandbyWatts)
            val baselineEstimate = if (stableQuiescentSamples.isNotEmpty()) {
                com.battery.analysis.domain.estimator.StandbyBaselineEstimator.estimate(
                    samples = stableQuiescentSamples,
                    config = com.battery.analysis.domain.estimator.model.StandbyBaselineConfig(
                        suspiciousPollutionThresholdWatts = dynamicMaxStandbyWatts.toDouble()
                    )
                )
            } else null

            if (baselineEstimate?.sleepMeanWatts != null) {
                observedSleepMeanWatts = baselineEstimate.sleepMeanWatts.toFloat()
            }

            if (baselineSleepWatts != null && baselineSleepWatts > 0f) {
                // 策略 1（硬件实测采样点驱动）：基于实测待机底噪与实测唤醒功耗进行科学分解
                // 优先顺序：连续时间加权均值 -> 固定时间窗口稳健 P13 基线 (置信度不为 LOW 时) -> 稳态待机底噪
                val measuredWindowBaseline = if (baselineEstimate != null &&
                    baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.LOW &&
                    baselineEstimate.confidence != com.battery.analysis.domain.estimator.model.StandbyConfidenceLevel.UNAVAILABLE &&
                    (baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P10 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P13 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P15 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P18 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P20 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P30 ||
                     baselineEstimate.source == com.battery.analysis.domain.estimator.model.StandbyBaselineSource.MEASURED_WINDOW_P50)
                ) {
                    baselineEstimate.baselinePowerWatts.toFloat()
                } else {
                    null
                }
                val effectiveSleepWatts = observedSleepMeanWatts ?: measuredWindowBaseline ?: baselineSleepWatts
                val calculatedSleepEnergy = (effectiveSleepWatts * deepSleepHours).toFloat()
                val candidateSleepWh = minOf(calculatedSleepEnergy, maxAllowedSleepWh).coerceIn(0f, offEnergyWh)
                val candidateAwakeWh = (offEnergyWh - candidateSleepWh).coerceAtLeast(0.0001f)
                val candidateAwakeWatts = if (awakeHours > 0.0) (candidateAwakeWh / awakeHours).toFloat() else 0f

                // 规则 1：唤醒统计防小分母离群保护（仅当唤醒时长极短 < 5分钟时启用，防止秒级分母离群）
                val activeObservedWatts = extractActiveStandbyWatts(samples, baselineSleepWatts)
                    ?: if (allCycleSamples.isNotEmpty()) extractActiveStandbyWatts(allCycleSamples, baselineSleepWatts) else null

                if (activeObservedWatts != null && candidateAwakeWatts > activeObservedWatts * 1.5f && candidateAwakeWatts > 1.2f) {
                    val safeAwakeWatts = activeObservedWatts
                    val adjustedAwakeWh = (safeAwakeWatts * awakeHours).toFloat().coerceIn(0.0001f, offEnergyWh)
                    awakeEnergyWh = adjustedAwakeWh
                    deepSleepEnergyWh = (offEnergyWh - awakeEnergyWh).coerceIn(0f, maxAllowedSleepWh)
                } else {
                    deepSleepEnergyWh = candidateSleepWh
                    awakeEnergyWh = candidateAwakeWh
                }

                if (observedSleepMeanWatts != null) {
                    isDeepSleepInferred = false
                } else {
                    isDeepSleepInferred = true // 采用固定窗口 P13 基线推算
                }
                isDecomposedAvailable = true
            } else {
                // 策略 2（回退系统原生统计）
                val impliedSleepWattsFromKernel = if (deepSleepHours > 0.0 && rawSleepDrainMah > 0f) {
                    (rawSleepDrainMah * nominalVoltageVolts / 1000f) / deepSleepHours
                } else {
                    0.0
                }
                // 物理底噪门禁：若经历显著深度睡眠（>= 1分钟），系统上报的待机电量折算功率不应低于正常手机芯片底噪极限（0.015W）
                val isKernelSleepDrainPlausible = rawSleepDrainMah > 0f && (deepSleepMs < 60_000L || impliedSleepWattsFromKernel >= 0.015)

                if (isKernelSleepDrainPlausible) {
                    val hwSleepWh = (rawSleepDrainMah * nominalVoltageVolts / 1000f)
                    if (rawAwakeDrainMah > 0f) {
                        val hwAwakeWh = (rawAwakeDrainMah * nominalVoltageVolts / 1000f)
                        val hwTotal = hwSleepWh + hwAwakeWh
                        val ratio = if (hwTotal > 0f) (hwSleepWh / hwTotal).coerceIn(0f, 1f) else 0f
                        val candidateSleepWh = (offEnergyWh * ratio).coerceIn(0f, offEnergyWh)
                        deepSleepEnergyWh = minOf(candidateSleepWh, maxAllowedSleepWh)
                        awakeEnergyWh = (offEnergyWh - deepSleepEnergyWh).coerceAtLeast(0.0001f)
                    } else {
                        val candidateSleepWh = minOf(hwSleepWh, maxAllowedSleepWh)
                        val candidateAwakeWh = (offEnergyWh - candidateSleepWh).coerceAtLeast(0.0001f)
                        val candidateAwakeWatts = if (awakeHours > 0.0) (candidateAwakeWh / awakeHours).toFloat() else 0f

                        val activeObservedWatts = extractActiveStandbyWatts(samples, impliedSleepWattsFromKernel.toFloat())
                            ?: if (allCycleSamples.isNotEmpty()) extractActiveStandbyWatts(allCycleSamples, impliedSleepWattsFromKernel.toFloat()) else null

                        if (candidateAwakeWatts > 2.0f * offAvgWatts && candidateAwakeWatts > 1.2f) {
                            val safeAwakeWatts = activeObservedWatts
                                ?: maxOf(offAvgWatts * 1.6f, (candidateSleepWh / deepSleepHours.toFloat()) * 1.5f)
                            val adjustedAwakeWh = (safeAwakeWatts * awakeHours).toFloat().coerceIn(0.0001f, offEnergyWh)
                            awakeEnergyWh = adjustedAwakeWh
                            deepSleepEnergyWh = (offEnergyWh - awakeEnergyWh).coerceIn(0f, maxAllowedSleepWh)
                        } else {
                            deepSleepEnergyWh = candidateSleepWh
                            awakeEnergyWh = candidateAwakeWh
                        }
                    }
                    isDeepSleepInferred = false
                    isDecomposedAvailable = true
                } else {
                    deepSleepEnergyWh = 0f
                    awakeEnergyWh = 0f
                    isDeepSleepInferred = false
                    isDecomposedAvailable = false
                }
            }

            // 放电全周期累积单调性护盾：坚守历史已确认能耗单调性
            if (isDecomposedAvailable) {
                if (confirmedDeepSleepEnergyWh > 0f && deepSleepMs >= (confirmedDeepSleepDurationMs - 10_000L).coerceAtLeast(0L)) {
                    if (deepSleepEnergyWh < confirmedDeepSleepEnergyWh) {
                        deepSleepEnergyWh = minOf(confirmedDeepSleepEnergyWh, offEnergyWh)
                    }
                }
                if (confirmedAwakeEnergyWh > 0f && awakeMs >= (confirmedAwakeDurationMs - 10_000L).coerceAtLeast(0L)) {
                    if (awakeEnergyWh < confirmedAwakeEnergyWh) {
                        awakeEnergyWh = minOf(confirmedAwakeEnergyWh, offEnergyWh)
                    }
                }
            }

            val calcSleepWatts = if (deepSleepHours > 0.0 && isDecomposedAvailable) (deepSleepEnergyWh.toDouble() / deepSleepHours).toFloat() else 0f
            val calcAwakeWatts = if (awakeHours > 0.0 && isDecomposedAvailable) (awakeEnergyWh.toDouble() / awakeHours).toFloat() else 0f

            // 外部交叉验证残差
            val totalSynthesizedWh = awakeEnergyWh + deepSleepEnergyWh
            val crossValidationResidualWh = offEnergyWh - totalSynthesizedWh

            return ScreenOffDecomposedEnergy(
                awakeEnergyWh = awakeEnergyWh,
                deepSleepEnergyWh = deepSleepEnergyWh,
                awakeWatts = calcAwakeWatts,
                deepSleepWatts = calcSleepWatts,
                isDecomposedAvailable = isDecomposedAvailable,
                observedSleepMeanWatts = observedSleepMeanWatts,
                isDeepSleepInferred = isDeepSleepInferred,
                crossValidationResidualWh = crossValidationResidualWh
            )
        }

        /**
         * 结合系统底层统计、本地屏幕广播增量与瞬时硬件物理放电采样点，科学决议息屏期间的真实唤醒与深度睡眠时长。
         * 严禁无依据捏造假数据或将整段息屏盲目划归为深度休眠。
         *
         * @param screenOffMs 息屏总耗时（毫秒）
         * @param rawAwakeMs 底层或本地记录的唤醒时长（毫秒，默认 0L）
         * @param rawDeepSleepMs 底层或本地记录的深度睡眠时长（毫秒，默认 0L）
         * @param samples 瞬时放电物理采样点列表 [List<PowerDischargePoint>]
         * @param offStartTs 息屏开始时间戳（毫秒，默认 0L）
         * @param offEndTs 息屏结束时间戳（毫秒，默认 0L）
         * @return 包含真实物理唤醒时长与深度睡眠时长的二元组 [Pair<Long, Long>] (first 为 awakeMs, second 为 deepSleepMs)
         */
        /**
         * 结合 Android 系统 Doze 模式 API、Linux 内核时钟差分与瞬时放电采样点特征，
         * 自适应决议本次息屏真正进入深度睡眠的时间戳（毫秒），杜绝死板写死固定秒数或固定 0.12W 门限。
         *
         * @param screenOffTs 息屏开始时间戳（毫秒）
         * @param screenOffMs 息屏总耗时（毫秒）
         * @param awakeMs 底层或本地记录的 CPU 唤醒时长（毫秒，默认 0L）
         * @param deepSleepMs 底层或本地记录的深度睡眠时长（毫秒，默认 0L）
         * @param deviceIdleEntryTs 系统 API 广播上报的进入 Doze 模式时间戳（毫秒，若无为 0L）
         * @param samples 时序瞬态物理放电采样点列表 [List<PowerDischargePoint>]
         * @param standbyThreshold 判定为待机静默状态的功耗上限门限（单位：瓦特 W，默认 [MAX_QUIESCENT_STANDBY_WATTS]）
         * @return 动态决议出的进入深度休眠绝对时间戳（毫秒）
         */
        fun resolveDeepSleepEntryTimestamp(
            screenOffTs: Long,
            screenOffMs: Long,
            awakeMs: Long = 0L,
            deepSleepMs: Long = 0L,
            deviceIdleEntryTs: Long = 0L,
            samples: List<PowerDischargePoint> = emptyList(),
            standbyThreshold: Float = MAX_QUIESCENT_STANDBY_WATTS
        ): Long {
            if (screenOffTs <= 0L || screenOffMs <= 0L) return screenOffTs

            // 优先级 1（Android 系统 API）：系统官方广播上报的进入 Doze 模式时间点
            if (deviceIdleEntryTs > screenOffTs && deviceIdleEntryTs <= screenOffTs + screenOffMs) {
                return deviceIdleEntryTs
            }

            // 优先级 2（Linux 内核双时钟差分）：
            // 根据 Linux 内核计时特性，息屏初期的 CPU 运行清醒时长为 awakeMs，
            // 典型灭屏挂起时，CPU 集中在灭屏初期完成落盘与任务后进入 Suspend
            if (awakeMs > 0L && deepSleepMs > 0L && awakeMs < screenOffMs) {
                return screenOffTs + awakeMs
            }

            // 优先级 3（物理放电采样点特征诊断）：
            // 查找灭屏后瞬态采样点首次跌破当前会话自适应静态底噪的时间点，
            // 或因 CPU 挂起导致采样停止形成的采样断层（Gap >= 20s）的起点。
            // 彻底废除 0.12W 死板硬编码，依据样本真实稳态低分位自适应识别。
            val offSamples = samples.filter { !it.isScreenOn && it.timestamp in screenOffTs..(screenOffTs + screenOffMs) }
                .sortedBy { it.timestamp }
            if (offSamples.isNotEmpty()) {
                val validPowers = offSamples.map { it.powerWatts }.filter { it > 0.015f }
                if (validPowers.isNotEmpty()) {
                    val sortedPowers = validPowers.sorted()
                    val steadyFloor = sortedPowers[(sortedPowers.size * 0.20).toInt().coerceIn(0, sortedPowers.size - 1)]
                    if (steadyFloor <= standbyThreshold) {
                        val dropThreshold = maxOf(steadyFloor * 1.25f, steadyFloor + 0.03f).coerceAtMost(standbyThreshold)
                        val dropPoint = offSamples.firstOrNull { it.powerWatts in 0.015f..dropThreshold }
                        if (dropPoint != null) {
                            return dropPoint.timestamp
                        }
                    }
                }
                for (i in 0 until offSamples.size - 1) {
                    val gap = offSamples[i + 1].timestamp - offSamples[i].timestamp
                    if (gap >= 20_000L) {
                        return offSamples[i].timestamp
                    }
                }
            }

            // 优先级 4（物理自适应安全窗口回退）：若缺乏底层支持，取短息屏全段或安全上限
            return screenOffTs + minOf(screenOffMs, 30_000L)
        }

        fun resolveScreenOffAwakeAndDeepSleepDurations(
            screenOffMs: Long,
            rawAwakeMs: Long = 0L,
            rawDeepSleepMs: Long = 0L,
            samples: List<PowerDischargePoint> = emptyList(),
            offStartTs: Long = 0L,
            offEndTs: Long = 0L
        ): Pair<Long, Long> {
            if (screenOffMs <= 0L) {
                return Pair(0L, 0L)
            }

            // 1. 底层或本地数据源已给出明确的深睡或唤醒时长
            if (rawAwakeMs > 0L && rawDeepSleepMs > 0L) {
                val total = rawAwakeMs + rawDeepSleepMs
                val ratio = rawAwakeMs.toDouble() / total.toDouble()
                val resolvedAwake = (screenOffMs * ratio).toLong().coerceIn(0L, screenOffMs)
                val resolvedSleep = (screenOffMs - resolvedAwake).coerceAtLeast(0L)
                return Pair(resolvedAwake, resolvedSleep)
            }
            if (rawAwakeMs > 0L && rawDeepSleepMs <= 0L) {
                val resolvedAwake = rawAwakeMs.coerceAtMost(screenOffMs)
                val resolvedSleep = (screenOffMs - resolvedAwake).coerceAtLeast(0L)
                return Pair(resolvedAwake, resolvedSleep)
            }
            if (rawDeepSleepMs > 0L && rawAwakeMs <= 0L) {
                val resolvedSleep = rawDeepSleepMs.coerceAtMost(screenOffMs)
                val resolvedAwake = (screenOffMs - resolvedSleep).coerceAtLeast(0L)
                return Pair(resolvedAwake, resolvedSleep)
            }

            // 2. 底层与本地统计均缺失时（rawAwakeMs == 0L 且 rawDeepSleepMs == 0L）：
            // 依据硬件时钟第一性原理与瞬时物理采样点（dischargeRealtimeSamples）进行客观物理决议，
            // 杜绝无依据盲目将整段息屏全额兜底为深度睡眠。
            val offSamples = if (offStartTs > 0L && offEndTs >= offStartTs) {
                samples.filter { it.timestamp in offStartTs..offEndTs }
            } else {
                samples.filter { !it.isScreenOn }
            }.sortedBy { it.timestamp }

            // 物理准则 A：若息屏时长极短（<= 15秒），Linux 内核来不及触发挂起，物理上为 100% 息屏唤醒
            if (screenOffMs <= 15_000L) {
                return Pair(screenOffMs, 0L)
            }

            // 物理准则 B：基于硬件瞬时物理采样点进行挂起断层与功耗特征诊断
            if (offSamples.size >= 2) {
                var totalSuspendMs = 0L
                val sleepThresholdMs = 20_000L
                var prevTs = offSamples.first().timestamp
                for (i in 1 until offSamples.size) {
                    val curTs = offSamples[i].timestamp
                    val gap = curTs - prevTs
                    if (gap > sleepThresholdMs) {
                        // CPU 进入挂起状态导致采样停止，记录真实物理挂起断层
                        totalSuspendMs += gap
                    }
                    prevTs = curTs
                }

                val avgWatts = offSamples.map { it.powerWatts }.filter { it > 0f }.average().toFloat()

                // 若息屏期间采样点功率处于活跃放电水平（> MAX_STANDBY_COMPENSATION_WATTS，0.35W）且不存在显著的挂起断层：
                // 物理上证明 CPU 始终保持活跃运行（如后台音频、持有唤醒锁等），未真正进入挂起休眠
                val effectiveMaxStandby = maxOf(MAX_STANDBY_COMPENSATION_WATTS, (avgWatts * 0.95f).coerceAtMost(0.45f))
                if (avgWatts > effectiveMaxStandby && totalSuspendMs <= 0L) {
                    return Pair(screenOffMs, 0L)
                }

                if (totalSuspendMs > 0L) {
                    val resolvedSleep = totalSuspendMs.coerceIn(0L, screenOffMs)
                    val resolvedAwake = (screenOffMs - resolvedSleep).coerceAtLeast(0L)
                    return Pair(resolvedAwake, resolvedSleep)
                }

                // 若功耗极低（<= 0.15W 典型底噪）且无断层，预留灭屏初期十几秒过渡唤醒，其余为深度睡眠
                if (avgWatts in 0.0001f..0.15f) {
                    val transitionAwake = minOf(15_000L, screenOffMs)
                    return Pair(transitionAwake, screenOffMs - transitionAwake)
                }
            }

            // 3. 确实无底层数据且无充分采样点支持时，忠实反映未获取状态（0L, 0L），绝不捏造假数据
            return Pair(0L, 0L)
        }

        /**
         * 在系统处于亮屏交互态（isInteractive = true）时，动态延伸屏幕点亮区间至最新查询终点，
         * 消除短时内存缓存导致的亮屏区间截断与息屏时间虚增回缩跳变。
         *
         * @param screens 原始屏幕点亮时间区间列表
         * @param startTime 查询起始时间戳（毫秒）
         * @param cachedEnd 缓存记录的检索终点时间戳（毫秒）
         * @param newEndTime 最新的检索终点时间戳（毫秒）
         * @return 动态延伸补正后的屏幕点亮时间区间列表 [List<ScreenInteractiveInterval>]
         */
        internal fun adjustScreenIntervalsForInteractiveScreen(
            screens: List<ScreenInteractiveInterval>,
            startTime: Long,
            cachedEnd: Long,
            newEndTime: Long
        ): List<ScreenInteractiveInterval> {
            if (newEndTime <= cachedEnd) return screens
            return if (screens.isNotEmpty()) {
                val last = screens.last()
                if (last.endTs >= cachedEnd - 1000L) {
                    screens.dropLast(1) + ScreenInteractiveInterval(last.startTs, newEndTime)
                } else {
                    screens + ScreenInteractiveInterval(cachedEnd, newEndTime)
                }
            } else {
                listOf(ScreenInteractiveInterval(startTime, newEndTime))
            }
        }

        /**
         * 在系统处于亮屏交互态时，动态延伸末尾前台应用活动区间至最新查询终点，保持前台工时单调平滑。
         *
         * @param apps 原始应用前台活动区间列表
         * @param cachedEnd 缓存记录的检索终点时间戳（毫秒）
         * @param newEndTime 最新的检索终点时间戳（毫秒）
         * @return 动态延伸补正后的应用活动时间区间列表 [List<AppActivityInterval>]
         */
        internal fun adjustAppIntervalsForInteractiveScreen(
            apps: List<AppActivityInterval>,
            cachedEnd: Long,
            newEndTime: Long
        ): List<AppActivityInterval> {
            if (newEndTime <= cachedEnd || apps.isEmpty()) return apps
            val last = apps.last()
            return if (last.endTs >= cachedEnd - 1000L) {
                apps.dropLast(1) + AppActivityInterval(last.packageName, last.startTs, newEndTime)
            } else {
                apps
            }
        }

        /**
         * 将给定的息屏时间区间根据放电采样点序列、瞬时硬件功耗特征及系统底层休眠统计，
         * 精准切分为息屏唤醒（浅红）与深度睡眠（暗红）事件列表。
         *
         * 遵循硬件物理第一性原理：
         * 1. 若息屏极短（<= 15秒）或底层统计表明当前无深度睡眠，判定为唤醒活跃状态（浅红）；
         * 2. 若存在采样断层（相邻物理采样点间隔超过 20 秒），断层区间为 CPU 挂起的深度睡眠时间段（暗红）；
         * 3. 若开启了息屏后台连续采样，结合瞬时采样功率（待机底噪 <= 0.25W 为休眠，活跃功耗 > 0.25W 为唤醒）
         *    与系统底层硬件时钟权威统计的休眠时间比例进行精准时序切分，杜绝因连续采样导致深度睡眠被错误覆盖；
         * 4. 若物理采样点稀疏或处于零唤醒模式，灭屏初期按唤醒时长权重判定为过渡唤醒，后续主体区间判定为深度睡眠。
         *
         * @param offStartTs 息屏开始时间戳（毫秒）
         * @param offEndTs 息屏结束时间戳（毫秒）
         * @param realtimeSamples 放电瞬时硬件物理采样点列表
         * @param totalAwakeMs 放电周期息屏唤醒总时长（毫秒）
         * @param totalDeepSleepMs 放电周期深度睡眠总时长（毫秒）
         * @return 切分后的屏幕状态事件列表 [List<ScreenEvent>]
         */
        fun splitScreenOffEvents(
            offStartTs: Long,
            offEndTs: Long,
            realtimeSamples: List<PowerDischargePoint> = emptyList(),
            totalAwakeMs: Long = 0L,
            totalDeepSleepMs: Long = 0L
        ): List<ScreenEvent> {
            if (offEndTs <= offStartTs) return emptyList()

            val durationMs = offEndTs - offStartTs

            // 1. 若息屏时间极短（<= 15 秒），系统尚未真正挂起进入深度休眠，忠实判定为息屏唤醒活跃状态（浅红）
            if (durationMs <= 15_000L || (totalDeepSleepMs <= 0L && totalAwakeMs > 0L)) {
                return listOf(ScreenEvent(offStartTs, offEndTs, isScreenOn = false, isDeepSleep = false))
            }
            if (totalAwakeMs <= 0L && totalDeepSleepMs > 0L) {
                return listOf(ScreenEvent(offStartTs, offEndTs, isScreenOn = false, isDeepSleep = true))
            }

            // 2. 计算本次放电周期的唤醒与休眠时间权重（基于系统底层硬件时钟统计）
            val awakeRatio = if (totalAwakeMs > 0L && totalDeepSleepMs > 0L) {
                (totalAwakeMs.toDouble() / (totalAwakeMs + totalDeepSleepMs).toDouble()).coerceIn(0.02, 0.95)
            } else {
                0.2
            }
            val targetAwakeMs = (durationMs * awakeRatio).toLong().coerceIn(10_000L, (durationMs - 5_000L).coerceAtLeast(10_000L))

            // 3. 筛选落入该息屏时间窗口内的真实物理采样点
            val subSamples = realtimeSamples.filter { it.timestamp in offStartTs..offEndTs }.sortedBy { it.timestamp }

            // 4. 若无采样点或仅有 1 个采样点，依据灭屏初期浅休眠唤醒过渡、随后直到点亮为主体深度睡眠切分
            if (subSamples.size <= 1) {
                val awakeEndTs = (offStartTs + targetAwakeMs).coerceAtMost(offEndTs - 5_000L)
                val result = mutableListOf<ScreenEvent>()
                result.add(ScreenEvent(offStartTs, awakeEndTs, isScreenOn = false, isDeepSleep = false))
                if (awakeEndTs < offEndTs) {
                    result.add(ScreenEvent(awakeEndTs, offEndTs, isScreenOn = false, isDeepSleep = true))
                }
                return result
            }

            // 5. 若存在连续物理采样点，结合采样断层（CPU 挂起）、瞬时功率（<= 0.25W 待机底噪）与硬件时钟权重精细标记
            val subAvgWatts = subSamples.map { it.powerWatts }.filter { it > 0f }.average().toFloat()
            val effectiveSleepThresholdWatts = maxOf(MAX_STANDBY_COMPENSATION_WATTS, (subAvgWatts * 0.95f).coerceAtMost(0.45f))
            val result = mutableListOf<ScreenEvent>()
            var cursor = offStartTs
            val sleepThresholdMs = 20_000L

            for (pt in subSamples) {
                val gap = pt.timestamp - cursor
                if (gap > sleepThresholdMs) {
                    // 明显的硬件挂起断层：标记为深度休眠
                    result.add(ScreenEvent(cursor, pt.timestamp, isScreenOn = false, isDeepSleep = true))
                } else if (gap > 0L) {
                    // 短时间连续采样：
                    // 若功耗极低（<= MAX_STANDBY_COMPENSATION_WATTS，0.35W 待机底噪）且已渡过灭屏初期的过渡期，判定为深度睡眠；
                    // 否则若处于活跃功耗（> MAX_STANDBY_COMPENSATION_WATTS）或灭屏初期，判定为唤醒活跃
                    val elapsedFromStart = cursor - offStartTs
                    val isSleep = (pt.powerWatts in 0.0001f..effectiveSleepThresholdWatts && elapsedFromStart >= targetAwakeMs) ||
                            (pt.powerWatts in 0.0001f..0.15f)
                    result.add(ScreenEvent(cursor, pt.timestamp, isScreenOn = false, isDeepSleep = isSleep))
                }
                cursor = pt.timestamp
            }

            if (cursor < offEndTs) {
                val tailGap = offEndTs - cursor
                val isDeep = tailGap > sleepThresholdMs || (cursor - offStartTs) >= targetAwakeMs
                result.add(ScreenEvent(cursor, offEndTs, isScreenOn = false, isDeepSleep = isDeep))
            }

            // 6. 最终物理守恒校验：
            // 当底层硬件明确统计存在深度休眠（totalDeepSleepMs > 0L）且息屏时长大于 20 秒时，
            // 若逐点判定未能产生深度睡眠事件（例如因高频轮询采样且功率临界导致的漏判），
            // 则强制依据系统真实时钟比例将主体区间（后半段）确立为深度睡眠，杜绝休眠暗红段被整条浅红覆盖
            if (totalDeepSleepMs > 0L && durationMs > 20_000L && result.none { it.isDeepSleep }) {
                val splitTs = (offStartTs + targetAwakeMs).coerceIn(offStartTs + 5_000L, offEndTs - 5_000L)
                return listOf(
                    ScreenEvent(offStartTs, splitTs, isScreenOn = false, isDeepSleep = false),
                    ScreenEvent(splitTs, offEndTs, isScreenOn = false, isDeepSleep = true)
                )
            }

            return result
        }

        /**
         * 将毫秒时长格式化为贴合紧凑卡片显示的紧凑时间格式（如 "04m10s"、"01h20m05s"、"50s"、"00s"）。
         *
         * @param durationMs 时长（单位：毫秒）
         * @return 紧凑格式化时间字符串
         */
        fun formatCompactDuration(durationMs: Long): String {
            if (durationMs <= 0L) return "00s"
            val totalSecs = durationMs / 1000L
            val hours = totalSecs / 3600L
            val mins = (totalSecs % 3600L) / 60L
            val secs = totalSecs % 60L

            return when {
                hours > 0L -> {
                    if (secs > 0L) String.format(Locale.getDefault(), "%02dh%02dm%02ds", hours, mins, secs)
                    else if (mins > 0L) String.format(Locale.getDefault(), "%02dh%02dm", hours, mins)
                    else String.format(Locale.getDefault(), "%02dh", hours)
                }
                mins > 0L -> {
                    if (secs > 0L) String.format(Locale.getDefault(), "%02dm%02ds", mins, secs)
                    else String.format(Locale.getDefault(), "%02dm", mins)
                }
                else -> String.format(Locale.getDefault(), "%02ds", secs)
            }
        }

        /**
         * 将同一个应用在短时间转场（如内部切页动画、子页面跳转，<= 2 秒）内的连续前台活跃区间进行无缝平滑合并。
         * 消除应用内部切页转场过程中产生的短暂微断层，杜绝转场缝隙被误判为未命中或桌面待机。
         *
         * @param intervals 原始应用活跃区间列表
         * @param maxGapMs 允许合并的最大相邻转场间隔（单位：毫秒，默认 2000L）
         * @return 经过平滑合并后的应用活跃区间列表 [List<AppActivityInterval>]
         */
        internal fun mergeAdjacentIntervals(
            intervals: List<AppActivityInterval>,
            maxGapMs: Long = 2000L
        ): List<AppActivityInterval> {
            if (intervals.size <= 1) return intervals
            val sorted = intervals.sortedWith(compareBy({ it.packageName }, { it.startTs }))
            val merged = mutableListOf<AppActivityInterval>()
            var current: AppActivityInterval? = null

            for (interval in sorted) {
                val cur = current
                if (cur == null) {
                    current = interval
                } else if (cur.packageName == interval.packageName && interval.startTs <= cur.endTs + maxGapMs) {
                    // 同一个包名且在转场阈值内，平滑合并
                    current = AppActivityInterval(
                        packageName = cur.packageName,
                        startTs = cur.startTs,
                        endTs = maxOf(cur.endTs, interval.endTs)
                    )
                } else {
                    merged.add(cur)
                    current = interval
                }
            }
            current?.let { merged.add(it) }
            return merged.sortedBy { it.startTs }
        }

        /**
         * 对放电时序采样点序列执行高保真极值锁定与全时间轴均匀抽稀，将总点数控制在目标数量范围内。
         * 专供耗电趋势图表显示使用，统计数据计算功耗的采样点绝不抽稀。
         *
         * 核心算法：
         * 1. 首点（拔电起始点）与尾点（最新点）绝对保留，维持完整放电时间跨度；
         * 2. 优先保留亮灭屏状态切换拐点与前台 App 切换拐点，保留工况突变细节；
         * 3. 核心强化：100% 绝对锁定全周期最高功率波峰、最低功率波谷与显著局部波峰，
         *    彻底杜绝连续刷新时动态时间分桶移动导致的瞬时高功耗峰值（如 25W）被漏采或突变降低；
         * 4. 在其余区间按时间均匀分网格采样，网格内优先选取局部峰值代表点，保证整条时间线各时间段的分辨率完全均等；
         * 5. 纯用于耗电趋势图表 UI 渲染，底层统计数据计算功耗的原始采样点保持完全未抽稀。
         *
         * @param samples 原始放电瞬时采样点列表
         * @param targetCount 抽稀后保留的目标采样点数量（默认 3000）
         * @return 抽稀后的放电采样点列表 [List<PowerDischargePoint>]
         */
        fun downsampleDischargeSamplesUniformly(
            samples: List<PowerDischargePoint>,
            targetCount: Int = 3000
        ): List<PowerDischargePoint> {
            if (samples.size <= targetCount || targetCount <= 2) {
                return samples
            }
            val totalPoints = samples.size
            val startPoint = samples.first()
            val endPoint = samples.last()
            val startTime = startPoint.timestamp
            val endTime = endPoint.timestamp
            val timeSpan = endTime - startTime

            if (timeSpan <= 0L) {
                val step = totalPoints.toDouble() / targetCount
                val sampled = mutableListOf<PowerDischargePoint>()
                for (i in 0 until targetCount) {
                    val idx = (i * step).toInt().coerceIn(0, totalPoints - 1)
                    sampled.add(samples[idx])
                }
                if (sampled.last() != endPoint) sampled.add(endPoint)
                return sampled
            }

            val preservedSet = HashSet<Int>()
            preservedSet.add(0)
            preservedSet.add(totalPoints - 1)

            // 1. 标记所有工况状态跳变点（屏幕亮灭切换、前台 App 切换）
            for (i in 0 until totalPoints - 1) {
                val curr = samples[i]
                val next = samples[i + 1]
                if (curr.isScreenOn != next.isScreenOn || curr.packageName != next.packageName) {
                    preservedSet.add(i)
                    preservedSet.add(i + 1)
                }
            }

            // 2. 核心保障：锁定全局最高功率波峰与最低功率波谷，杜绝任何峰值丢失
            val globalMaxIdx = samples.indices.maxByOrNull { samples[it].powerWatts }
            if (globalMaxIdx != null) preservedSet.add(globalMaxIdx)
            val globalMinIdx = samples.indices.minByOrNull { samples[it].powerWatts }
            if (globalMinIdx != null) preservedSet.add(globalMinIdx)

            // 收集所有局部波峰与波谷
            val localPeaks = mutableListOf<Int>()
            val localValleys = mutableListOf<Int>()
            for (i in 1 until totalPoints - 1) {
                val pPrev = samples[i - 1].powerWatts
                val pCurr = samples[i].powerWatts
                val pNext = samples[i + 1].powerWatts
                if (pCurr > pPrev && pCurr >= pNext) {
                    localPeaks.add(i)
                } else if (pCurr < pPrev && pCurr <= pNext) {
                    localValleys.add(i)
                }
            }
            localPeaks.sortByDescending { samples[it].powerWatts }
            localValleys.sortBy { samples[it].powerWatts }

            // 优先收录前 25% 目标配额的显著大波峰与极低波谷，保证瞬时大负荷尖峰绝对稳定存在
            val maxPeaksToAdd = minOf(targetCount / 4, (targetCount - preservedSet.size).coerceAtLeast(0) / 2)
            var peaksAdded = 0
            for (idx in localPeaks) {
                if (preservedSet.size >= targetCount || peaksAdded >= maxPeaksToAdd) break
                if (preservedSet.add(idx)) {
                    peaksAdded++
                }
            }
            val maxValleysToAdd = minOf(targetCount / 8, (targetCount - preservedSet.size).coerceAtLeast(0) / 4)
            var valleysAdded = 0
            for (idx in localValleys) {
                if (preservedSet.size >= targetCount || valleysAdded >= maxValleysToAdd) break
                if (preservedSet.add(idx)) {
                    valleysAdded++
                }
            }

            if (preservedSet.size >= targetCount) {
                val sortedIndices = preservedSet.sorted()
                return sortedIndices.map { samples[it] }
            }

            // 3. 在剩余区间按时间均匀分网格填充，优先选择网格内功率最大的代表点（波峰优先）
            val numSlots = targetCount - preservedSet.size
            val slotDuration = timeSpan.toDouble() / (numSlots + 1)
            var searchIdx = 0
            for (s in 1..numSlots) {
                val targetTs = startTime + (s * slotDuration).toLong()
                while (searchIdx < totalPoints - 1 && samples[searchIdx + 1].timestamp <= targetTs) {
                    searchIdx++
                }
                // 在 targetTs 邻域窗口内探测局部功率最大值点
                val windowStartIdx = (searchIdx - 2).coerceAtLeast(0)
                val windowEndIdx = (searchIdx + 2).coerceAtMost(totalPoints - 1)
                var bestIdx = searchIdx
                var bestWatts = -Float.MAX_VALUE
                for (cand in windowStartIdx..windowEndIdx) {
                    if (samples[cand].powerWatts > bestWatts) {
                        bestWatts = samples[cand].powerWatts
                        bestIdx = cand
                    }
                }
                if (!preservedSet.contains(bestIdx)) {
                    preservedSet.add(bestIdx)
                } else {
                    val fallback = if (searchIdx < totalPoints - 1) {
                        val diff1 = Math.abs(samples[searchIdx].timestamp - targetTs)
                        val diff2 = Math.abs(samples[searchIdx + 1].timestamp - targetTs)
                        if (diff1 <= diff2) searchIdx else searchIdx + 1
                    } else {
                        searchIdx
                    }
                    if (!preservedSet.contains(fallback)) {
                        preservedSet.add(fallback)
                    } else {
                        // 寻找邻近可用采样点补充配额
                        for (offset in 1..5) {
                            val candL = (fallback - offset).takeIf { it in 0 until totalPoints && !preservedSet.contains(it) }
                            val candR = (fallback + offset).takeIf { it in 0 until totalPoints && !preservedSet.contains(it) }
                            if (candL != null) { preservedSet.add(candL); break }
                            if (candR != null) { preservedSet.add(candR); break }
                        }
                    }
                }
            }

            val finalIndices = preservedSet.sorted()
            val finalSamples = ArrayList<PowerDischargePoint>(finalIndices.size)
            for (idx in finalIndices) {
                finalSamples.add(samples[idx])
            }
            return finalSamples
        }

        /**
         * 面向数据库持久化与容量/能量物理微积分的“积分守恒型”放电采样点抽稀算法。
         *
         * 与图表展示专用的波峰锁定抽稀 [downsampleDischargeSamplesUniformly] 严格隔离：
         * 1. 无损保留首尾点、亮灭屏切换沿、SOC 跳变沿、`dt > 30s` 断层端点以及首尾有效 `chargeCounterUah` 硬件库仑计锚点；
         * 2. 对高密度连续区间按等数量/时间桶合并为“时间加权均值代表点”（精确均值电流、均值电压与均值功率），
         *    彻底消除波峰抽稀造成的 +40%~+60% 电流与能量积分虚高偏倚。
         *
         * @param samples 原始放电采样点列表
         * @param targetCount 抽稀后的目标最大点数（默认 2400）
         * @return 保持物理积分守恒与关键状态边界的抽稀结果列表 [List<PowerDischargePoint>]
         */
        fun downsampleDischargeSamplesForStorage(
            samples: List<PowerDischargePoint>,
            targetCount: Int = 2400
        ): List<PowerDischargePoint> {
            if (samples.size <= targetCount || targetCount < 2) {
                return samples
            }
            val n = samples.size
            val primaryAnchorSet = java.util.TreeSet<Int>()
            val secondaryAnchorSet = java.util.TreeSet<Int>()
            primaryAnchorSet.add(0)
            primaryAnchorSet.add(n - 1)

            // 保留首个与最后一个有效硬件库仑计读数所在锚点
            val firstCounterIdx = samples.indexOfFirst { (it.chargeCounterUah ?: 0L) > 0L }
            val lastCounterIdx = samples.indexOfLast { (it.chargeCounterUah ?: 0L) > 0L }
            if (firstCounterIdx >= 0) primaryAnchorSet.add(firstCounterIdx)
            if (lastCounterIdx >= 0) primaryAnchorSet.add(lastCounterIdx)

            // 标记关键状态切换、SOC 整数跳变（一级锚点）以及来源切换、长间隔断层（二级锚点）
            for (i in 0 until n - 1) {
                val curr = samples[i]
                val next = samples[i + 1]
                val gapMs = next.timestamp - curr.timestamp
                if (curr.isScreenOn != next.isScreenOn || curr.batteryLevel != next.batteryLevel) {
                    primaryAnchorSet.add(i)
                    primaryAnchorSet.add(i + 1)
                } else if (curr.provenance != next.provenance || gapMs > 30_000L) {
                    secondaryAnchorSet.add(i)
                    secondaryAnchorSet.add(i + 1)
                }
            }

            val anchorSet = java.util.TreeSet<Int>(primaryAnchorSet).apply { addAll(secondaryAnchorSet) }

            // 若关键锚点本身已超出目标数量上限，优先保全部一级锚点（头尾、库仑计边界、亮灭屏切换、SOC 整数跳变），再均匀补充二级锚点
            if (anchorSet.size >= targetCount) {
                if (primaryAnchorSet.size < targetCount) {
                    val merged = java.util.TreeSet<Int>(primaryAnchorSet)
                    val remainingSecondary = secondaryAnchorSet.filter { it !in primaryAnchorSet }
                    val secBudget = targetCount - primaryAnchorSet.size
                    if (remainingSecondary.isNotEmpty() && secBudget > 0) {
                        val step = remainingSecondary.size.toDouble() / secBudget.toDouble()
                        for (k in 0 until secBudget) {
                            val sIdx = (k * step).toInt().coerceIn(0, remainingSecondary.size - 1)
                            merged.add(remainingSecondary[sIdx])
                        }
                    }
                    return merged.map { samples[it] }
                }
                val anchors = primaryAnchorSet.toList()
                val step = (anchors.size - 1).toDouble() / (targetCount - 1).toDouble()
                val out = ArrayList<PowerDischargePoint>(targetCount)
                var lastAddedIdx = -1
                for (k in 0 until targetCount) {
                    val idx = anchors[(k * step).toInt().coerceIn(0, anchors.size - 1)]
                    if (idx != lastAddedIdx) {
                        out.add(samples[idx])
                        lastAddedIdx = idx
                    }
                }
                return out
            }

            val anchors = anchorSet.toList()
            val remainingBudget = (targetCount - anchors.size).coerceAtLeast(0)
            val gapCount = anchors.size - 1
            if (gapCount <= 0 || remainingBudget == 0) {
                return anchors.map { samples[it] }
            }

            // 统计各锚点间隙的内部点数，按比例 + 最大余数分配合并桶数量，防止长亮屏段因整数截断获 0 桶
            val innerCounts = IntArray(gapCount)
            var totalInteriorPoints = 0
            for (k in 0 until gapCount) {
                val spanCount = (anchors[k + 1] - anchors[k] - 1).coerceAtLeast(0)
                innerCounts[k] = spanCount
                totalInteriorPoints += spanCount
            }
            if (totalInteriorPoints <= 0) {
                return anchors.map { samples[it] }
            }

            val allocated = IntArray(gapCount)
            val remainders = DoubleArray(gapCount)
            var usedBudget = 0
            for (k in 0 until gapCount) {
                val inner = innerCounts[k]
                if (inner <= 0) continue
                val exact = (remainingBudget.toDouble() * inner) / totalInteriorPoints.toDouble()
                val base = exact.toInt().coerceIn(0, inner)
                allocated[k] = base
                remainders[k] = exact - base
                usedBudget += base
            }

            var leftover = (remainingBudget - usedBudget).coerceAtLeast(0)
            if (leftover > 0) {
                // 第一轮：优先为完全零桶的超长连续亮屏同质段（>50s）补齐至少 1 个均值桶
                val starvedScreenOnGaps = (0 until gapCount)
                    .filter { k ->
                        innerCounts[k] > 0 &&
                            allocated[k] == 0 &&
                            samples[anchors[k]].isScreenOn &&
                            samples[anchors[k + 1]].isScreenOn &&
                            (samples[anchors[k + 1]].timestamp - samples[anchors[k]].timestamp) > 50_000L
                    }
                    .sortedByDescending { k -> samples[anchors[k + 1]].timestamp - samples[anchors[k]].timestamp }
                for (k in starvedScreenOnGaps) {
                    if (leftover <= 0) break
                    allocated[k] += 1
                    leftover--
                }

                // 第二轮：若配额仍有富余，继续细分单桶平均间隔仍超过 50s 的连续亮屏同质段，防止超过 60s 断层门限被学习器切碎
                while (leftover > 0) {
                    var worstGapIdx = -1
                    var worstSubIntervalMs = 50_000L
                    for (k in 0 until gapCount) {
                        if (allocated[k] >= innerCounts[k]) continue
                        if (!samples[anchors[k]].isScreenOn || !samples[anchors[k + 1]].isScreenOn) continue
                        val gapMs = samples[anchors[k + 1]].timestamp - samples[anchors[k]].timestamp
                        val currentSubIntervalMs = gapMs / (allocated[k] + 1)
                        if (currentSubIntervalMs > worstSubIntervalMs) {
                            worstSubIntervalMs = currentSubIntervalMs
                            worstGapIdx = k
                        }
                    }
                    if (worstGapIdx < 0) break
                    allocated[worstGapIdx] += 1
                    leftover--
                }

                if (leftover > 0) {
                    val remainderOrder = (0 until gapCount)
                        .filter { k -> allocated[k] < innerCounts[k] }
                        .sortedByDescending { k -> remainders[k] }
                    for (k in remainderOrder) {
                        if (leftover <= 0) break
                        allocated[k] += 1
                        leftover--
                    }
                }
            }

            val result = ArrayList<PowerDischargePoint>(targetCount)
            for (k in 0 until anchors.size) {
                val anchorIdx = anchors[k]
                result.add(samples[anchorIdx])
                if (k == anchors.size - 1) break

                val innerCount = innerCounts[k]
                val allocatedBuckets = allocated[k]
                if (innerCount <= 0 || allocatedBuckets <= 0) continue

                val startInner = anchorIdx + 1
                val endInner = anchors[k + 1] - 1
                for (b in 0 until allocatedBuckets) {
                    val bStart = startInner + ((b.toLong() * innerCount) / allocatedBuckets).toInt()
                    val bEnd = (startInner + (((b + 1).toLong() * innerCount) / allocatedBuckets).toInt() - 1)
                        .coerceIn(bStart, endInner)
                    result.add(buildAverageBucketPoint(samples, bStart, bEnd))
                }
            }
            return result
        }

        /**
         * 将连续同质子桶 `[startIdx .. endIdx]` 内的采样点合成为一个时间加权均值代表点，
         * 保证电荷与能量梯形积分在抽稀前后严格无偏守恒。
         *
         * @param samples 原始采样点序列
         * @param startIdx 桶起始索引（含）
         * @param endIdx 桶结束索引（含）
         * @return 积分守恒型代表点 [PowerDischargePoint]
         */
        private fun buildAverageBucketPoint(
            samples: List<PowerDischargePoint>,
            startIdx: Int,
            endIdx: Int
        ): PowerDischargePoint {
            if (startIdx >= endIdx) return samples[startIdx]
            val midIdx = (startIdx + endIdx) / 2
            val template = samples[midIdx]

            var weightSum = 0.0
            var curMaWeighted = 0.0
            var curMaWeightSum = 0.0
            var voltWeighted = 0.0
            var tempWeighted = 0.0
            var powerWeighted = 0.0

            for (i in startIdx..endIdx) {
                val s = samples[i]
                val leftDt = if (i > 0) (s.timestamp - samples[i - 1].timestamp).coerceIn(1L, 60_000L) else 0L
                val rightDt = if (i < samples.size - 1) (samples[i + 1].timestamp - s.timestamp).coerceIn(1L, 60_000L) else 0L
                val w = when {
                    leftDt > 0L && rightDt > 0L -> (leftDt + rightDt) / 2.0
                    leftDt > 0L -> leftDt.toDouble()
                    rightDt > 0L -> rightDt.toDouble()
                    else -> 1.0
                }

                weightSum += w
                voltWeighted += s.voltageVolts * w
                tempWeighted += s.temperature * w
                powerWeighted += s.powerWatts * w
                val ma = s.dischargeCurrentMa
                if (ma != null && ma.isFinite() && ma > 0.0) {
                    curMaWeighted += ma * w
                    curMaWeightSum += w
                }
            }

            val meanVolt = if (weightSum > 0.0) (voltWeighted / weightSum).toFloat() else template.voltageVolts
            val meanTemp = if (weightSum > 0.0) (tempWeighted / weightSum).toFloat() else template.temperature
            val meanPower = if (weightSum > 0.0) (powerWeighted / weightSum).toFloat() else template.powerWatts
            val meanCurMa = if (curMaWeightSum > 0.0 && curMaWeightSum >= weightSum * 0.5) {
                curMaWeighted / curMaWeightSum
            } else {
                template.dischargeCurrentMa
            }
            val meanCurUa = meanCurMa?.let { ma ->
                val rawSign = if ((template.batteryCurrentUa ?: -1) < 0) -1 else 1
                (ma * 1000.0 * rawSign).toInt()
            } ?: template.batteryCurrentUa

            return template.copy(
                voltageVolts = meanVolt,
                temperature = meanTemp,
                powerWatts = meanPower,
                dischargeCurrentMa = meanCurMa,
                batteryCurrentUa = meanCurUa
            )
        }
    }

    private val prefs = context.getSharedPreferences("power_stats_prefs", Context.MODE_PRIVATE)
    private val shizukuParser = ShizukuBatteryStatsParser(context)
    private val networkStatsHelper = NetworkStatsHelper(context)
    private val rollingDischargeBuffer = com.battery.analysis.domain.estimator.RollingDischargeBuffer.getInstance(context)

    // 标记当前放电周期（lastUnplugTime）是否已归档持久化，杜绝并发广播与进程重启重复插入
    @Volatile
    private var lastArchivedUnplugTime: Long = prefs.getLong("pref_last_archived_unplug_time", 0L)

    /**
     * 放电期间实时时序温度采样点列表（时间戳 -> 摄氏度）。
     * 用于在普通模式或 dumpsys history 缺损时，为各 App 精准匹配前台活跃期间的真实平均与最高温度。
     */
    private val dischargeTempPoints = mutableListOf<Pair<Long, Float>>()

    /**
     * 放电期间秒级瞬时采样点列表。
     * 记录放电过程中的每一个瞬时物理采样点：时间戳、电量、瞬时真实电压、瞬时真实温度、瞬时放电功耗、亮息屏状态。
     * 仅供前端图表渲染使用，做平滑均匀抽稀。
     */
    private val dischargeRealtimeSamples = mutableListOf<PowerDischargePoint>()

    /**
     * 放电全周期物理能量常驻累加器数据类。
     * 严格按硬件瞬时采样时间切片实时累加物理能耗，绝不参与折线图抽稀，永久保留自拔电以来的真实微积分能量。
     *
     * @property screenOnJoules 亮屏期间累加物理消耗总能量（单位：焦耳 J）
     * @property screenOffJoules 息屏期间累加物理消耗总能量（单位：焦耳 J）
     * @property screenOnDurationMs 亮屏期间累加采样实际有效时长（单位：毫秒）
     * @property screenOffDurationMs 息屏期间累加采样实际有效时长（单位：毫秒）
     * @property lastSampleTs 上一次采样的绝对物理时间戳（毫秒）
     * @property lastSampleWatts 上一次采样测得的瞬时放电功率（瓦特 W）
     * @property lastSampleScreenOn 上一次采样时的屏幕亮灭状态
     * @property lastSampleTemp 上一次采样测得的瞬时电池温度（摄氏度 ℃）
     */
    data class RealtimeDischargeAccumulator(
        var screenOnJoules: Double = 0.0,
        var screenOffJoules: Double = 0.0,
        var screenOnDurationMs: Long = 0L,
        var screenOffDurationMs: Long = 0L,
        var lastSampleTs: Long = 0L,
        var lastSampleWatts: Float = 0f,
        var lastSampleScreenOn: Boolean = true,
        var lastSampleTemp: Float = 25f
    )

    /**
     * 单应用前台独占运行即时能耗与温度累加器数据类。
     * 在前台屏幕交互采样瞬间就地累加，杜绝事后在抽稀点表上微积分导致历史数据丢失。
     *
     * @property packageName 应用包名
     * @property energyJoules 前台运行期间累加的物理能量（单位：焦耳 J）
     * @property durationMs 前台运行期间累加的有效采样时长（单位：毫秒）
     * @property tempWeightSum 运行期间加权温度积分总和（单位：℃ * ms）
     * @property maxTempCelsius 运行期间测得的最高电池温度（单位：摄氏度 ℃）
     */
    data class AppRealtimeEnergyAccumulator(
        val packageName: String,
        var energyJoules: Double = 0.0,
        var durationMs: Long = 0L,
        var tempWeightSum: Double = 0.0,
        var maxTempCelsius: Float = 0f
    )

    /**
     * 放电全周期常驻物理能量累加器实例。
     */
    private val dischargeAccumulator = RealtimeDischargeAccumulator()

    /**
     * 各应用前台独占运行即时物理能耗与温度映射表（包名 -> 累加器）。
     */
    private val appRealtimeEnergyMap = mutableMapOf<String, AppRealtimeEnergyAccumulator>()

    /** 本地放电周期内累加的息屏唤醒时长（毫秒） */
    @Volatile
    private var localScreenOffAwakeDurationMs: Long = 0L

    /** 本地放电周期内累加的息屏深度睡眠时长（毫秒） */
    @Volatile
    private var localScreenOffDeepSleepDurationMs: Long = 0L

    /** 本地放电周期内累加的息屏唤醒发生次数 */
    @Volatile
    private var localScreenOffAwakeCount: Int = 0

    /** 本地放电周期内累加的进入深度休眠次数 */
    @Volatile
    private var localScreenOffDeepSleepCount: Int = 0

    /** 本地放电周期内通过首尾硬件库仑计快照差分累加的真实息屏物理放电电荷（毫安时 mAh） */
    @Volatile
    private var localScreenOffHwDrainMah: Float = 0f

    /** 本地放电周期内通过首尾硬件库仑计与动态平均端电压积分累加的真实息屏物理放电能量（瓦时 Wh） */
    @Volatile
    private var localScreenOffHwEnergyWh: Float = 0f

    /** 系统广播上报的最新进入 Doze 深度休眠的真实物理时钟时间戳（毫秒） */
    @Volatile
    private var lastDeviceIdleEntryRealtime: Long = 0L

    /** 当前放电周期内已确认的有效息屏物理放电能量下限（瓦时 Wh），防止界面刷新时因采样点波动或未来亮屏使用导致历史息屏能量倒退 */
    @Volatile
    private var confirmedScreenOffEnergyWh: Float = 0f

    /** 当前放电周期内已确认有效息屏能量对应的息屏时长（毫秒 ms） */
    @Volatile
    private var confirmedScreenOffDurationMs: Long = 0L

    /** 系统底层 dumpsys 上一次确认步进的基准息屏放电能量（瓦时 Wh） */
    @Volatile
    private var lastKernelOffEnergyWh: Float = 0f

    /** 系统底层 dumpsys 上一次确认步进发生时的息屏时长快照（毫秒 ms） */
    @Volatile
    private var lastKernelOffDurationMs: Long = 0L

    /** 当前放电周期内已确认的有效深度睡眠物理放电能量下限（瓦时 Wh），防止界面刷新时因底噪重估导致历史深睡能量倒退缩水 */
    @Volatile
    private var confirmedDeepSleepEnergyWh: Float = 0f

    /** 当前放电周期内已确认有效深度睡眠能量对应的深睡时长（毫秒 ms） */
    @Volatile
    private var confirmedDeepSleepDurationMs: Long = 0L

    /** 当前放电周期内已确认的有效息屏唤醒物理放电能量下限（瓦时 Wh），防止界面刷新时唤醒能量非物理倒退 */
    @Volatile
    private var confirmedAwakeEnergyWh: Float = 0f

    /** 当前放电周期内已确认有效息屏唤醒能量对应的唤醒时长（毫秒 ms） */
    @Volatile
    private var confirmedAwakeDurationMs: Long = 0L

    /** 系统底层 dumpsys 上一次确认步进的基准深度睡眠放电量快照（毫安时 mAh） */
    @Volatile
    private var lastKernelSleepDrainMah: Float = 0f

    /** 系统底层 dumpsys 上一次确认步进的基准唤醒放电量快照（毫安时 mAh） */
    @Volatile
    private var lastKernelAwakeDrainMah: Float = 0f

    /**
     * 放电采样点与物理能量累加器是否已从本地持久化存储（或运行中草稿）完成恢复加载的状态标记。
     */
    @Volatile
    private var isDischargeSamplesLoaded: Boolean = false

    init {
        instance = this
        ensureDischargeSamplesLoaded()
    }

    /**
     * 确保当前放电周期的秒级瞬时采样点、物理能量累加器及温度采样点已完整从持久化介质恢复加载至内存。
     * 若尚未加载，则触发加载；若已加载，则直接返回。
     * 具备双重检查锁定，保证多线程安全与幂等性。
     */
    @Synchronized
    fun ensureDischargeSamplesLoaded() {
        if (isDischargeSamplesLoaded) return
        loadDischargeSamplesFromPrefs()
        isDischargeSamplesLoaded = true
    }

    /**
     * 记录一次息屏区间的唤醒与深度睡眠时长增量，以及首尾硬件芯片库仑计差分计算出的物理电荷与动态电压能量。
     * 由 BatteryMonitorService 在屏幕点亮瞬间差分 SystemClock.elapsedRealtime 与 uptimeMillis 触发上报。
     *
     * @param screenOffRealtimeMs 本次息屏实际物理总耗时（毫秒）
     * @param screenOffAwakeMs 本次息屏期间 CPU 处于唤醒活跃状态的耗时（毫秒）
     * @param deepSleepMs 本次息屏期间系统处于深度休眠挂起状态的耗时（毫秒）
     * @param hwDrainMah 本次息屏期间芯片硬件库仑计差分实测放电量（毫安时 mAh，若无法获取为 0f）
     * @param hwEnergyWh 本次息屏期间结合首尾动态平均电压计算出的物理能量（瓦时 Wh，若无法获取为 0f）
     * @param deviceIdleEntryRealtime 系统广播上报的进入 Doze 深度休眠时的 elapsedRealtime（毫秒，若无则为 0L）
     */
    fun recordScreenOffSleepInterval(
        screenOffRealtimeMs: Long,
        screenOffAwakeMs: Long,
        deepSleepMs: Long,
        hwDrainMah: Float = 0f,
        hwEnergyWh: Float = 0f,
        deviceIdleEntryRealtime: Long = 0L
    ) {
        if (screenOffRealtimeMs > 0L) {
            if (deviceIdleEntryRealtime > 0L) {
                this.lastDeviceIdleEntryRealtime = deviceIdleEntryRealtime
            }
            ensureDischargeSamplesLoaded()
            localScreenOffAwakeDurationMs += screenOffAwakeMs
            localScreenOffDeepSleepDurationMs += deepSleepMs
            if (screenOffAwakeMs > 0L) {
                localScreenOffAwakeCount++
            }
            if (deepSleepMs > 0L) {
                localScreenOffDeepSleepCount++
            }
            if (hwDrainMah > 0f) {
                localScreenOffHwDrainMah += hwDrainMah
            }
            if (hwEnergyWh > 0f) {
                localScreenOffHwEnergyWh += hwEnergyWh
            }
            saveDischargeSamplesToPrefsAsync()
        }
    }

    /**
     * 获取当前放电周期内通过首尾硬件库仑计差分累加的息屏放电量（毫安时 mAh）。
     *
     * @return 息屏放电量（毫安时 mAh）
     */
    fun getLocalScreenOffHwDrainMah(): Float {
        ensureDischargeSamplesLoaded()
        return localScreenOffHwDrainMah
    }

    /**
     * 获取当前放电周期内通过首尾硬件库仑计与动态端电压积分累加的息屏能量（瓦时 Wh）。
     *
     * @return 息屏能量（瓦时 Wh）
     */
    fun getLocalScreenOffHwEnergyWh(): Float {
        ensureDischargeSamplesLoaded()
        return localScreenOffHwEnergyWh
    }

    /**
     * 异步后台 I/O 线程池，用于执行大采样点序列的持久化存储，杜绝主线程与轮询线程阻塞。
     */
    private val diskIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * 未持久化采样点脏数据计数器。
     */
    @Volatile
    private var unsavedDischargeSamplesCount = 0

    /**
     * 上一次放电瞬时采样点持久化落盘的时间戳（毫秒）。
     */
    @Volatile
    private var lastDischargeSaveTimeMs = 0L

    /**
     * 当前正在进行的放电会话唯一标识 ID（对齐拔电时刻时间戳毫秒值）。
     * 为 0L 表示当前不在放电状态或会话未初始化。
     */
    @Volatile
    private var currentDischargeSessionId: Long = 0L

    /**
     * 上一次成功执行放电 Checkpoint 检查点落盘的时间戳（毫秒）。
     */
    @Volatile
    private var lastDischargeCheckpointTime: Long = 0L

    /**
     * 上一次成功执行放电 Checkpoint 检查点落盘时的电池电量百分比。
     */
    @Volatile
    private var lastDischargeCheckpointLevel: Int = -1

    /**
     * 当前放电会话在放电过程中已完成增量学习的 5% SOC 区间集合，防止重复学习。
     */
    private val currentSessionLearnedBins = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    @Volatile
    private var sessionLearnedBinsLoadedSessionId: Long = 0L

    /**
     * 确保已加载指定会话已完成增量学习的区间集合。
     *
     * @param sessionId 放电会话 ID（通常为拔电时间戳）
     */
    private fun ensureSessionLearnedBinsLoaded(sessionId: Long) {
        if (sessionId <= 0L) return
        if (sessionLearnedBinsLoadedSessionId == sessionId) return
        synchronized(currentSessionLearnedBins) {
            if (sessionLearnedBinsLoadedSessionId == sessionId) return
            currentSessionLearnedBins.clear()
            val savedStr = prefs.getString("pref_learned_bins_$sessionId", null)
            if (!savedStr.isNullOrBlank()) {
                savedStr.split(",").mapNotNull { it.trim().toIntOrNull() }.forEach {
                    currentSessionLearnedBins.add(it)
                }
            }
            sessionLearnedBinsLoadedSessionId = sessionId
        }
    }

    /**
     * 将当前会话已学习的区间集合持久化至本地轻量存储。
     *
     * @param sessionId 放电会话 ID
     */
    private fun saveSessionLearnedBinsToPrefs(sessionId: Long) {
        if (sessionId <= 0L) return
        val str = synchronized(currentSessionLearnedBins) {
            currentSessionLearnedBins.joinToString(",")
        }
        prefs.edit().putString("pref_learned_bins_$sessionId", str).apply()
    }

    /**
     * 清理指定会话的已学习区间记录。
     *
     * @param sessionId 放电会话 ID
     */
    private fun clearSessionLearnedBins(sessionId: Long) {
        synchronized(currentSessionLearnedBins) {
            currentSessionLearnedBins.clear()
            sessionLearnedBinsLoadedSessionId = 0L
        }
        if (sessionId > 0L) {
            prefs.edit().remove("pref_learned_bins_$sessionId").apply()
        }
    }

    /**
     * 重置放电能量学习模型，清空所有 20 个 SOC 区间已学习的数据、当前放电会话锁定区间以及持久化缓存。
     */
    fun resetSocEnergyCurve() {
        val sessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId else getLastUnplugTime()
        clearSessionLearnedBins(sessionId)
        synchronized(currentSessionLearnedBins) {
            currentSessionLearnedBins.clear()
            sessionLearnedBinsLoadedSessionId = 0L
        }
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("pref_learned_bins_") }.forEach {
            editor.remove(it)
        }
        editor.apply()
        com.battery.analysis.domain.estimator.SocEnergyCurveLearner.getInstance(context).resetCurve()
        cachedDischargeEnergyOverview = null
        BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
    }

    /**
     * 获取当前配置的放电自学习有效数据掉电跨度百分比门限（默认 15%）。
     *
     * @return 当前设定的放电单次周期有效数据百分比门限数值
     */
    fun getDischargeSocSpanThreshold(): Int {
        return prefs.getInt(PREF_KEY_DISCHARGE_SOC_THRESHOLD, DEFAULT_DISCHARGE_SOC_THRESHOLD)
    }

    /**
     * 设置放电自学习有效数据掉电跨度百分比门限（范围 10% ~ 100%）。
     * 将配置持久化至本地 SharedPreferences，并清空全景模型概览缓存，
     * 异步触发全量容量估算与放电能量模型刷新，彻底避免阻塞主线程 UI。
     *
     * @param thresholdPercent 目标百分比门限
     */
    fun setDischargeSocSpanThreshold(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(10, 100)
        prefs.edit().putInt(PREF_KEY_DISCHARGE_SOC_THRESHOLD, clamped).apply()
        cachedDischargeEnergyOverview = null
        BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
    }

    /**
     * 获取当前配置的放电自学习最新有效数据条数时效窗口（默认 10 条，0 为全部）。
     *
     * @return 当前时效窗口允许的最大样本条数（0 表示不限）
     */
    fun getDischargeSampleCountLimit(): Int {
        return prefs.getInt(PREF_KEY_DISCHARGE_SAMPLE_COUNT_LIMIT, DEFAULT_DISCHARGE_SAMPLE_COUNT_LIMIT)
    }

    /**
     * 设置放电自学习最新有效数据条数时效窗口（0 为全部，其余为正整数如 3, 5, 10, 15, 20, 30）。
     * 将配置持久化至本地 SharedPreferences，并清空全景模型概览缓存，
     * 异步触发全量容量估算与放电能量模型刷新，彻底避免阻塞主线程 UI。
     *
     * @param limit 目标条数
     */
    fun setDischargeSampleCountLimit(limit: Int) {
        val safeVal = if (limit <= 0) 0 else limit
        prefs.edit().putInt(PREF_KEY_DISCHARGE_SAMPLE_COUNT_LIMIT, safeVal).apply()
        cachedDischargeEnergyOverview = null
        BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
    }

    /**
     * 自动回溯同步历史放电记录至放电能量自学习模型（仅在首次启动或配置变更时执行一次）。
     */
    fun syncHistoricalDischargeRecordsIfNeeded() {
        val syncedVer = prefs.getInt("pref_historical_discharge_synced_version", 0)
        if (syncedVer < 1) {
            try {
                recalculateDischargeEnergyModel()
                prefs.edit().putInt("pref_historical_discharge_synced_version", 1).apply()
            } catch (_: Exception) {}
        }
    }

    /**
     * 基于用户配置的双重条件（单次放电周期百分比门限 + 最新有效数据条数时效窗口），
     * 实时过滤历史放电账本与当前在途会话，即时重算放电能量模型（满充能量 Wh、等效容量 mAh、健康度与 20 段 Bin 样本分布）。
     *
     * @param thresholdPercent 自定义指定的放电掉电跨度门限（默认读取本地设置）
     * @param countLimit 自定义指定的最新有效数据条数（默认读取本地设置，0 为不限/全部）
     * @return 即时重算后的三源能量对比看板实体 [EnergyComparisonOverview]
     */
    @Synchronized
    fun recalculateDischargeEnergyModel(
        thresholdPercent: Int? = null,
        countLimit: Int? = null
    ): com.battery.analysis.domain.estimator.model.EnergyComparisonOverview {
        val targetThreshold = thresholdPercent ?: getDischargeSocSpanThreshold()
        val targetLimit = countLimit ?: getDischargeSampleCountLimit()
        val minRequiredThreshold = if (targetThreshold >= 100) 98 else targetThreshold

        val dbHelper = PowerUsageDbHelper.getInstance(context)
        val allRecords = dbHelper.getAllRecords()

        val curStatus = getCurrentBatteryStatus()
        val isDischarging = !curStatus.isCharging

        val (fccMah, _) = getEffectiveDeviceCapacityWithSource()
        val capacityResult = com.battery.analysis.manager.BatteryCapacityManager.getInstance(context).capacityState.value
        val designMah = capacityResult?.designCapacityMah
        val learner = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.getInstance(context)

        // 1. 评估当前在途放电是否满足纯亮屏学习条件（In-flight Pure Screen-On Qualification）
        // 纯亮屏第一性原理：仅吸收连续亮屏物理微积分做功与真实走过的 SOC 跨度，息屏待机状态彻底隔离
        ensureDischargeSamplesLoaded()
        val inFlightPoints = dischargeRealtimeSamples
        var inFlightTotalWh: Float? = null
        var inFlightTotalDrop: Float? = null
        var inFlightStartSoc: Float? = null
        var inFlightEndSoc: Float? = null

        var inFlightValidationResult: com.battery.analysis.domain.estimator.DischargeSessionValidator.ValidationResult? = null
        var inFlightFullWh: Double? = null
        var isInFlightQualified = false
        var inFlightSessionItem: com.battery.analysis.domain.estimator.model.QualifiedScreenOnSession? = null

        val hasInFlightSamples = isDischarging && inFlightPoints.size >= 2
        if (hasInFlightSamples) {
            val inFlightPowerSamples = inFlightPoints.map { pt ->
                com.battery.analysis.domain.estimator.model.PowerSample(
                    timestampMs = pt.timestamp,
                    voltageVolts = pt.voltageVolts,
                    powerWatts = pt.powerWatts,
                    batteryLevelPercent = pt.batteryLevel.toFloat(),
                    state = if (pt.isScreenOn) com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_ON else com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_OFF,
                    temperatureCelsius = pt.temperature
                )
            }
            val inFlightIntegration = com.battery.analysis.domain.estimator.DischargeEnergyIntegrator.integrateDischargeSession(inFlightPowerSamples)
            val inFlightSessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId.toString() else "inflight_${System.currentTimeMillis()}"
            val isDualCell = com.battery.analysis.manager.CurrentCalibrationManager.isDualCellEnabled(context)
            val inFlightValidation = com.battery.analysis.domain.estimator.DischargeSessionValidator.validateDischargeSession(
                integrationResult = inFlightIntegration,
                sessionId = inFlightSessionId,
                effectiveCapacityMah = fccMah.toDouble(),
                isDualCell = isDualCell
            )
            inFlightValidationResult = inFlightValidation

            val currentDischargeEnergy = inFlightIntegration.totalIntegratedEnergyWh.toFloat()
            val currentDischargeChargeMah = inFlightIntegration.totalIntegratedChargeMah
            val sessionDischargeDepth = kotlin.math.abs((inFlightPoints.firstOrNull()?.batteryLevel ?: curStatus.levelPercent) - curStatus.levelPercent).toFloat()
            val inFlightTotalChargeMah = inFlightIntegration.totalSessionChargeMah
            val inFlightSessionEnergyWh = inFlightIntegration.totalSessionEnergyWh.toFloat()

            // 纯亮屏第一性原理分母重构：遵循物理电荷与能量守恒定律，彻底根除因 Android 1% 整数量化导致跨灭屏掉电被吞噬的问题
            val rawDropPercent = inFlightIntegration.binDeltas.values.sumOf { it.coveredSocSpan.toDouble() }.toFloat()
            val continuousScreenOnDrop = if (inFlightTotalChargeMah > 0.0 && currentDischargeChargeMah > 0.0 && sessionDischargeDepth > 0f) {
                (sessionDischargeDepth * (currentDischargeChargeMah / inFlightTotalChargeMah)).toFloat()
            } else if (inFlightSessionEnergyWh > 0f && currentDischargeEnergy > 0f && sessionDischargeDepth > 0f) {
                (sessionDischargeDepth * (currentDischargeEnergy / inFlightSessionEnergyWh)).toFloat()
            } else {
                rawDropPercent
            }
            val currentDropPercent = maxOf(rawDropPercent, continuousScreenOnDrop)

            val inFlightStart = inFlightPoints.firstOrNull { it.isScreenOn }?.batteryLevel?.toFloat() ?: curStatus.levelPercent.toFloat()
            val inFlightEnd = curStatus.levelPercent.toFloat()

            // 门限判定：当前在途放电整机掉电深度必须达到门限，且纯亮屏部分具备有效做功与代表性掉电跨度
            val minRequiredScreenOnDrop = minOf(minRequiredThreshold * 0.35f, 15.0f)
            isInFlightQualified = isDischarging && sessionDischargeDepth >= minRequiredThreshold && currentDropPercent >= minRequiredScreenOnDrop && currentDischargeEnergy > 0.05f
            if (isInFlightQualified) {
                // 宏微双轨电化学审计统一：提取经电化学校验合格的样本，彻底剔除 100% 满电浮充平台虚增做功
                val validBinIndices = (inFlightValidation.validCompleteSamples + inFlightValidation.partialSamples).map { it.binIndex }.toSet()
                val auditedBinDeltas = inFlightIntegration.binDeltas.filter { it.key in validBinIndices }.values
                val effectiveScreenOnWh = if (auditedBinDeltas.isNotEmpty()) auditedBinDeltas.sumOf { it.energyWh }.toFloat() else currentDischargeEnergy
                val effectiveScreenOnMah = if (auditedBinDeltas.isNotEmpty()) auditedBinDeltas.sumOf { it.chargeMah } else currentDischargeChargeMah
                val auditedRatio = if (currentDischargeEnergy > 0f) (effectiveScreenOnWh / currentDischargeEnergy).coerceIn(0.1f, 1.0f) else 1.0f
                val effectiveDropPercent = currentDropPercent * auditedRatio
                val effectiveShapeWeight = if (auditedBinDeltas.isNotEmpty()) {
                    com.battery.analysis.domain.estimator.model.LearnedSocEnergyCurve.calculateActualShapeWeight(auditedBinDeltas)
                } else {
                    com.battery.analysis.domain.estimator.model.LearnedSocEnergyCurve.calculateActualShapeWeight(inFlightIntegration.binDeltas.values)
                }

                val fullWh = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.calculateAnchoredFullEnergy(
                    dischargeEnergyWh = effectiveScreenOnWh,
                    dropPercent = effectiveDropPercent,
                    startSoc = inFlightStart,
                    endSoc = inFlightEnd
                )
                if (fullWh != null) {
                    inFlightFullWh = fullWh
                    inFlightTotalWh = effectiveScreenOnWh
                    inFlightTotalDrop = effectiveDropPercent
                    inFlightStartSoc = inFlightStart
                    inFlightEndSoc = inFlightEnd
                    inFlightSessionItem = com.battery.analysis.domain.estimator.model.QualifiedScreenOnSession(
                        sessionId = inFlightSessionId,
                        screenOnWh = effectiveScreenOnWh.toDouble(),
                        screenOnChargeMah = effectiveScreenOnMah,
                        startSoc = inFlightStart,
                        endSoc = inFlightEnd,
                        screenOnDropPercent = effectiveDropPercent,
                        theoreticalShapeWeight = effectiveShapeWeight
                    )
                }
            }
        }

        // 2. 纯亮屏前置粗筛与高保真微积分过滤
        // 前置条件：整机净掉电必须不小于门限（纯亮屏掉电必定 <= 整机掉电，毫秒级快速淘汰无关短记录）
        val candidateRecords = allRecords.filter { record ->
            if (!record.isCompleted) return@filter false
            val startLvl = record.getStartBatteryLevel()
            val endLvl = record.levelPercent
            val drop = kotlin.math.abs(startLvl - endLvl)
            drop >= minRequiredThreshold
        }

        // 3. 对历史候选记录逐一进行纯亮屏微积分与电化学审计
        class QualifiedHistoricalRecord(
            val record: com.battery.analysis.model.PowerUsageRecord,
            val validation: com.battery.analysis.domain.estimator.DischargeSessionValidator.ValidationResult,
            val fullWh: Double,
            val screenOnWh: Float,
            val screenOnDrop: Float,
            val sessionItem: com.battery.analysis.domain.estimator.model.QualifiedScreenOnSession
        )

        val qualifiedHistoryList = mutableListOf<QualifiedHistoricalRecord>()
        for (record in candidateRecords) {
            val trendPoints = record.parseTrendPointsList()
            if (trendPoints.size < 2) continue

            val powerSamples = trendPoints.map { pt ->
                com.battery.analysis.domain.estimator.model.PowerSample(
                    timestampMs = pt.timestamp,
                    voltageVolts = pt.voltageVolts,
                    powerWatts = pt.powerWatts,
                    batteryLevelPercent = pt.batteryLevel.toFloat(),
                    state = if (pt.isScreenOn) com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_ON else com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_OFF,
                    temperatureCelsius = pt.temperature
                )
            }
            val integrationResult = com.battery.analysis.domain.estimator.DischargeEnergyIntegrator.integrateDischargeSession(powerSamples)
            if (integrationResult.binDeltas.isEmpty()) continue

            val screenOnWh = integrationResult.totalIntegratedEnergyWh.toFloat()
            val screenOnChargeMah = integrationResult.totalIntegratedChargeMah
            val recordTotalDrop = kotlin.math.abs(record.getStartBatteryLevel() - record.levelPercent).toFloat()
            val totalSessionWh = if (record.totalEnergyWh > 0f) record.totalEnergyWh.toDouble() else integrationResult.totalSessionEnergyWh
            val totalSessionChargeMah = if (integrationResult.totalSessionChargeMah > 0.0) {
                integrationResult.totalSessionChargeMah
            } else if (totalSessionWh > 0.0) {
                (totalSessionWh * 1000.0) / 3.85
            } else 0.0

            // 纯亮屏第一性原理分母重构：遵循物理电荷与能量守恒定律，彻底根除因 Android 1% 整数量化导致跨灭屏掉电被吞噬的问题
            val rawScreenOnDrop = integrationResult.binDeltas.values.sumOf { it.coveredSocSpan.toDouble() }.toFloat()
            val continuousScreenOnDrop = if (totalSessionChargeMah > 0.0 && screenOnChargeMah > 0.0 && recordTotalDrop > 0f) {
                (recordTotalDrop * (screenOnChargeMah / totalSessionChargeMah)).toFloat()
            } else if (totalSessionWh > 0.0 && screenOnWh > 0f && recordTotalDrop > 0f) {
                (recordTotalDrop * (screenOnWh / totalSessionWh)).toFloat()
            } else {
                rawScreenOnDrop
            }
            val screenOnDrop = maxOf(rawScreenOnDrop, continuousScreenOnDrop)

            // 门限语义合理化：整机掉电深度在粗筛已确认满足（drop >= minRequiredThreshold）；
            // 纯亮屏部分核验包含充分且可信的有效亮屏做功与电量跨度，杜绝因夜间正常待机导致深度放电被一票否决
            val minRequiredScreenOnDrop = minOf(minRequiredThreshold * 0.35f, 15.0f)
            if (screenOnDrop >= minRequiredScreenOnDrop && screenOnWh > 0.05f) {
                val isDualCell = com.battery.analysis.manager.CurrentCalibrationManager.isDualCellEnabled(context)
                val validation = com.battery.analysis.domain.estimator.DischargeSessionValidator.validateDischargeSession(
                    integrationResult = integrationResult,
                    sessionId = record.id.toString(),
                    effectiveCapacityMah = fccMah.toDouble(),
                    isDualCell = isDualCell
                )

                // 宏微双轨电化学审计统一：提取经电化学校验合格的样本，彻底剔除 100% 满电浮充平台虚增做功
                val validBinIndices = (validation.validCompleteSamples + validation.partialSamples).map { it.binIndex }.toSet()
                val auditedBinDeltas = integrationResult.binDeltas.filter { it.key in validBinIndices }.values
                val effectiveScreenOnWh = if (auditedBinDeltas.isNotEmpty()) auditedBinDeltas.sumOf { it.energyWh }.toFloat() else screenOnWh
                val effectiveScreenOnMah = if (auditedBinDeltas.isNotEmpty()) auditedBinDeltas.sumOf { it.chargeMah } else screenOnChargeMah
                val auditedRatio = if (screenOnWh > 0f) (effectiveScreenOnWh / screenOnWh).coerceIn(0.1f, 1.0f) else 1.0f
                val effectiveScreenOnDrop = screenOnDrop * auditedRatio
                val effectiveShapeWeight = if (auditedBinDeltas.isNotEmpty()) {
                    com.battery.analysis.domain.estimator.model.LearnedSocEnergyCurve.calculateActualShapeWeight(auditedBinDeltas)
                } else {
                    com.battery.analysis.domain.estimator.model.LearnedSocEnergyCurve.calculateActualShapeWeight(integrationResult.binDeltas.values)
                }

                val onSamples = powerSamples.filter { it.state == com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_ON }
                val startSoc = onSamples.firstOrNull()?.batteryLevelPercent ?: record.getStartBatteryLevel().toFloat()
                val endSoc = onSamples.lastOrNull()?.batteryLevelPercent ?: record.levelPercent.toFloat()

                val fullWh = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.calculateAnchoredFullEnergy(
                    dischargeEnergyWh = effectiveScreenOnWh,
                    dropPercent = effectiveScreenOnDrop,
                    startSoc = startSoc,
                    endSoc = endSoc
                )
                if (fullWh != null) {
                    val sessionItem = com.battery.analysis.domain.estimator.model.QualifiedScreenOnSession(
                        sessionId = record.id.toString(),
                        screenOnWh = effectiveScreenOnWh.toDouble(),
                        screenOnChargeMah = effectiveScreenOnMah,
                        startSoc = startSoc,
                        endSoc = endSoc,
                        screenOnDropPercent = effectiveScreenOnDrop,
                        theoreticalShapeWeight = effectiveShapeWeight
                    )
                    qualifiedHistoryList.add(
                        QualifiedHistoricalRecord(
                            record = record,
                            validation = validation,
                            fullWh = fullWh,
                            screenOnWh = effectiveScreenOnWh,
                            screenOnDrop = effectiveScreenOnDrop,
                            sessionItem = sessionItem
                        )
                    )
                }
            }
        }

        // 4. 按用户配置的时效窗口（滚动条数）截取最新 N 条
        val historyLimit = if (isInFlightQualified && targetLimit > 0) {
            (targetLimit - 1).coerceAtLeast(0)
        } else {
            targetLimit
        }
        val finalHistoryRecords = if (historyLimit > 0) {
            qualifiedHistoryList.take(historyLimit)
        } else if (targetLimit == 0 || !isInFlightQualified) {
            qualifiedHistoryList
        } else {
            emptyList()
        }

        val totalParticipatingCount = finalHistoryRecords.size + (if (isInFlightQualified && inFlightFullWh != null) 1 else 0)

        // 5. 微观轨与宏观轨：从全新空模型开始，依序吸收合格历史记录（时间正序）
        var dynamicCurve = com.battery.analysis.domain.estimator.model.LearnedSocEnergyCurve.createEmpty()
        val macroFullWhList = mutableListOf<Double>()
        val allQualifiedSessions = mutableListOf<com.battery.analysis.domain.estimator.model.QualifiedScreenOnSession>()

        for (item in finalHistoryRecords.reversed()) {
            if (item.validation.validCompleteSamples.isNotEmpty()) {
                dynamicCurve = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.updateCurveWithSamples(
                    currentCurve = dynamicCurve,
                    samples = item.validation.validCompleteSamples,
                    updateTimestamp = item.record.id,
                    incrementSessionCount = true
                )
            }
            macroFullWhList.add(item.fullWh)
            allQualifiedSessions.add(item.sessionItem)
        }

        // 核心守卫：当前在途放电只有在真正满足设定门限（如纯亮屏净掉电 >= minRequiredThreshold）时，
        // 才允许加入微观学习曲线与宏观列表；如果当前放电不满足门限，当前放电周期绝不加入学习档案！
        if (isInFlightQualified && inFlightValidationResult != null && inFlightValidationResult.validCompleteSamples.isNotEmpty()) {
            dynamicCurve = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.updateCurveWithSamples(
                currentCurve = dynamicCurve,
                samples = inFlightValidationResult.validCompleteSamples,
                updateTimestamp = System.currentTimeMillis(),
                incrementSessionCount = true
            )
        }
        if (isInFlightQualified && inFlightFullWh != null) {
            macroFullWhList.add(inFlightFullWh)
            if (inFlightSessionItem != null) {
                allQualifiedSessions.add(inFlightSessionItem)
            }
        }

        val learnedCapMah = capacityResult?.fullChargeCapacityMah?.toFloat()?.takeIf { it > 0f } ?: fccMah

        // 6. 核心重构：宏观满充推算与微观 20 段 SOC 严禁仅由单次亮屏时间片面外推！
        // 汇聚所有符合当前有效条件筛选（门限 + 条数）的亮屏数据，实施全样本微积分联合推算与贝叶斯先验融合
        val authoritativeScreenOnFullWh = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.calculateAggregatedScreenOnFullEnergy(
            sessions = allQualifiedSessions,
            nominalVoltageVolts = 3.85f
        )
        val macroHistoricalMedianWh = authoritativeScreenOnFullWh ?: com.battery.analysis.domain.estimator.SocEnergyCurveLearner.calculateMedian(macroFullWhList)

        val macroDispersionPercent: Double? = if (macroFullWhList.size >= 2) {
            val mean = macroFullWhList.average()
            if (mean > 0.0) {
                val variance = macroFullWhList.map { (it - mean) * (it - mean) }.average()
                val stdDev = Math.sqrt(variance)
                (stdDev / mean) * 100.0
            } else null
        } else null

        // 7. 保存并更新内存模型
        learner.saveCurveDirectly(dynamicCurve)

        // 8. 构建对比看板实体
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        val nativeEnergyNwh = batteryManager?.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
        val hardwareWh = if (nativeEnergyNwh != null && nativeEnergyNwh != Long.MIN_VALUE && nativeEnergyNwh > 0L) {
            val convertedWh = nativeEnergyNwh.toDouble() / 1_000_000_000.0
            if (convertedWh in 0.1..100.0) convertedWh else null
        } else null

        val overview = learner.buildComparisonOverview(
            currentSocPercent = curStatus.levelPercent.toFloat(),
            hardwareNativeEnergyWh = hardwareWh,
            effectiveCapacityMah = learnedCapMah,
            nominalVoltageVolts = 3.85f,
            temperatureCelsius = curStatus.temperature,
            designCapacityMah = designMah?.toFloat(),
            screenOnEnergyWh = inFlightTotalWh,
            screenOnDropPercent = inFlightTotalDrop,
            screenOnStartSoc = inFlightStartSoc,
            screenOnEndSoc = inFlightEndSoc,
            effectiveThresholdPercent = targetThreshold,
            effectiveSampleCountLimit = targetLimit,
            participatingSessionCount = if (macroFullWhList.isNotEmpty()) macroFullWhList.size else totalParticipatingCount,
            macroHistoricalFullWh = macroHistoricalMedianWh,
            historicalDispersionPercent = macroDispersionPercent
        )
        cachedDischargeEnergyOverview = overview
        return overview
    }

    @Volatile
    private var cachedDischargeEnergyOverview: com.battery.analysis.domain.estimator.model.EnergyComparisonOverview? = null

    /**
     * 获取按当前用户设定的放电自学习条件（门限 + 条数）测算出的放电能量模型全景概览实体。
     * 为 BatteryCapacityManager 及全 App 提供统一、同源的放电能量基准。
     */
    @Synchronized
    fun getDischargeEnergyOverview(): com.battery.analysis.domain.estimator.model.EnergyComparisonOverview {
        return cachedDischargeEnergyOverview ?: recalculateDischargeEnergyModel()
    }

    /**
     * 在放电进行中实时评估并学习已完成闭环的 5% SOC 物理区间（In-flight Learning）。
     * 避免用户在单次长周期放电过程中无法及时看到学习成果，且杜绝重复学习。
     * 遵循学习门限原则：若当前在途放电尚未达到设定的放电门限，严禁提前写入模型。
     *
     * @return 本次评估中新学习的 5% 区间数量
     */
    @Synchronized
    fun evaluateInFlightSocLearning(): Int {
        ensureDischargeSamplesLoaded()
        if (dischargeRealtimeSamples.size < 2) return 0
        val status = getCurrentBatteryStatus()
        if (status.isCharging) return 0

        val startLvl = dischargeRealtimeSamples.firstOrNull()?.batteryLevel ?: status.levelPercent
        val currentDrop = kotlin.math.abs(startLvl - status.levelPercent)
        // 严格遵循学习门限原则：若当前在途放电尚未达到设定的放电门限，严禁提前写入学习模型档案
        val targetThreshold = getDischargeSocSpanThreshold()
        val minRequiredThreshold = if (targetThreshold >= 100) 98.0f else targetThreshold.toFloat()
        if (currentDrop < minRequiredThreshold) return 0

        val sessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId else getLastUnplugTime()
        if (sessionId <= 0L) return 0

        ensureSessionLearnedBinsLoaded(sessionId)

        val powerSamples = dischargeRealtimeSamples.map { point ->
            com.battery.analysis.domain.estimator.model.PowerSample(
                timestampMs = point.timestamp,
                voltageVolts = point.voltageVolts,
                powerWatts = point.powerWatts,
                batteryLevelPercent = point.batteryLevel.toFloat(),
                state = if (point.isScreenOn) {
                    com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_ON
                } else {
                    com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_OFF
                },
                temperatureCelsius = point.temperature
            )
        }

        // 1. 调用带深睡未观测断层审计的微积分引擎
        val integrationResult = com.battery.analysis.domain.estimator.DischargeEnergyIntegrator.integrateDischargeSession(powerSamples)
        val screenOnDrop = integrationResult.binDeltas.values.sumOf { it.coveredSocSpan.toDouble() }.toFloat()
        if (screenOnDrop < minRequiredThreshold) return 0

        // 2. 调用会话校验器执行完整性门限（覆盖率 >= 90% 且无深睡断层）与工况标签化
        val (fccMah, _) = getEffectiveDeviceCapacityWithSource()
        val isDualCell = com.battery.analysis.manager.CurrentCalibrationManager.isDualCellEnabled(context)
        val validation = com.battery.analysis.domain.estimator.DischargeSessionValidator.validateDischargeSession(
            integrationResult = integrationResult,
            sessionId = sessionId.toString(),
            effectiveCapacityMah = fccMah.toDouble(),
            isDualCell = isDualCell
        )

        // 3. 过滤出合格完整样本：尚未学习过的全新样本，或者当前会话中已有但覆盖率实质性提升的更完整样本
        val curve = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.getInstance(context).getLearnedCurve()
        val samplesToRecord = validation.validCompleteSamples.filter { sample ->
            val binIndex = sample.binIndex
            if (!currentSessionLearnedBins.contains(binIndex)) {
                true
            } else {
                val currentBin = curve.bins.getOrNull(binIndex)
                val currentCov = currentBin?.coverageFraction ?: 0.0
                sample.coverageFraction > (currentCov + 0.05) // 覆盖率更完整时才允许替换，杜绝待机虚增能量覆盖真实放电
            }
        }
        if (samplesToRecord.isEmpty()) return 0

        // 4. 增量吸收合格样本（不递增总会话计数，允许当前会话中无损升级替换）
        com.battery.analysis.domain.estimator.SocEnergyCurveLearner.getInstance(context)
            .recordValidatedSamples(samplesToRecord, incrementSessionCount = false, allowInFlightReplacement = true)

        for (sample in samplesToRecord) {
            currentSessionLearnedBins.add(sample.binIndex)
        }
        saveSessionLearnedBinsToPrefs(sessionId)

        return samplesToRecord.size
    }

    /**
     * 获取当前放电会话的高保真纯亮屏实测特征数据（能量做功、掉电跨度与采样规模）。
     * 用于放电能量模型的【亮屏高精微积分实测锚定】，免除对息屏休眠采样丢包与插值误差的依赖。
     *
     * @param samples 瞬时放电采样点集合（默认当前内存中的实时采样点）
     * @return 亮屏放电特征数据实体 [ScreenOnDischargeMetrics]，若数据不足返回 null
     */
    fun getScreenOnDischargeMetrics(samples: List<PowerDischargePoint> = dischargeRealtimeSamples): ScreenOnDischargeMetrics? {
        ensureDischargeSamplesLoaded()
        val currentSamples = if (samples.isNotEmpty()) samples else dischargeRealtimeSamples
        var onEnergyWh = 0.0
        var onDropPercent = 0.0f
        var onDurationMs = 0L
        var onSampleCount = 0
        var minOnSoc = 100.0f
        var maxOnSoc = 0.0f

        if (currentSamples.size >= 2) {
            var prev: PowerDischargePoint? = null
            for (curr in currentSamples) {
                val p = prev
                prev = curr
                if (p == null) continue

                val dt = curr.timestamp - p.timestamp
                if (dt <= 0L) continue

                // 若采样切片起始点为亮屏且连续时长在合理门限内（<= 5分钟），归属于连续高保真亮屏做功
                if (p.isScreenOn && dt <= 300_000L) {
                    val avgWatts = ((p.powerWatts + curr.powerWatts) / 2.0).coerceAtLeast(0.0)
                    val segEnergy = avgWatts * (dt.toDouble() / 3600000.0)
                    onEnergyWh += segEnergy
                    onDurationMs += dt
                    onSampleCount++

                    val pLevel = p.batteryLevel.toFloat()
                    val cLevel = curr.batteryLevel.toFloat()
                    if (pLevel > cLevel) {
                        onDropPercent += (pLevel - cLevel)
                    }
                    minOnSoc = minOf(minOnSoc, cLevel, pLevel)
                    maxOnSoc = maxOf(maxOnSoc, cLevel, pLevel)
                }
            }
        }

        // 若时序采样点内的亮屏掉电偏低或点数不足，尝试融合已校验的 overviewStats 聚合数据
        val cachedOverview = cachedPowerPackage?.overviewStats
        val effectiveEnergyWh = if (onEnergyWh > 0.05) {
            onEnergyWh.toFloat()
        } else {
            cachedOverview?.screenOnEnergyWh ?: 0f
        }

        val effectiveDurationMs = if (onDurationMs > 30_000L) {
            onDurationMs
        } else {
            cachedOverview?.screenOnDurationMs ?: 0L
        }

        val effectiveDropPercent = if (onDropPercent >= 1.5f) {
            onDropPercent
        } else if (cachedOverview != null && cachedOverview.screenOnPercent > 0f) {
            cachedOverview.screenOnPercent
        } else {
            onDropPercent
        }

        if (effectiveEnergyWh <= 0f || effectiveDropPercent < 1.0f) {
            return null
        }

        val hasValidSocRange = onSampleCount > 0 && maxOnSoc >= minOnSoc && (maxOnSoc - minOnSoc) >= 0.5f
        return ScreenOnDischargeMetrics(
            screenOnEnergyWh = effectiveEnergyWh,
            screenOnDropPercent = effectiveDropPercent,
            screenOnDurationMs = effectiveDurationMs,
            startSoc = if (hasValidSocRange) maxOnSoc else 100f,
            endSoc = if (hasValidSocRange) minOnSoc else (100f - effectiveDropPercent).coerceAtLeast(0f),
            sampleCount = onSampleCount
        )
    }

    /**
     * 游戏应用包名内存缓存，避免高频重复调用 PackageManager 进行 IPC Binder 查询。
     */
    private val gameAppCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 进程内持久化的应用信息缓存（包名 → (图标 Drawable 弱引用, 应用名称, UID)）。
     * 以 LinkedHashMap + synchronized 实现线程安全的 FIFO 淘汰策略。
     * 每次调用 [buildTimelineState] 或 [buildTrendDischargePoints]
     * 时优先命中此缓存，避免对同一包名重复发起 PackageManager Binder IPC。
     *
     * 优化：
     * 1. 缓存上限从 200 条降低至 80 条，减少 Native Heap 中 Drawable bitmap 常驻内存。
     * 2. Drawable 改为 [java.lang.ref.WeakReference] 弱引用存储，GC 压力大时系统自动
     *    回收 Drawable 持有的 Native bitmap 内存；命中时检测弱引用有效性，失效则透明
     *    重新向 PackageManager 查询，彻底消除大量 Drawable 长期强驻内存问题。
     * 若应用被卸载，缓存中对应条目在下次查询时自然淘汰（pm 抛异常即置 null icon）。
     */
    private val appInfoCache = object : java.util.LinkedHashMap<String, Triple<java.lang.ref.WeakReference<android.graphics.drawable.Drawable>?, String, Int>>(64, 0.75f, false) {
        /**
         * 当缓存条目数超过上限时，自动移除最早插入的条目（FIFO 淘汰）。
         *
         * @param eldest 最早插入的缓存条目
         * @return 是否移除该条目
         */
        override fun removeEldestEntry(eldest: Map.Entry<String, Triple<java.lang.ref.WeakReference<android.graphics.drawable.Drawable>?, String, Int>>?): Boolean {
            return size > 80
        }
    }

    /**
     * 查询或加载指定包名的应用信息（图标、名称、UID），优先命中进程内弱引用缓存。
     * 缓存未命中或弱引用已被 GC 回收时，向 PackageManager 发起一次 Binder IPC，
     * 并将结果重新存入缓存供后续复用。
     *
     * @param packageName 目标应用包名
     * @return 包含图标、应用名称、UID 的三元组（图标可能为 null）
     */
    private fun getAppInfo(packageName: String): Triple<android.graphics.drawable.Drawable?, String, Int> {
        synchronized(appInfoCache) {
            val cached = appInfoCache[packageName]
            if (cached != null) {
                return Triple(null, cached.second, cached.third)
            }
        }
        val pm = context.packageManager
        if (packageName == com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY) {
            val entry = Triple(null, "系统界面 / 桌面待机", 1000)
            synchronized(appInfoCache) {
                appInfoCache[packageName] = entry
            }
            return entry
        }
        val (name, uid) = try {
            val ai = pm.getApplicationInfo(packageName, 0)
            val rawName = pm.getApplicationLabel(ai).toString()
            val friendlyName = when (packageName) {
                "com.hihonor.hiboard", "com.huawei.hiboard" -> "负一屏"
                else -> rawName
            }
            Pair(friendlyName, ai.uid)
        } catch (_: Exception) {
            val fallbackName = when (packageName) {
                "com.hihonor.hiboard", "com.huawei.hiboard" -> "负一屏"
                else -> packageName.substringAfterLast('.')
            }
            Pair(fallbackName, 10000)
        }
        val cacheEntry = Triple(null, name, uid)
        synchronized(appInfoCache) {
            appInfoCache[packageName] = cacheEntry
        }
        return cacheEntry
    }

    /**
     * 响应系统低内存或切后台修剪信号，主动释放可再生的内存缓存。
     * 当 UI 进入后台不可见（TRIM_MEMORY_UI_HIDDEN 及以上）时，
     * 清空应用信息缓存与预渲染全量数据包，大幅降低进程常驻内存。
     *
     * @param level 系统内存修剪级别，参见 [android.content.ComponentCallbacks2]
     */
    fun trimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            synchronized(appInfoCache) {
                appInfoCache.clear()
            }
            cachedPowerPackage = null
        cachedSevenDaysStats = null
        }
    }

    /**
     * 优雅关闭后台 I/O 线程池，等待已提交任务完成后终止线程。
     * 供 [BatteryMonitorService.onDestroy] 调用，防止服务销毁后游离线程继续运行。
     */
    fun shutdownDiskIoExecutor() {
        diskIoExecutor.shutdown()
    }

    /**
     * 记录放电过程中的实时瞬时采样点。
     * 包含秒级时间戳、瞬时电量、电压、温度、瞬时功耗及屏幕开关状态。
     * 采用纯内存快速追加与批处理异步刷盘机制，确保极低 CPU 与磁盘 I/O 消耗。
     *
     * @param timestamp 采样时间戳（毫秒）
     * @param batteryLevel 当前电量百分比 (1..100)
     * @param voltageVolts 实时电压（伏特 V）
     * @param temperature 实时温度（摄氏度 ℃）
     * @param powerWatts 实时瞬时放电功耗（瓦特 W）
     * @param isScreenOn 屏幕是否处于点亮唤醒状态
     * @param packageName 采样瞬间处于置顶前台的应用包名（可为 null）
     */
    @Synchronized
    fun recordDischargeRealtimeSample(
        timestamp: Long,
        batteryLevel: Int,
        voltageVolts: Float,
        temperature: Float,
        powerWatts: Float,
        isScreenOn: Boolean,
        packageName: String? = null,
        dischargeCurrentMa: Double? = null,
        batteryCurrentUa: Int? = null,
        currentAvgUa: Int? = null,
        currentSource: CurrentSource = CurrentSource.UNKNOWN,
        currentPolarity: CurrentPolarity = CurrentPolarity.UNKNOWN,
        provenance: DischargeDataProvenance = DischargeDataProvenance.MEASURED_BATTERY_CURRENT,
        chargeCounterUah: Long? = null
    ) {
        ensureDischargeSamplesLoaded()
        val lastPoint = dischargeRealtimeSamples.lastOrNull()
        // 1 秒内防抖，避免同一秒内密集重复写入
        if (lastPoint != null && (timestamp - lastPoint.timestamp) < 1000L) {
            return
        }

        val startTs = getLastUnplugTime().let { if (it > 0L) it else timestamp }
        val elapsedHours = (timestamp - startTs).coerceAtLeast(0L) / 3600000f
        val safeLevel = batteryLevel.coerceIn(0, 100)
        val roundedVolt = (Math.round(voltageVolts * 1000f) / 1000f).coerceAtLeast(0f)
        val roundedTemp = (Math.round(temperature * 10f) / 10f)
        val roundedWatts = (Math.round(powerWatts * 100f) / 100f).coerceAtLeast(0f)

        // 核心：即时进行物理微积分累加（In-Flight 累积，绝不受折线图抽稀影响）
        val lastTs = dischargeAccumulator.lastSampleTs
        val lastWatts = dischargeAccumulator.lastSampleWatts
        val lastOn = dischargeAccumulator.lastSampleScreenOn
        val lastT = dischargeAccumulator.lastSampleTemp

        if (lastTs > 0L && timestamp > lastTs) {
            val dt = timestamp - lastTs
            val avgWatts = ((lastWatts + roundedWatts) / 2.0).coerceAtLeast(0.0)

            if (lastOn && isScreenOn) {
                // 双亮屏切片：在合理时间步长内连续梯形积分
                if (dt in 1L..MAX_INTEGRATION_INTERVAL_MS) {
                    val dJoules = avgWatts * (dt / 1000.0)
                    dischargeAccumulator.screenOnJoules += dJoules
                    dischargeAccumulator.screenOnDurationMs += dt

                    if (!packageName.isNullOrEmpty()) {
                        val appAcc = appRealtimeEnergyMap.getOrPut(packageName) {
                            AppRealtimeEnergyAccumulator(packageName, maxTempCelsius = roundedTemp)
                        }
                        appAcc.energyJoules += dJoules
                        appAcc.durationMs += dt
                        val avgT = (lastT + roundedTemp) / 2.0
                        appAcc.tempWeightSum += avgT * dt
                        appAcc.maxTempCelsius = maxOf(appAcc.maxTempCelsius, roundedTemp)
                    }
                }
            } else if (!lastOn && !isScreenOn) {
                // 纯息屏切片：正常采样间隔内如实采用梯形微积分；超长深度休眠断层按待机底噪计算
                val effectiveStandbyWatts = resolveStandbyDurationWatts(dt, avgWatts)
                val offJoules = effectiveStandbyWatts * (dt / 1000.0)
                dischargeAccumulator.screenOffJoules += offJoules
                dischargeAccumulator.screenOffDurationMs += dt
            } else if (lastOn && !isScreenOn) {
                // 亮屏转息屏过渡切片：超出最大可信间隔的深睡断层同样按待机底噪兜底，杜绝乘以关屏瞬态余热高功率
                val onMs = minOf(1000L, dt)
                val offMs = dt - onMs
                val onJoules = lastWatts * (onMs / 1000.0)
                dischargeAccumulator.screenOnJoules += onJoules
                dischargeAccumulator.screenOnDurationMs += onMs
                if (offMs > 0L) {
                    val effectiveStandbyWatts = resolveStandbyDurationWatts(offMs, roundedWatts.toDouble())
                    val offJoules = effectiveStandbyWatts * (offMs / 1000.0)
                    dischargeAccumulator.screenOffJoules += offJoules
                    dischargeAccumulator.screenOffDurationMs += offMs
                }
                if (!packageName.isNullOrEmpty() && onMs > 0L) {
                    val appAcc = appRealtimeEnergyMap.getOrPut(packageName) {
                        AppRealtimeEnergyAccumulator(packageName, maxTempCelsius = roundedTemp)
                    }
                    appAcc.energyJoules += onJoules
                    appAcc.durationMs += onMs
                    appAcc.tempWeightSum += roundedTemp * onMs
                    appAcc.maxTempCelsius = maxOf(appAcc.maxTempCelsius, roundedTemp)
                }
            } else {
                // 息屏转亮屏过渡切片：跨越整夜息屏的断层禁止把末次唤醒高功率乘满整个息屏时间
                val onMs = minOf(1000L, dt)
                val offMs = dt - onMs
                if (offMs > 0L) {
                    val effectiveStandbyWatts = resolveStandbyDurationWatts(offMs, lastWatts.toDouble())
                    val offJoules = effectiveStandbyWatts * (offMs / 1000.0)
                    dischargeAccumulator.screenOffJoules += offJoules
                    dischargeAccumulator.screenOffDurationMs += offMs
                }
                val onJoules = roundedWatts * (onMs / 1000.0)
                dischargeAccumulator.screenOnJoules += onJoules
                dischargeAccumulator.screenOnDurationMs += onMs
                if (!packageName.isNullOrEmpty() && onMs > 0L) {
                    val appAcc = appRealtimeEnergyMap.getOrPut(packageName) {
                        AppRealtimeEnergyAccumulator(packageName, maxTempCelsius = roundedTemp)
                    }
                    appAcc.energyJoules += onJoules
                    appAcc.durationMs += onMs
                    appAcc.tempWeightSum += roundedTemp * onMs
                    appAcc.maxTempCelsius = maxOf(appAcc.maxTempCelsius, roundedTemp)
                }
            }
        }

        dischargeAccumulator.lastSampleTs = timestamp
        dischargeAccumulator.lastSampleWatts = roundedWatts
        dischargeAccumulator.lastSampleScreenOn = isScreenOn
        dischargeAccumulator.lastSampleTemp = roundedTemp

        val isPhysicallyMeasured = dischargeCurrentMa != null && dischargeCurrentMa.isFinite() && dischargeCurrentMa > 0.0 && provenance == DischargeDataProvenance.MEASURED_BATTERY_CURRENT
        val point = PowerDischargePoint(
            timestamp = timestamp,
            elapsedHours = elapsedHours,
            batteryLevel = safeLevel,
            voltageVolts = roundedVolt,
            temperature = roundedTemp,
            powerWatts = roundedWatts,
            activeAppIcons = emptyList(),
            isScreenOn = isScreenOn,
            activeAppNames = emptyList(),
            packageName = packageName,
            batteryCurrentUa = batteryCurrentUa,
            currentAvgUa = currentAvgUa,
            currentSource = currentSource,
            currentPolarity = currentPolarity,
            dischargeCurrentMa = dischargeCurrentMa?.takeIf { it.isFinite() && it > 0.0 },
            currentMeasured = isPhysicallyMeasured,
            provenance = provenance,
            chargeCounterUah = chargeCounterUah
        )
        dischargeRealtimeSamples.add(point)
        // 同步追加至线性滑动放电缓冲区（跨插拔电维持连续放电记忆）
        rollingDischargeBuffer.addSample(point, isCharging = false)

        // 核心规范：统计数据计算功耗的物理采样点保持高精度，严禁在后台采样收集时就地抽稀，
        // 确保梯形微积分、应用切片能耗分析、静息功耗提取等统计指标 100% 忠实反映真实硬件数据。
        // 抽稀仅在生成供耗电趋势图表显示的序列时按需执行（目标 3000 点）。

        // 同步记录时序温度点
        recordDischargeTempSample(timestamp, temperature)

        // 极致低功耗设计：日常采样纯内存追加，当积累达到 600 个点或超过 10 分钟且有新数据时才在后台异步持久化一次，
        // 彻底杜绝每百点频繁全量序列化造成的 CPU 占用与 GC 抖动。关键生命周期节点（息屏、插拔、退出）由外部主动 flush
        unsavedDischargeSamplesCount++
        val now = System.currentTimeMillis()
        if (unsavedDischargeSamplesCount >= 600 || (now - lastDischargeSaveTimeMs >= 600_000L && unsavedDischargeSamplesCount >= 60)) {
            unsavedDischargeSamplesCount = 0
            saveDischargeSamplesToPrefsAsync()
            evaluateInFlightSocLearning()
            try {
                BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
            } catch (_: Exception) {}
        }
        if (lastPoint != null && safeLevel != lastPoint.batteryLevel && (safeLevel % 5 == 0 || lastPoint.batteryLevel % 5 == 0)) {
            evaluateInFlightSocLearning()
            try {
                BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
            } catch (_: Exception) {}
        }
    }

    /**
     * 对放电时序采样点序列执行全时间轴均匀时间网格抽稀，将总点数控制在目标数量（默认 3000 点）。
     * 专供耗电趋势图表显示使用，统计数据计算功耗的采样点绝不抽稀。
     *
     * 核心算法：
     * 1. 首点（拔电起始点）与尾点（最新点）绝对保留，维持完整放电时间跨度；
     * 2. 优先保留亮灭屏状态切换拐点与前台 App 切换拐点，保留工况突变细节；
     * 3. 在其余区间按全局均匀时间网格采样，保证整条时间线各时间段的分辨率完全均等；
     * 4. 纯用于耗电趋势图表 UI 渲染，底层统计数据计算功耗的原始采样点保持完全未抽稀。
     *
     * @param samples 原始放电瞬时采样点列表
     * @param targetCount 抽稀后保留的目标采样点数量（默认 3000）
     * @return 抽稀后的放电采样点列表 [List<PowerDischargePoint>]
     */
    fun downsampleDischargeSamplesUniformly(
        samples: List<PowerDischargePoint>,
        targetCount: Int = 3000
    ): List<PowerDischargePoint> = Companion.downsampleDischargeSamplesUniformly(samples, targetCount)

    /**
     * 兼容性重载：对当前内存中的 [dischargeRealtimeSamples] 执行全时间轴均匀时间网格抽稀。
     * 注意：日常采样与功耗统计计算严禁调用此方法以防统计精度丢失，仅限特殊内存压缩调试场景使用。
     *
     * @param targetCount 抽稀后保留的目标采样点数量（默认 3000）
     */
    @Synchronized
    fun downsampleDischargeSamplesUniformly(targetCount: Int = 3000) {
        ensureDischargeSamplesLoaded()
        if (dischargeRealtimeSamples.size <= targetCount) return
        val downsampled = downsampleDischargeSamplesUniformly(dischargeRealtimeSamples, targetCount)
        dischargeRealtimeSamples.clear()
        dischargeRealtimeSamples.addAll(downsampled)
    }

    /**
     * 获取放电全周期常驻物理能量累加器副本。
     * 具备持久化数据懒加载守护，确保返回最新的完整累积焦耳数与时长。
     *
     * @return 包含实时累积焦耳数与有效时长的物理累加器 [RealtimeDischargeAccumulator]
     */
    @Synchronized
    fun getDischargeAccumulator(): RealtimeDischargeAccumulator {
        ensureDischargeSamplesLoaded()
        return dischargeAccumulator.copy()
    }

    /**
     * 获取各应用前台独占运行即时物理能量与温度映射表副本。
     * 具备持久化数据懒加载守护，确保各应用物理能量完整恢复。
     *
     * @return 包含各包名即时物理累加器副本的映射表 [Map<String, AppRealtimeEnergyAccumulator>]
     */
    @Synchronized
    fun getAppRealtimeEnergyMap(): Map<String, AppRealtimeEnergyAccumulator> {
        ensureDischargeSamplesLoaded()
        return appRealtimeEnergyMap.toMap()
    }

    /**
     * 获取指定包名在当前放电周期内秒级硬件采样累计的真实前台活跃工时（毫秒）。
     * 具备持久化数据懒加载守护。
     *
     * @param packageName 目标应用程序包名
     * @return 实际采样前台毫秒数，未记录则返回 0L
     */
    @Synchronized
    fun getAppRealtimeDurationMs(packageName: String): Long {
        ensureDischargeSamplesLoaded()
        return appRealtimeEnergyMap[packageName]?.durationMs ?: 0L
    }

    /**
     * 异步持久化放电采样点至本地存储，避免阻塞调用线程。
     */
    fun saveDischargeSamplesToPrefsAsync() {
        diskIoExecutor.execute {
            saveDischargeSamplesToPrefs()
        }
    }

    /**
     * 主动将当前内存中的放电瞬时采样点序列刷入本地持久化存储（异步提交至后台线程）。
     * 适合在息屏休眠、电源插拔、清空重置等日常关键生命周期节点调用。
     */
    fun flushDischargeSamplesToDisk() {
        saveDischargeSamplesToPrefsAsync()
    }

    /**
     * 同步将当前内存中的放电瞬时采样点序列、物理能量累加器及温度走势刷入本地持久化存储。
     * 阻塞调用线程直至写盘完成，专供系统关机广播（ACTION_SHUTDOWN）或进程销毁等必须保证 100% 同步落盘的紧急场景使用。
     */
    @Synchronized
    fun flushDischargeSamplesToDiskSync() {
        saveDischargeSamplesToPrefs()
    }

    /**
     * 获取当前放电周期记录的所有秒级瞬时采样点列表。
     * 具备严格的持久化存储懒加载保护，确保历史采样数据 100% 完整继承。
     *
     * @return 瞬时物理采样点列表 [List<PowerDischargePoint>]
     */
    @Synchronized
    fun getDischargeRealtimeSamples(): List<PowerDischargePoint> {
        ensureDischargeSamplesLoaded()
        return dischargeRealtimeSamples.toList()
    }

    /**
     * 彻底清空当前放电周期的秒级瞬时采样点序列、物理能量累加器及应用即时能量映射表。
     * 当设备接入外部电源进入充电状态时调用，确保充电期间不保留任何放电采样伪数据。
     */
    @Synchronized
    fun clearDischargeRealtimeSamples() {
        isDischargeSamplesLoaded = true
        dischargeRealtimeSamples.clear()
        unsavedDischargeSamplesCount = 0

        // 重置物理能量累加器
        dischargeAccumulator.screenOnJoules = 0.0
        dischargeAccumulator.screenOffJoules = 0.0
        dischargeAccumulator.screenOnDurationMs = 0L
        dischargeAccumulator.screenOffDurationMs = 0L
        dischargeAccumulator.lastSampleTs = 0L
        dischargeAccumulator.lastSampleWatts = 0f
        dischargeAccumulator.lastSampleScreenOn = false
        dischargeAccumulator.lastSampleTemp = 0f

        // 重置应用即时物理能耗映射表
        appRealtimeEnergyMap.clear()

        // 重置息屏唤醒与深度睡眠时钟累加指标
        localScreenOffAwakeDurationMs = 0L
        localScreenOffDeepSleepDurationMs = 0L
        localScreenOffAwakeCount = 0
        localScreenOffDeepSleepCount = 0
        localScreenOffHwDrainMah = 0f
        localScreenOffHwEnergyWh = 0f
        confirmedScreenOffEnergyWh = 0f
        confirmedScreenOffDurationMs = 0L
        lastKernelOffEnergyWh = 0f
        lastKernelOffDurationMs = 0L
        confirmedDeepSleepEnergyWh = 0f
        confirmedDeepSleepDurationMs = 0L
        confirmedAwakeEnergyWh = 0f
        confirmedAwakeDurationMs = 0L
        lastKernelSleepDrainMah = 0f
        lastKernelAwakeDrainMah = 0f

        // 异步清除私有文件
        saveDischargeSamplesToPrefsAsync()
    }

    /**
     * 重置当前放电周期的秒级瞬时采样点列表，并注入初始起点数据。
     * 同时清空并重置常驻物理能量累加器与应用即时能量映射表。
     *
     * @param timestamp 起始时间戳（毫秒）
     * @param initialLevel 起始电量百分比
     * @param initialVoltage 起始电压（伏特 V）
     * @param initialTemp 起始温度（摄氏度 ℃）
     * @param initialPower 起始放电功耗（瓦特 W）
     * @param isScreenOn 起始屏幕状态
     * @param initialHwSample 可选的拔电瞬间底层硬件采样快照（用于锚定初始电流、极性与硬件库仑计读数）
     */
    @Synchronized
    fun resetDischargeRealtimeSamples(
        timestamp: Long,
        initialLevel: Int,
        initialVoltage: Float,
        initialTemp: Float,
        initialPower: Float = 0f,
        isScreenOn: Boolean = true,
        initialHwSample: SysfsBatterySampler.HardwareSample? = null
    ) {
        isDischargeSamplesLoaded = true
        dischargeRealtimeSamples.clear()
        unsavedDischargeSamplesCount = 0

        // 重置物理能量累加器
        dischargeAccumulator.screenOnJoules = 0.0
        dischargeAccumulator.screenOffJoules = 0.0
        dischargeAccumulator.screenOnDurationMs = 0L
        dischargeAccumulator.screenOffDurationMs = 0L
        dischargeAccumulator.lastSampleTs = timestamp
        dischargeAccumulator.lastSampleWatts = initialPower.coerceAtLeast(0f)
        dischargeAccumulator.lastSampleScreenOn = isScreenOn
        dischargeAccumulator.lastSampleTemp = initialTemp

        // 重置应用即时物理能耗映射表
        appRealtimeEnergyMap.clear()

        // 重置息屏唤醒与深度睡眠时钟累加指标
        localScreenOffAwakeDurationMs = 0L
        localScreenOffDeepSleepDurationMs = 0L
        localScreenOffAwakeCount = 0
        localScreenOffDeepSleepCount = 0
        localScreenOffHwDrainMah = 0f
        localScreenOffHwEnergyWh = 0f
        confirmedScreenOffEnergyWh = 0f
        confirmedScreenOffDurationMs = 0L
        lastKernelOffEnergyWh = 0f
        lastKernelOffDurationMs = 0L
        confirmedDeepSleepEnergyWh = 0f
        confirmedDeepSleepDurationMs = 0L
        confirmedAwakeEnergyWh = 0f
        confirmedAwakeDurationMs = 0L
        lastKernelSleepDrainMah = 0f
        lastKernelAwakeDrainMah = 0f

        val hwCurMa = initialHwSample?.currentMa?.takeIf { it > 0f }?.toDouble()
        val hasMeasuredCur = hwCurMa != null && hwCurMa > 0.0
        val initCounterUah = initialHwSample?.chargeCounterUah ?: SysfsBatterySampler.readValidChargeCounterUah(context)
        val firstPoint = PowerDischargePoint(
            timestamp = timestamp,
            elapsedHours = 0f,
            batteryLevel = initialLevel.coerceIn(0, 100),
            voltageVolts = initialVoltage.coerceAtLeast(0f),
            temperature = initialTemp,
            powerWatts = initialPower.coerceAtLeast(0f),
            activeAppIcons = emptyList(),
            isScreenOn = isScreenOn,
            activeAppNames = emptyList(),
            batteryCurrentUa = initialHwSample?.rawCurrentUa,
            currentAvgUa = initialHwSample?.rawCurrentAvgUa,
            currentSource = initialHwSample?.currentSource ?: CurrentSource.UNKNOWN,
            currentPolarity = initialHwSample?.currentPolarity ?: CurrentPolarity.UNKNOWN,
            dischargeCurrentMa = hwCurMa,
            currentMeasured = hasMeasuredCur,
            provenance = if (hasMeasuredCur) DischargeDataProvenance.MEASURED_BATTERY_CURRENT else DischargeDataProvenance.UNKNOWN,
            chargeCounterUah = initCounterUah
        )
        dischargeRealtimeSamples.add(firstPoint)
        saveDischargeSamplesToPrefsAsync()
    }

    /**
     * 将当前放电周期的秒级瞬时采样点序列及物理能量累加器持久化保存至专属私有文件，避免膨胀主 SharedPreferences。
     * 采用轻量流式 [StringBuilder] 纯文本格式化输出，彻底消除高频创建数万个 [org.json.JSONObject]
     * 与哈希表节点带来的巨量堆内存分配与垃圾回收（GC）暂停开销。
     * 具备空数据守卫，非充电状态下绝不误删磁盘已有历史数据。
     */
    @Synchronized
    private fun saveDischargeSamplesToPrefs() {
        try {
            ensureDischargeSamplesLoaded()
            lastDischargeSaveTimeMs = System.currentTimeMillis()
            val snapshot = ArrayList(dischargeRealtimeSamples)
            if (snapshot.isEmpty()) {
                val isCharging = getCurrentBatteryStatus().isCharging
                val lastUnplug = getLastUnplugTime()
                if (isCharging || lastUnplug <= 0L) {
                    val targetFile = java.io.File(context.filesDir, "discharge_samples.json")
                    if (targetFile.exists()) targetFile.delete()
                    val accFile = java.io.File(context.filesDir, "discharge_accumulators.json")
                    if (accFile.exists()) accFile.delete()
                }
                return
            }

            val sb = java.lang.StringBuilder(snapshot.size * 90)
            sb.append('[')
            for (i in snapshot.indices) {
                val p = snapshot[i]
                if (i > 0) sb.append(',')
                sb.append("{\"ts\":").append(p.timestamp)
                    .append(",\"elapsed\":").append(p.elapsedHours)
                    .append(",\"lvl\":").append(p.batteryLevel)
                    .append(",\"volt\":").append(p.voltageVolts)
                    .append(",\"temp\":").append(p.temperature)
                    .append(",\"pwr\":").append(p.powerWatts)
                    .append(",\"screenOn\":").append(p.isScreenOn)
                if (p.batteryCurrentUa != null) sb.append(",\"cur_ua\":").append(p.batteryCurrentUa)
                if (p.currentAvgUa != null) sb.append(",\"cur_avg_ua\":").append(p.currentAvgUa)
                if (p.dischargeCurrentMa != null && p.dischargeCurrentMa > 0.0) sb.append(",\"cur_ma\":").append(p.dischargeCurrentMa)
                if (p.currentSource != CurrentSource.UNKNOWN) sb.append(",\"src\":\"").append(p.currentSource.name).append("\"")
                if (p.currentPolarity != CurrentPolarity.UNKNOWN) sb.append(",\"pol\":\"").append(p.currentPolarity.name).append("\"")
                if (p.currentMeasured) sb.append(",\"meas\":true")
                if (p.provenance != DischargeDataProvenance.UNKNOWN) sb.append(",\"prov\":\"").append(p.provenance.name).append("\"")
                if (p.chargeCounterUah != null && p.chargeCounterUah > 0L) sb.append(",\"cc\":").append(p.chargeCounterUah)
                if (!p.packageName.isNullOrEmpty()) {
                    sb.append(",\"pkg\":\"").append(p.packageName.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
                }
                sb.append('}')
            }
            sb.append(']')

            val targetFile = java.io.File(context.filesDir, "discharge_samples.json")
            val tempFile = java.io.File(context.filesDir, "discharge_samples.json.tmp")
            tempFile.writeText(sb.toString(), Charsets.UTF_8)
            if (tempFile.exists()) {
                if (targetFile.exists()) targetFile.delete()
                tempFile.renameTo(targetFile)
            }

            // 持久化物理能量累加器与应用即时能量映射表
            val accFile = java.io.File(context.filesDir, "discharge_accumulators.json")
            val tempAccFile = java.io.File(context.filesDir, "discharge_accumulators.json.tmp")
            val accSb = java.lang.StringBuilder(1024)
            accSb.append("{\"accVer\":2")
                .append(",\"onJ\":").append(dischargeAccumulator.screenOnJoules)
                .append(",\"offJ\":").append(dischargeAccumulator.screenOffJoules)
                .append(",\"onMs\":").append(dischargeAccumulator.screenOnDurationMs)
                .append(",\"offMs\":").append(dischargeAccumulator.screenOffDurationMs)
                .append(",\"offAwakeMs\":").append(localScreenOffAwakeDurationMs)
                .append(",\"offSleepMs\":").append(localScreenOffDeepSleepDurationMs)
                .append(",\"offAwakeCount\":").append(localScreenOffAwakeCount)
                .append(",\"offSleepCount\":").append(localScreenOffDeepSleepCount)
                .append(",\"offHwMah\":").append(localScreenOffHwDrainMah)
                .append(",\"offHwWh\":").append(localScreenOffHwEnergyWh)
                .append(",\"confOffWh\":").append(confirmedScreenOffEnergyWh)
                .append(",\"confOffMs\":").append(confirmedScreenOffDurationMs)
                .append(",\"lastKOffWh\":").append(lastKernelOffEnergyWh)
                .append(",\"lastKOffMs\":").append(lastKernelOffDurationMs)
                .append(",\"lastTs\":").append(dischargeAccumulator.lastSampleTs)
                .append(",\"lastW\":").append(dischargeAccumulator.lastSampleWatts)
                .append(",\"lastOn\":").append(dischargeAccumulator.lastSampleScreenOn)
                .append(",\"lastT\":").append(dischargeAccumulator.lastSampleTemp)
                .append(",\"apps\":[")
            var firstApp = true
            for (app in appRealtimeEnergyMap.values) {
                if (!firstApp) accSb.append(',')
                firstApp = false
                accSb.append("{\"pkg\":\"").append(app.packageName.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
                    .append(",\"j\":").append(app.energyJoules)
                    .append(",\"ms\":").append(app.durationMs)
                    .append(",\"tSum\":").append(app.tempWeightSum)
                    .append(",\"maxT\":").append(app.maxTempCelsius)
                    .append('}')
            }
            accSb.append("]}")
            tempAccFile.writeText(accSb.toString(), Charsets.UTF_8)
            if (tempAccFile.exists()) {
                if (accFile.exists()) accFile.delete()
                tempAccFile.renameTo(accFile)
            }
            rollingDischargeBuffer.persistBufferAsync()

            // 若旧 SharedPreferences 中仍残留旧超大键值，予以清理瘦身
            if (prefs.contains(PREF_KEY_REALTIME_SAMPLES_JSON)) {
                prefs.edit().remove(PREF_KEY_REALTIME_SAMPLES_JSON).apply()
            }
        } catch (_: Exception) {}
    }

    /**
     * 基于持久化恢复的原始瞬时物理采样点序列重新累计亮息屏能耗累加器。
     * 用于版本升级（accVer < 2）迁移期间清除旧版跨状态过渡切片误累加产生的息屏虚高脏能量。
     *
     * @param samples 按时间先后有序排列的瞬时放电采样点列表
     */
    private fun rebuildAccumulatorFromSamples(samples: List<PowerDischargePoint>) {
        dischargeAccumulator.screenOnJoules = 0.0
        dischargeAccumulator.screenOffJoules = 0.0
        dischargeAccumulator.screenOnDurationMs = 0L
        dischargeAccumulator.screenOffDurationMs = 0L
        if (samples.size < 2) return

        val ordered = samples.sortedBy { it.timestamp }
        for (i in 1 until ordered.size) {
            val prev = ordered[i - 1]
            val curr = ordered[i]
            val dt = curr.timestamp - prev.timestamp
            if (dt <= 0L) continue

            val p0 = prev.powerWatts.coerceAtLeast(0f).toDouble()
            val p1 = curr.powerWatts.coerceAtLeast(0f).toDouble()
            val avgWatts = ((p0 + p1) / 2.0).coerceAtLeast(0.0)

            if (prev.isScreenOn && curr.isScreenOn) {
                if (dt in 1L..MAX_INTEGRATION_INTERVAL_MS) {
                    dischargeAccumulator.screenOnJoules += avgWatts * (dt / 1000.0)
                    dischargeAccumulator.screenOnDurationMs += dt
                }
            } else if (!prev.isScreenOn && !curr.isScreenOn) {
                val effWatts = resolveStandbyDurationWatts(dt, avgWatts)
                dischargeAccumulator.screenOffJoules += effWatts * (dt / 1000.0)
                dischargeAccumulator.screenOffDurationMs += dt
            } else if (prev.isScreenOn && !curr.isScreenOn) {
                val onMs = minOf(1000L, dt)
                val offMs = dt - onMs
                dischargeAccumulator.screenOnJoules += p0 * (onMs / 1000.0)
                dischargeAccumulator.screenOnDurationMs += onMs
                if (offMs > 0L) {
                    val effOffWatts = resolveStandbyDurationWatts(offMs, p1)
                    dischargeAccumulator.screenOffJoules += effOffWatts * (offMs / 1000.0)
                    dischargeAccumulator.screenOffDurationMs += offMs
                }
            } else {
                val onMs = minOf(1000L, dt)
                val offMs = dt - onMs
                if (offMs > 0L) {
                    val effOffWatts = resolveStandbyDurationWatts(offMs, p0)
                    dischargeAccumulator.screenOffJoules += effOffWatts * (offMs / 1000.0)
                    dischargeAccumulator.screenOffDurationMs += offMs
                }
                dischargeAccumulator.screenOnJoules += p1 * (onMs / 1000.0)
                dischargeAccumulator.screenOnDurationMs += onMs
            }
        }
    }

    /**
     * 从专属私有文件（及兼容旧 SharedPreferences，极端情况下从 SQLite 运行中草稿两级容灾）恢复加载已保存的秒级瞬时放电采样点序列、物理累加器与温度走势。
     * 具备严格的空值与异常保护，确保在关机重启或进程重建后完整恢复历史放电上下文。
     */
    @Synchronized
    private fun loadDischargeSamplesFromPrefs() {
        try {
            val targetFile = java.io.File(context.filesDir, "discharge_samples.json")
            val jsonStr = if (targetFile.exists() && targetFile.canRead()) {
                targetFile.readText(Charsets.UTF_8)
            } else {
                val legacyStr = prefs.getString(PREF_KEY_REALTIME_SAMPLES_JSON, null)
                if (legacyStr != null) {
                    try {
                        targetFile.writeText(legacyStr, Charsets.UTF_8)
                        prefs.edit().remove(PREF_KEY_REALTIME_SAMPLES_JSON).apply()
                    } catch (_: Exception) {}
                }
                legacyStr
            }

            if (!jsonStr.isNullOrEmpty()) {
                val jsonArray = org.json.JSONArray(jsonStr)
                dischargeRealtimeSamples.clear()
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    val pkgName = obj.optString("pkg").takeIf { it.isNotEmpty() }
                    val rawCurUa = if (obj.has("cur_ua")) obj.optInt("cur_ua") else null
                    val rawAvgUa = if (obj.has("cur_avg_ua")) obj.optInt("cur_avg_ua") else null
                    val rawCurMa = if (obj.has("cur_ma")) obj.optDouble("cur_ma") else null
                    val srcStr = obj.optString("src", "")
                    val src = CurrentSource.values().firstOrNull { it.name == srcStr } ?: CurrentSource.UNKNOWN
                    val polStr = obj.optString("pol", "")
                    val pol = CurrentPolarity.values().firstOrNull { it.name == polStr } ?: CurrentPolarity.UNKNOWN
                    val provStr = obj.optString("prov", "")
                    val prov = DischargeDataProvenance.values().firstOrNull { it.name == provStr } ?:
                        if (rawCurMa != null && rawCurMa > 0.0) DischargeDataProvenance.MEASURED_BATTERY_CURRENT else DischargeDataProvenance.LEGACY_ESTIMATED_POWER
                    val isMeasured = obj.optBoolean("meas", prov == DischargeDataProvenance.MEASURED_BATTERY_CURRENT)
                    val rawCounter = if (obj.has("cc") && !obj.isNull("cc")) {
                        obj.optLong("cc", 0L).takeIf { it > 0L }
                    } else null

                    dischargeRealtimeSamples.add(
                        PowerDischargePoint(
                            timestamp = obj.optLong("ts", 0L),
                            elapsedHours = obj.optDouble("elapsed", 0.0).toFloat(),
                            batteryLevel = obj.optInt("lvl", 0),
                            voltageVolts = obj.optDouble("volt", 0.0).toFloat(),
                            temperature = obj.optDouble("temp", 0.0).toFloat(),
                            powerWatts = obj.optDouble("pwr", 0.0).toFloat(),
                            isScreenOn = obj.optBoolean("screenOn", false),
                            packageName = pkgName,
                            batteryCurrentUa = rawCurUa,
                            currentAvgUa = rawAvgUa,
                            currentSource = src,
                            currentPolarity = pol,
                            dischargeCurrentMa = rawCurMa?.takeIf { it.isFinite() && it > 0.0 },
                            currentMeasured = isMeasured,
                            provenance = prov,
                            chargeCounterUah = rawCounter
                        )
                    )
                }
                rollingDischargeBuffer.appendSamplesBatch(dischargeRealtimeSamples)
            }

            // 恢复物理累加器
            val accFile = java.io.File(context.filesDir, "discharge_accumulators.json")
            if (accFile.exists() && accFile.canRead()) {
                val accStr = accFile.readText(Charsets.UTF_8)
                if (accStr.isNotEmpty()) {
                    val accObj = org.json.JSONObject(accStr)
                    val accVer = accObj.optInt("accVer", 1)
                    dischargeAccumulator.screenOnJoules = accObj.optDouble("onJ", 0.0)
                    dischargeAccumulator.screenOffJoules = accObj.optDouble("offJ", 0.0)
                    dischargeAccumulator.screenOnDurationMs = accObj.optLong("onMs", 0L)
                    dischargeAccumulator.screenOffDurationMs = accObj.optLong("offMs", 0L)
                    dischargeAccumulator.lastSampleTs = accObj.optLong("lastTs", 0L)
                    dischargeAccumulator.lastSampleWatts = accObj.optDouble("lastW", 0.0).toFloat()
                    dischargeAccumulator.lastSampleScreenOn = accObj.optBoolean("lastOn", false)
                    dischargeAccumulator.lastSampleTemp = accObj.optDouble("lastT", 0.0).toFloat()
                    localScreenOffAwakeDurationMs = accObj.optLong("offAwakeMs", 0L)
                    localScreenOffDeepSleepDurationMs = accObj.optLong("offSleepMs", 0L)
                    localScreenOffAwakeCount = accObj.optInt("offAwakeCount", 0)
                    localScreenOffDeepSleepCount = accObj.optInt("offSleepCount", 0)
                    localScreenOffHwDrainMah = accObj.optDouble("offHwMah", 0.0).toFloat()
                    localScreenOffHwEnergyWh = accObj.optDouble("offHwWh", 0.0).toFloat()
                    if (accVer >= 2) {
                        confirmedScreenOffEnergyWh = accObj.optDouble("confOffWh", 0.0).toFloat()
                        confirmedScreenOffDurationMs = accObj.optLong("confOffMs", 0L)
                    } else {
                        confirmedScreenOffEnergyWh = 0f
                        confirmedScreenOffDurationMs = 0L
                        confirmedAwakeEnergyWh = 0f
                        confirmedAwakeDurationMs = 0L
                        if (dischargeRealtimeSamples.size >= 2) {
                            rebuildAccumulatorFromSamples(dischargeRealtimeSamples)
                        }
                    }
                    lastKernelOffEnergyWh = accObj.optDouble("lastKOffWh", 0.0).toFloat()
                    lastKernelOffDurationMs = accObj.optLong("lastKOffMs", 0L)

                    appRealtimeEnergyMap.clear()
                    val appsArray = accObj.optJSONArray("apps")
                    if (appsArray != null) {
                        for (i in 0 until appsArray.length()) {
                            val aObj = appsArray.getJSONObject(i)
                            val pkg = aObj.optString("pkg")
                            if (pkg.isNotEmpty()) {
                                appRealtimeEnergyMap[pkg] = AppRealtimeEnergyAccumulator(
                                    packageName = pkg,
                                    energyJoules = aObj.optDouble("j", 0.0),
                                    durationMs = aObj.optLong("ms", 0L),
                                    tempWeightSum = aObj.optDouble("tSum", 0.0),
                                    maxTempCelsius = aObj.optDouble("maxT", 0.0).toFloat()
                                )
                            }
                        }
                    }
                }
            }

            // 二级容灾：若本地文件丢失或解析为空，尝试从 SQLite 数据库中的未结案 RUNNING 放电草稿回溯恢复
            if (dischargeRealtimeSamples.isEmpty() || (dischargeAccumulator.screenOnJoules <= 0.0 && dischargeAccumulator.screenOffJoules <= 0.0)) {
                try {
                    val powerDbHelper = PowerUsageDbHelper.getInstance(context)
                    val runningRecord = powerDbHelper.getRunningDischargeRecord()
                    if (runningRecord != null) {
                        // 1. 若采样点为空，从数据库草稿中保存的 trendPointsJson 完整恢复（保留电流与库仑计字段）
                        if (dischargeRealtimeSamples.isEmpty() && !runningRecord.trendPointsJson.isNullOrEmpty()) {
                            dischargeRealtimeSamples.addAll(runningRecord.parseTrendPointsList())
                        }
                        // 2. 若累加器为 0，从草稿的已统计能量和时长无缝恢复累加器与基准值
                        val recOffMs = runningRecord.screenOffAwakeDurationMs + runningRecord.screenOffDeepSleepDurationMs
                        val recTotalMs = if (runningRecord.lastCheckpointTime > runningRecord.id) {
                            runningRecord.lastCheckpointTime - runningRecord.id
                        } else {
                            recOffMs
                        }
                        val recOnMs = (recTotalMs - recOffMs).coerceAtLeast(0L)
                        if (dischargeAccumulator.screenOnJoules <= 0.0 && runningRecord.screenOnEnergyWh > 0f) {
                            dischargeAccumulator.screenOnJoules = runningRecord.screenOnEnergyWh.toDouble() * 3600.0
                            dischargeAccumulator.screenOnDurationMs = recOnMs
                        }
                        if (dischargeAccumulator.screenOffJoules <= 0.0 && runningRecord.screenOffEnergyWh > 0f) {
                            dischargeAccumulator.screenOffJoules = runningRecord.screenOffEnergyWh.toDouble() * 3600.0
                            dischargeAccumulator.screenOffDurationMs = recOffMs
                        }
                        if (confirmedScreenOffEnergyWh <= 0f && runningRecord.screenOffEnergyWh > 0f) {
                            confirmedScreenOffEnergyWh = runningRecord.screenOffEnergyWh
                            confirmedScreenOffDurationMs = recOffMs
                        }
                        if (localScreenOffAwakeDurationMs <= 0L && runningRecord.screenOffAwakeDurationMs > 0L) {
                            localScreenOffAwakeDurationMs = runningRecord.screenOffAwakeDurationMs
                        }
                        if (localScreenOffDeepSleepDurationMs <= 0L && runningRecord.screenOffDeepSleepDurationMs > 0L) {
                            localScreenOffDeepSleepDurationMs = runningRecord.screenOffDeepSleepDurationMs
                        }
                        if (currentDischargeSessionId <= 0L) {
                            currentDischargeSessionId = runningRecord.id
                        }
                    }
                } catch (_: Exception) {}
            }

            // 对齐累加器末次采样时间戳与末次采样状态
            if (dischargeAccumulator.lastSampleTs <= 0L && dischargeRealtimeSamples.isNotEmpty()) {
                val last = dischargeRealtimeSamples.last()
                dischargeAccumulator.lastSampleTs = last.timestamp
                dischargeAccumulator.lastSampleWatts = last.powerWatts
                dischargeAccumulator.lastSampleScreenOn = last.isScreenOn
                dischargeAccumulator.lastSampleTemp = last.temperature
            }

            // 同步恢复时序温度采样点：从已恢复的放电时序采样点序列中提取温度记录
            if (dischargeTempPoints.isEmpty() && dischargeRealtimeSamples.isNotEmpty()) {
                for (p in dischargeRealtimeSamples) {
                    val formatted = (Math.round(p.temperature * 10f) / 10f)
                    val lastPoint = dischargeTempPoints.lastOrNull()
                    if (lastPoint == null || (p.timestamp - lastPoint.first) >= 10000L || Math.abs(formatted - lastPoint.second) >= 0.2f) {
                        dischargeTempPoints.add(Pair(p.timestamp, formatted))
                    }
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * 记录放电期间的一个电池温度采样点。
     * 内置 10 秒时间或 0.2℃ 温差防抖过滤，防止无意义重复采样。
     * 具备持久化数据懒加载守护。
     *
     * @param timestamp 采样时间戳（毫秒）
     * @param tempCelsius 采集到的温度数值（摄氏度）
     */
    @Synchronized
    fun recordDischargeTempSample(timestamp: Long, tempCelsius: Float) {
        ensureDischargeSamplesLoaded()
        val formatted = (Math.round(tempCelsius * 10f) / 10f)
        val lastPoint = dischargeTempPoints.lastOrNull()
        if (lastPoint == null || (timestamp - lastPoint.first) >= 10000L || Math.abs(formatted - lastPoint.second) >= 0.2f) {
            dischargeTempPoints.add(Pair(timestamp, formatted))
            // 优化：上限从 3000 降至 1500（约 4.2 小时），改为原地逆向删除避免临时副本内存峰值
            if (dischargeTempPoints.size > 1500) {
                val lastIdx = dischargeTempPoints.size - 1
                // 从倒数第 2 个点开始逆向删除奇数索引点，保留首点和尾点
                var i = lastIdx - 1
                while (i >= 1) {
                    if (i % 2 == 1) {
                        dischargeTempPoints.removeAt(i)
                    }
                    i--
                }
            }
        }
    }

    /**
     * 获取当前放电周期记录的所有时序温度采样点。
     * 具备持久化数据懒加载守护。
     *
     * @return 时序温度采样点列表 [List<Pair<Long, Float>>]
     */
    @Synchronized
    fun getDischargeTempPoints(): List<Pair<Long, Float>> {
        ensureDischargeSamplesLoaded()
        return dischargeTempPoints.toList()
    }

    /**
     * 清空当前放电周期的时序温度采样点并设置初始起点。
     *
     * @param timestamp 起始时间戳（毫秒）
     * @param initialTemp 初始温度（摄氏度）
     */
    @Synchronized
    fun resetDischargeTempPoints(timestamp: Long, initialTemp: Float) {
        dischargeTempPoints.clear()
        val formatted = (Math.round(initialTemp * 10f) / 10f)
        dischargeTempPoints.add(Pair(timestamp, formatted))
    }

    /**
     * 彻底清空当前放电周期的时序温度采样点列表。
     * 当设备接入外部电源进入充电状态时调用，确保充电期间不保留任何放电温度伪数据。
     */
    @Synchronized
    fun clearDischargeTempPoints() {
        dischargeTempPoints.clear()
    }

    /**
     * 当外部电源断开（拔掉充电器）或用户手动重置时触发，重置当前放电统计周期基准。
     * 具备充电状态守卫：非强制触发模式下，若当前底层硬件仍处于充电状态，严禁开启放电统计周期。
     *
     * @param unplugLevel 断开电源时刻的电池电量百分比
     * @param force 是否强制开启放电周期（响应明确的断开电源事件广播时为 true，跳过系统粘性广播未刷新延迟）
     */
    fun onPowerDisconnected(unplugLevel: Int, force: Boolean = false) {
        val status = getCurrentBatteryStatus()
        // 严格守卫：非强制触发模式下，若当前底层硬件仍处于充电状态，严禁开启放电统计周期
        if (!force && status.isCharging) {
            return
        }

        val now = System.currentTimeMillis()
        resetDischargeTempPoints(now, status.temperature)
        val initHwSample = SysfsBatterySampler.sampleHardwareDischarge(context, status.voltageVolts, status.temperature)
        val initPower = initHwSample?.powerWatts ?: 0f
        resetDischargeRealtimeSamples(now, unplugLevel, status.voltageVolts, status.temperature, initPower, true, initHwSample)
        localScreenOffAwakeDurationMs = 0L
        localScreenOffDeepSleepDurationMs = 0L
        localScreenOffAwakeCount = 0
        localScreenOffDeepSleepCount = 0
        localScreenOffHwDrainMah = 0f
        localScreenOffHwEnergyWh = 0f

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val counterUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0
        val editor = prefs.edit()
            .putLong(PREF_KEY_LAST_UNPLUG_TIME, now)
            .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, unplugLevel.coerceIn(0, 100))
            .putFloat(PREF_KEY_LAST_UNPLUG_ENERGY, status.energyWh)
            .putLong("pref_last_archived_unplug_time", 0L)
            .putLong("last_reset_time", now)
            .remove(PREF_KEY_UNPLUG_USAGE_SNAPSHOT)
            .remove(PREF_KEY_UNPLUG_BG_SERVICE_SNAPSHOT)
        if (counterUah > 0) {
            editor.putInt(PREF_KEY_LAST_UNPLUG_CHARGE_COUNTER, counterUah)
        }
        editor.apply()

        // 重置放电周期归档防重标记，开启全新放电周期
        lastArchivedUnplugTime = 0L

        // 记录断电瞬间各应用使用时间基准快照，用于精确计算自拔电以来的实际增量时长
        saveUnplugUsageSnapshot()

        // 若已取得 Shizuku 授权，主动执行底层 dumpsys batterystats --reset 清零
        if (isShizukuAuthorized()) {
            shizukuParser.resetBatteryStats()
        }

        // 开启全新的 RUNNING 放电会话并立即完成首个检查点持久化入库
        startDischargeSession(now, unplugLevel, force)
    }

    /**
     * 开启全新的放电会话并建立 RUNNING 状态的快照，立即执行首次检查点持久化。
     * 具备充电状态守卫：非强制触发模式下，若当前实际处于充电状态，严禁开启放电会话并保存快照。
     *
     * @param unplugTime 拔掉充电器时刻的时间戳毫秒值
     * @param unplugLevel 拔掉充电器时刻的初始电量百分比
     * @param force 是否强制开启放电会话（响应明确的断开电源事件广播时为 true）
     */
    @Synchronized
    fun startDischargeSession(unplugTime: Long, unplugLevel: Int, force: Boolean = false) {
        val status = getCurrentBatteryStatus()
        // 严格守卫：非强制触发模式下，若当前为充电状态，严禁开启放电会话并保存快照
        if (!force && status.isCharging) {
            return
        }

        // 开启新会话前，先将数据库中所有其它未完结的放电草稿彻底物理删除，杜绝脏草稿堆积
        try {
            PowerUsageDbHelper.getInstance(context).deleteRunningRecords(exceptId = unplugTime)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        currentDischargeSessionId = unplugTime
        lastDischargeCheckpointTime = unplugTime
        lastDischargeCheckpointLevel = unplugLevel
        prefs.edit()
            .putLong("pref_current_discharge_session_id", unplugTime)
            .putInt("pref_last_discharge_checkpoint_level", unplugLevel)
            .putLong("pref_last_discharge_checkpoint_time", unplugTime)
            .apply()

        // 异步写入首次 RUNNING 状态快照
        diskIoExecutor.execute {
            checkpointDischargeSession(isFinal = false)
        }
    }

    /**
     * 将当前内存中的放电统计数据增量持久化到当前放电 Session。
     * 保持原地更新同一条记录（以拔电时间戳为唯一 ID），杜绝产生历史碎片。
     * 具备充电状态守卫：如果是日常增量检查点且设备当前处于充电状态，严禁保存为耗电记录。
     * 且耗电历史记录属于放电历史账本，强制其 isCharging 属性为 false。
     *
     * @param isFinal 是否为插电时的最终结案归档（true 为 COMPLETED，false 为 RUNNING 草稿）
     * @return 成功持久化的 [PowerUsageRecord] 实例，若无有效会话、充电状态中或计算异常返回 null
     */
    @Synchronized
    fun checkpointDischargeSession(isFinal: Boolean = false): PowerUsageRecord? {
        ensureDischargeSamplesLoaded()
        val batteryStatus = getCurrentBatteryStatus()
        // 严格守卫：如果是日常增量检查点且设备当前处于充电状态，严禁保存为耗电记录
        if (!isFinal && batteryStatus.isCharging) {
            return null
        }

        var sessionId = currentDischargeSessionId
        if (sessionId <= 0L) {
            sessionId = getLastUnplugTime()
            if (sessionId <= 0L) return null
            currentDischargeSessionId = sessionId
        }

        val now = System.currentTimeMillis()
        val currentLevel = batteryStatus.levelPercent

        return try {
            val timeStr = dateFormatter.get()!!.format(Date(now))
            val currentMode = getSelectedMode()
            val fullPackage = loadPowerData(currentMode)
            val avgWatts = fullPackage.overviewStats.avgPowerWatts
            val durationMs = fullPackage.overviewStats.totalDurationMs

            // 严格守卫：若平均放电功耗 <= 0 且时长大于 1 分钟，说明该区间无真实放电采样或实际处于充电中，严禁保存为耗电历史
            if (avgWatts <= 0.001f && durationMs >= 60_000L) {
                return null
            }

            // 耗电历史快照是记录放电周期的历史账本，强制其 isCharging 属性为 false，严禁保存为充电记录
            // 落库轨迹优先直接使用未降采样的原始物理采样点，避免图表波峰抽稀污染存储与后续能量曲线重算
            val rawStorageSnapshot = if (dischargeRealtimeSamples.size >= 2) {
                dischargeRealtimeSamples.sortedBy { it.timestamp }
            } else {
                null
            }
            val powerRecord = PowerUsageRecord.fromFullPowerPackage(
                fullPackage = fullPackage,
                recordTime = timeStr,
                id = sessionId,
                isCompleted = isFinal,
                lastCheckpointTime = now,
                storageSamplesOverride = rawStorageSnapshot
            ).copy(isCharging = false)
            val powerDbHelper = PowerUsageDbHelper.getInstance(context)
            val insertedRowId = powerDbHelper.insertRecord(powerRecord)
            if (insertedRowId == -1L) {
                return null
            }

            lastDischargeCheckpointTime = now
            if (currentLevel > 0) {
                lastDischargeCheckpointLevel = currentLevel
            }
            prefs.edit()
                .putLong("pref_last_discharge_checkpoint_time", now)
                .putInt("pref_last_discharge_checkpoint_level", lastDischargeCheckpointLevel)
                .apply()

            if (!isFinal) {
                try {
                    evaluateInFlightSocLearning()
                    BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
                } catch (_: Exception) {}
            }
            powerRecord
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 请求执行一次放电 Checkpoint 检查点增量持久化（具备严格防抖节流守卫）。
     *
     * @param force 是否强制跳过 30 秒最小写入间隔检查（如拔电初始、灭屏重要节点或关机广播为 true）
     * @param currentLevel 当前最新的电量百分比（若传入则同时校验 5% 掉电阈值）
     */
    fun requestCheckpoint(force: Boolean = false, currentLevel: Int? = null) {
        val sessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId else getLastUnplugTime()
        if (sessionId <= 0L) return

        val batteryStatus = getCurrentBatteryStatus()
        // 若当前实际在充电，不执行放电会话的普通增量检查点
        if (batteryStatus.isCharging) return

        val now = System.currentTimeMillis()
        val level = currentLevel ?: batteryStatus.levelPercent

        // 1. 若非强制触发，检查 30 秒最小时间防抖窗口
        if (!force && (now - lastDischargeCheckpointTime) < MIN_CHECKPOINT_INTERVAL_MS) {
            return
        }

        // 2. 若传入了电量，检查是否达到 5% 掉电阈值（仅在非强制模式下检查）
        if (!force && lastDischargeCheckpointLevel > 0 && level > 0) {
            val drop = lastDischargeCheckpointLevel - level
            val timeElapsed = now - lastDischargeCheckpointTime
            // 既未掉电达到 5%，时间也未满 15 分钟（900_000L），跳过写入
            if (drop < CHECKPOINT_LEVEL_DROP_THRESHOLD && timeElapsed < 15 * 60_000L) {
                return
            }
        }

        // 3. 提交至单线程后台 I/O 线程池异步执行，绝不阻塞主线程
        diskIoExecutor.execute {
            checkpointDischargeSession(isFinal = false)
        }
    }

    /**
     * 当外部电源连接（插入充电器）时触发，结算并归档上一个放电周期的耗电账本快照，并清空当前放电周期统计数据。
     *
     * @param timestamp 触发连接电源时的时间戳毫秒值，默认取当前系统时间
     * @return 成功归档的耗电快照记录 [PowerUsageRecord]，若未满足归档条件则返回 null
     */
    @Synchronized
    fun onPowerConnected(timestamp: Long = System.currentTimeMillis()): PowerUsageRecord? {
        // 0. 闭合补齐插电边界瞬时快照（含硬件库仑计电荷读数，防止长时息屏后插电缺口丢失终点 Counter）
        ensureDischargeSamplesLoaded()
        val lastSample = dischargeRealtimeSamples.lastOrNull()
        val endCounterUah = SysfsBatterySampler.readValidChargeCounterUah(context)
        if (lastSample != null && ((timestamp - lastSample.timestamp) > 2_000L || lastSample.chargeCounterUah == null) && endCounterUah != null) {
            val endStatus = getCurrentBatteryStatus()
            val startTs = dischargeRealtimeSamples.firstOrNull()?.timestamp ?: timestamp
            dischargeRealtimeSamples.add(
                PowerDischargePoint(
                    timestamp = maxOf(timestamp, lastSample.timestamp + 1L),
                    elapsedHours = ((maxOf(timestamp, lastSample.timestamp + 1L) - startTs).coerceAtLeast(0L)) / 3600000f,
                    batteryLevel = endStatus.levelPercent,
                    voltageVolts = endStatus.voltageVolts,
                    temperature = endStatus.temperature,
                    powerWatts = 0f,
                    isScreenOn = false,
                    provenance = DischargeDataProvenance.UNKNOWN,
                    chargeCounterUah = endCounterUah
                )
            )
        }
        val rawSamplesSnapshot = dischargeRealtimeSamples.toList()

        // 1. 归档上一个放电周期的耗电账本快照（若满足非充电真实放电条件则完结归档）
        val record = archiveDischargeSession(timestamp)
        if (record != null) {
            try {
                BatteryCapacityManager.getInstance(context).onDischargeSessionArchived(record, rawSamplesSnapshot)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 2. 彻底物理清理数据库中所有可能残留的放电中草稿（接入外部电源时必然已结束放电，严禁保存为耗电历史）
        try {
            PowerUsageDbHelper.getInstance(context).deleteRunningRecords()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 3. 彻底重置放电采样点与屏幕/应用使用基准快照，确保充电期间不污染旧放电账本（显式处于充电中）
        resetPowerStats(explicitIsCharging = true)

        return record
    }

    /**
     * 结算并最终归档当前放电周期的完整耗电账本快照（Finalize 入库）。
     * 将 RUNNING 状态更新为 COMPLETED 状态，同时具备无效短时插拔清理与幂等防重守卫。
     * 若在放电周期内电量反而上升（实际在充电）或平均放电功耗为零，严禁保存为耗电记录并清理已有草稿。
     *
     * @param now 触发插电或结算时刻的时间戳毫秒值
     * @return 成功归档的 [PowerUsageRecord] 快照实体，若周期不足 30 秒、充电异常或已归档过则返回 null
     */
    @Synchronized
    fun archiveDischargeSession(now: Long = System.currentTimeMillis()): PowerUsageRecord? {
        val lastUnplugTime = getLastUnplugTime()
        val lastUnplugLevel = getLastUnplugLevel()
        val currentLevel = getCurrentBatteryStatus().levelPercent
        val sessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId else lastUnplugTime
        val dbHelper = PowerUsageDbHelper.getInstance(context)

        // 1. 无效短时拔插防护：若拔电时长不足 30 秒，清除可能已建立的草稿，杜绝碎片垃圾数据
        if (lastUnplugTime <= 0L || (now - lastUnplugTime) <= 30000L) {
            if (sessionId > 0L) {
                try {
                    dbHelper.deleteRecord(sessionId)
                } catch (_: Exception) {}
            }
            currentDischargeSessionId = 0L
            try {
                dbHelper.deleteRunningRecords()
            } catch (_: Exception) {}
            return null
        }

        // 2. 充电状态与电量倒挂防御：若拔电期间电量反而上涨（实际处于充电中），严禁保存为耗电记录
        if (lastUnplugLevel > 0 && currentLevel > lastUnplugLevel) {
            if (sessionId > 0L) {
                try {
                    dbHelper.deleteRecord(sessionId)
                } catch (_: Exception) {}
            }
            currentDischargeSessionId = 0L
            try {
                dbHelper.deleteRunningRecords()
            } catch (_: Exception) {}
            return null
        }

        // 3. 关键幂等防重：同一拔电周期的放电账本只允许归档一次
        if (lastArchivedUnplugTime == lastUnplugTime) {
            try {
                dbHelper.deleteRunningRecords()
            } catch (_: Exception) {}
            return null
        }

        // 4. 充电与零功耗防御：若会话平均放电功耗 <= 0 且时长超过 1 分钟，判定为充电状态无放电采样的无效记录，严禁保存为耗电记录
        val currentMode = getSelectedMode()
        val fullPackage = loadPowerData(currentMode)
        val avgWatts = fullPackage.overviewStats.avgPowerWatts
        val durationMs = fullPackage.overviewStats.totalDurationMs
        if (avgWatts <= 0.001f && durationMs >= 60_000L) {
            if (sessionId > 0L) {
                try {
                    dbHelper.deleteRecord(sessionId)
                } catch (_: Exception) {}
            }
            currentDischargeSessionId = 0L
            try {
                dbHelper.deleteRunningRecords()
            } catch (_: Exception) {}
            return null
        }

        // 5. 执行最终 Checkpoint 并置为 COMPLETED 完结状态
        currentDischargeSessionId = lastUnplugTime
        val finalizedRecord = checkpointDischargeSession(isFinal = true)
        if (finalizedRecord != null) {
            lastArchivedUnplugTime = lastUnplugTime
            currentDischargeSessionId = 0L
            prefs.edit()
                .putLong("pref_last_archived_unplug_time", lastUnplugTime)
                .putLong("pref_current_discharge_session_id", 0L)
                .apply()
            // 6. 将已归档放电周期的时序点送入校验器与 5% SOC 历史能量曲线自学习器（严格满足设定门限方可入档）
            try {
                if (dischargeRealtimeSamples.size >= 2) {
                    val sessionId = if (currentDischargeSessionId > 0L) currentDischargeSessionId else lastUnplugTime
                    ensureSessionLearnedBinsLoaded(sessionId)

                    val targetThreshold = getDischargeSocSpanThreshold()
                    val minRequiredThreshold = if (targetThreshold >= 100) 98.0f else targetThreshold.toFloat()
                    val totalDrop = kotlin.math.abs(finalizedRecord.getStartBatteryLevel() - finalizedRecord.levelPercent)

                    val powerSamples = dischargeRealtimeSamples.map { point ->
                        com.battery.analysis.domain.estimator.model.PowerSample(
                            timestampMs = point.timestamp,
                            voltageVolts = point.voltageVolts,
                            powerWatts = point.powerWatts,
                            batteryLevelPercent = point.batteryLevel.toFloat(),
                            state = if (point.isScreenOn) {
                                com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_ON
                            } else {
                                com.battery.analysis.domain.estimator.model.ScreenPowerState.SCREEN_OFF
                            },
                            temperatureCelsius = point.temperature
                        )
                    }

                    val integrationResult = com.battery.analysis.domain.estimator.DischargeEnergyIntegrator.integrateDischargeSession(powerSamples)
                    val screenOnDrop = integrationResult.binDeltas.values.sumOf { it.coveredSocSpan.toDouble() }.toFloat()

                    // 核心守卫：只有当完结放电周期的纯亮屏掉电真正达到门限时，才允许写入学习曲线档案
                    if (totalDrop >= minRequiredThreshold && screenOnDrop >= minRequiredThreshold && integrationResult.totalIntegratedEnergyWh > 0.05) {
                        val (fccMah, _) = getEffectiveDeviceCapacityWithSource()
                        val isDualCell = com.battery.analysis.manager.CurrentCalibrationManager.isDualCellEnabled(context)
                        val validation = com.battery.analysis.domain.estimator.DischargeSessionValidator.validateDischargeSession(
                            integrationResult = integrationResult,
                            sessionId = sessionId.toString(),
                            effectiveCapacityMah = fccMah.toDouble(),
                            isDualCell = isDualCell
                        )

                        val learner = com.battery.analysis.domain.estimator.SocEnergyCurveLearner.getInstance(context)
                        val remainingComplete = validation.validCompleteSamples.filter { !currentSessionLearnedBins.contains(it.binIndex) }

                        if (remainingComplete.isNotEmpty()) {
                            learner.recordValidatedSamples(remainingComplete, incrementSessionCount = true)
                        } else if (currentSessionLearnedBins.isNotEmpty() || validation.validCompleteSamples.isNotEmpty()) {
                            learner.incrementSessionCount()
                        }
                    }
                    clearSessionLearnedBins(sessionId)
                }
            } catch (_: Exception) {}
        }
        try {
            dbHelper.deleteRunningRecords()
        } catch (_: Exception) {}
        try {
            recalculateDischargeEnergyModel()
            BatteryCapacityManager.getInstance(context).refreshEstimateAsync()
        } catch (_: Exception) {}
        return finalizedRecord
    }

    /**
     * 校验当前放电周期起点与系统最新已归档充电记录的物理闭环，并执行断层自愈校准。
     *
     * 核心物理守恒法则：
     * 若设备当前处于未充电状态，放电周期的真实起点绝不可能早于最近一次已完结充电的结束时间戳。
     * 若本地存储的拔电时间早于最近一次充电结束时间，或落入充电区间内部，
     * 说明拔电事件未被记录或插电时间被误写入了拔电时间，必须立即以最近一次充电的结束时刻与电量对齐。
     *
     * @param currentLevel 当前电池电量百分比
     * @param currentIsCharging 当前系统是否处于充电状态
     * @return 若检测并执行了状态自愈校准则返回 true，否则返回 false
     */
    @Synchronized
    fun reconcileWithLatestChargingRecord(currentLevel: Int, currentIsCharging: Boolean): Boolean {
        if (currentIsCharging) return false
        ensureDischargeSamplesLoaded()

        val chargingDb = com.battery.analysis.db.ChargingHistoryDbHelper.getInstance(context)
        val latestCharge = chargingDb.getAllRecords().firstOrNull() ?: return false
        val chargeEndTs = latestCharge.endTimestamp
        val chargeStartTs = latestCharge.startTimestamp
        if (chargeEndTs <= 0L) return false

        val currentUnplugTs = getLastUnplugTime()

        // 判定异常条件：
        // 1. 未记录拔电时间（<= 0L）；
        // 2. 记录的拔电时间显著早于最近一次充电结束时间（允许 5 秒防抖容差，避免并发插拔广播微秒级先后顺序误差）；
        // 3. 记录的拔电时间落在充电起止时间窗口内；
        // 4. 充电结束时间合法且在合理时间窗口内
        val isAnomaly = (currentUnplugTs <= 0L) ||
                (currentUnplugTs < (chargeEndTs - 5_000L)) ||
                (currentUnplugTs in (chargeStartTs - 60_000L)..(chargeEndTs - 5_000L))

        if (!isAnomaly) return false

        val safeEndLevel = if (latestCharge.endLevel in 1..100) latestCharge.endLevel else currentLevel
        val targetUnplugTime = chargeEndTs
        val targetUnplugLevel = safeEndLevel

        // 1. 修正持久化拔电时刻与电量
        prefs.edit()
            .putLong(PREF_KEY_LAST_UNPLUG_TIME, targetUnplugTime)
            .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, targetUnplugLevel)
            .apply()
        saveUnplugEnergy(targetUnplugLevel)

        // 2. 清除放电采样点中所有早于真实拔电时刻的旧数据（剔除充电期间的残留点）
        synchronized(this) {
            val validSamples = dischargeRealtimeSamples.filter { it.timestamp >= targetUnplugTime }
            dischargeRealtimeSamples.clear()
            dischargeRealtimeSamples.addAll(validSamples)
            if (dischargeRealtimeSamples.isEmpty()) {
                val curStatus = getCurrentBatteryStatus()
                val initPoint = PowerDischargePoint(
                    timestamp = targetUnplugTime,
                    elapsedHours = 0f,
                    batteryLevel = targetUnplugLevel,
                    voltageVolts = curStatus.voltageVolts.coerceAtLeast(0f),
                    temperature = curStatus.temperature,
                    powerWatts = 0f,
                    activeAppIcons = emptyList(),
                    isScreenOn = false,
                    activeAppNames = emptyList()
                )
                dischargeRealtimeSamples.add(initPoint)
            }
            saveDischargeSamplesToPrefsAsync()

            val validTempPoints = dischargeTempPoints.filter { it.first >= targetUnplugTime }
            dischargeTempPoints.clear()
            dischargeTempPoints.addAll(validTempPoints)

            // 对齐累加器基准时间
            if (dischargeAccumulator.lastSampleTs < targetUnplugTime) {
                dischargeAccumulator.lastSampleTs = targetUnplugTime
            }
        }

        // 3. 若有正在运行的放电草稿，若其 ID 早于拔电时刻，清理旧草稿并以真实时刻重新开启
        try {
            val powerDb = PowerUsageDbHelper.getInstance(context)
            val runningRecord = powerDb.getRunningDischargeRecord()
            if (runningRecord != null && runningRecord.id < targetUnplugTime) {
                powerDb.deleteRecord(runningRecord.id)
                currentDischargeSessionId = targetUnplugTime
                startDischargeSession(targetUnplugTime, targetUnplugLevel, force = true)
            }
        } catch (_: Exception) {}

        return true
    }

    /**
     * 校验并自愈放电统计断层状态。
     * 当应用被强杀或长时间离线再次启动时：
     * 1. 若当前设备处于充电状态，严禁将离线草稿保存为耗电历史，直接物理清理所有未完结草稿并重置放电会话；
     * 2. 若当前设备未在充电，且当前电量大于先前记录的拔电基准电量（发生离线充电且未被捕捉到拔电），
     *    自动将拔电基准电量校准为当前电量（或通过 Shizuku 回溯真实拔电时刻），并刷新应用使用基准快照，
     *    防止因负掉电量导致放电功耗失真；
     * 3. 校验并自愈拔电时间早于最近一次充电结束时间的断层；
     * 4. 若拔电时间戳距离当前已超过 48 小时且无底层 dumpsys 支撑，自动平滑对齐基准。
     *
     * @return 若执行了自愈校准返回 true，否则返回 false
     */
    fun checkAndReconcileDischargeState(): Boolean {
        ensureDischargeSamplesLoaded()
        val batterySnapshot = getCurrentBatteryStatus()
        val currentLevel = batterySnapshot.levelPercent
        val isCharging = batterySnapshot.isCharging
        val lastUnplugTime = getLastUnplugTime()
        val lastUnplugLevel = getLastUnplugLevel()
        val now = System.currentTimeMillis()
        var reconciled = false

        // 优先检查并自愈本地是否存在未完结的 RUNNING 放电草稿会话
        val dbHelper = PowerUsageDbHelper.getInstance(context)
        val runningSession = try {
            dbHelper.getRunningDischargeRecord()
        } catch (e: Throwable) {
            android.util.Log.e("PowerUsageManager", "获取进行中放电草稿失败，执行自愈降级", e)
            null
        }
        if (runningSession != null) {
            if (isCharging) {
                // 场景 B：设备当前处于充电状态，严禁将进行中草稿保存为耗电记录，直接物理删除草稿并清理会话
                dbHelper.deleteRecord(runningSession.id)
                dbHelper.deleteRunningRecords()
                currentDischargeSessionId = 0L
                lastArchivedUnplugTime = runningSession.id
                prefs.edit()
                    .putLong("pref_last_archived_unplug_time", runningSession.id)
                    .putLong("pref_current_discharge_session_id", 0L)
                    .putLong(PREF_KEY_LAST_UNPLUG_TIME, 0L)
                    .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, 0)
                    .apply()
                reconciled = true
            } else {
                // 场景 A：当前仍处于放电中，恢复进行中放电会话的上下文，并清理其它残留的旧草稿
                dbHelper.deleteRunningRecords(exceptId = runningSession.id)
                currentDischargeSessionId = runningSession.id
                if (lastUnplugTime <= 0L) {
                    prefs.edit()
                        .putLong(PREF_KEY_LAST_UNPLUG_TIME, runningSession.id)
                        .apply()
                }
            }
        } else if (isCharging) {
            dbHelper.deleteRunningRecords()
        }

        if (!isCharging) {
            // 场景 0：优先执行与最近充电历史记录的交叉物理闭环校验（彻底防止充电时间被误当成放电起点）
            if (reconcileWithLatestChargingRecord(currentLevel, isCharging)) {
                reconciled = true
            }

            // 异常场景：离线期间充过电，导致当前电量高于上次记录的拔电电量
            if (currentLevel > lastUnplugLevel) {
                // 尝试通过 Shizuku 探测真实拔电时刻与电量
                var syncedViaShizuku = false
                if (isShizukuAuthorized()) {
                    try {
                        val stats = shizukuParser.parseChargedBatteryStats(
                            batterySnapshot.voltageVolts,
                            batterySnapshot.temperature,
                            lastUnplugTime,
                            getDischargeTempPoints()
                        )
                        if (stats.detectedUnplugLevel != null && stats.detectedUnplugLevel >= currentLevel) {
                            val detectedTime = if (stats.detectedUnplugTs != null && stats.detectedUnplugTs > 0L) {
                                stats.detectedUnplugTs
                            } else {
                                now - stats.dischargeDurationMs
                            }
                            val shouldAdopt = (lastUnplugTime <= 0L) || (detectedTime > lastUnplugTime && detectedTime <= now)
                            if (shouldAdopt) {
                                prefs.edit()
                                    .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, stats.detectedUnplugLevel)
                                    .putLong(PREF_KEY_LAST_UNPLUG_TIME, detectedTime)
                                    .apply()
                                saveUnplugEnergy(stats.detectedUnplugLevel)
                                saveUnplugUsageSnapshot()
                                syncedViaShizuku = true
                                reconciled = true
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                if (!syncedViaShizuku) {
                    if (lastUnplugLevel > 0 && currentLevel <= lastUnplugLevel + 2) {
                        // 物理化学常态：关机静置 OCV 开路电压自然回弹仅引起 1%~2% 的轻微电量上浮，
                        // 属于真实物理特性而非外部充电。仅校准记录的拔电基准电量，绝不重置放电历史采样点与累加器
                        prefs.edit().putInt(PREF_KEY_LAST_UNPLUG_LEVEL, currentLevel).apply()
                        saveUnplugEnergy(currentLevel)
                        reconciled = true
                    } else {
                        // 普通模式兜底自愈：重置基准电量为当前电量，拔电时间重置为当前时刻
                        onPowerDisconnected(currentLevel)
                        reconciled = true
                    }
                }
            } else if (lastUnplugTime <= 0L || (now - lastUnplugTime) > 48 * 3600000L) {
                // 首次进入无记录或长期未更新拔电时间，自动修正基准
                var syncedViaShizuku = false
                if (isShizukuAuthorized()) {
                    try {
                        val stats = shizukuParser.parseChargedBatteryStats(
                            batterySnapshot.voltageVolts,
                            batterySnapshot.temperature,
                            0L,
                            getDischargeTempPoints()
                        )
                        if (stats.detectedUnplugLevel != null && stats.detectedUnplugLevel >= currentLevel) {
                            val detectedTime = if (stats.detectedUnplugTs != null && stats.detectedUnplugTs > 0L) {
                                stats.detectedUnplugTs
                            } else {
                                now - stats.dischargeDurationMs
                            }
                            val shouldAdopt = (lastUnplugTime <= 0L) || (detectedTime > lastUnplugTime && detectedTime <= now)
                            if (shouldAdopt) {
                                prefs.edit()
                                    .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, stats.detectedUnplugLevel)
                                    .putLong(PREF_KEY_LAST_UNPLUG_TIME, detectedTime)
                                    .apply()
                                saveUnplugEnergy(stats.detectedUnplugLevel)
                                saveUnplugUsageSnapshot()
                                syncedViaShizuku = true
                                reconciled = true
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                if (!syncedViaShizuku) {
                    onPowerDisconnected(currentLevel)
                    reconciled = true
                }
            }
        }

        return reconciled
    }

    /**
     * 保存断开外部电源瞬间系统所有应用的前台使用时长与前台服务时长基准快照。
     * 为自拔电以来的增量计算提供可靠基准，杜绝历史后台服务时长跨周期渗透。
     */
    fun saveUnplugUsageSnapshot() {
        if (!hasUsageStatsPermission()) return
        try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
            val now = System.currentTimeMillis()
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, -1)
            val statsMap = usm.queryAndAggregateUsageStats(cal.timeInMillis, now)
            val fgJson = org.json.JSONObject()
            val bgServiceJson = org.json.JSONObject()
            for ((pkg, usage) in statsMap) {
                if (usage.totalTimeInForeground > 0L) {
                    fgJson.put(pkg, usage.totalTimeInForeground)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && usage.totalTimeForegroundServiceUsed > 0L) {
                    bgServiceJson.put(pkg, usage.totalTimeForegroundServiceUsed)
                }
            }
            prefs.edit()
                .putString(PREF_KEY_UNPLUG_USAGE_SNAPSHOT, fgJson.toString())
                .putString(PREF_KEY_UNPLUG_BG_SERVICE_SNAPSHOT, bgServiceJson.toString())
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * 计算自拔电断开以来各应用真正增加的前台使用时长（毫秒）及最后活跃时间。
     * 严格校验最后活跃时间 lastTimeUsed >= unplugTime，防止历史未使用应用渗透。
     *
     * @return 映射包名到 Pair(增量毫秒数, 最后活跃时间戳) 的字典
     */
    fun getUnplugUsageDeltas(): Map<String, Pair<Long, Long>> {
        val result = mutableMapOf<String, Pair<Long, Long>>()
        if (!hasUsageStatsPermission()) return result

        try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return result
            val now = System.currentTimeMillis()
            val unplugTime = getLastUnplugTime()
            val elapsedSinceUnplug = if (unplugTime > 0L) (now - unplugTime).coerceAtLeast(1000L) else 86400000L
            val startTime = if (unplugTime > 0L) unplugTime else (now - elapsedSinceUnplug)

            // 优先直接通过基于事件状态机的精确查询，获取自拔电/重置以来的各应用真实前台活跃时长
            val preciseTimes = queryPreciseForegroundTimes(usm, startTime, now)
            if (preciseTimes.isNotEmpty()) {
                for ((pkg, timeMs) in preciseTimes) {
                    if (timeMs > 0L) {
                        result[pkg] = Pair(timeMs, now)
                    }
                }
                return result
            }

            // 若事件流无返回（兜底查询 UsageStats），需增加严格的 lastTimeUsed 过滤
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, -1)
            val currentStatsMap = usm.queryAndAggregateUsageStats(cal.timeInMillis, now)

            val snapshotStr = prefs.getString(PREF_KEY_UNPLUG_USAGE_SNAPSHOT, null)
            val snapshotJson = if (!snapshotStr.isNullOrEmpty()) org.json.JSONObject(snapshotStr) else null

            for ((pkg, usage) in currentStatsMap) {
                // 关键校验：必须满足在自拔电/重置以来确实活跃过，杜绝把历史未使用的应用算入当前周期
                if (unplugTime > 0L && usage.lastTimeUsed < unplugTime) {
                    continue
                }

                val currentFg = usage.totalTimeInForeground
                val baselineFg = snapshotJson?.optLong(pkg, 0L) ?: 0L

                val delta = if (snapshotJson != null) {
                    (currentFg - baselineFg).coerceAtLeast(0L)
                } else {
                    if (unplugTime > 0L && usage.lastTimeUsed >= unplugTime) {
                        currentFg.coerceAtMost(elapsedSinceUnplug)
                    } else {
                        0L
                    }
                }

                val finalDelta = delta.coerceAtMost(elapsedSinceUnplug)
                val lastUsed = if (usage.lastTimeUsed > 0L) usage.lastTimeUsed else now
                if (finalDelta > 0L) {
                    result[pkg] = Pair(finalDelta, lastUsed)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return result
    }

    /**
     * 获取最近一次拔掉电源的时间戳（毫秒值）。
     *
     * @return 最近拔电时间戳，若无记录则返回 0L
     */
    fun getLastUnplugTime(): Long {
        return prefs.getLong(PREF_KEY_LAST_UNPLUG_TIME, 0L)
    }

    /**
     * 获取最近一次拔掉电源时的初始电量百分比。
     * 若首次启动尚未产生拔电记录，以当前设备实际电量作为初始基准，避免误判为 100% 导致虚高功耗。
     *
     * @return 拔电时的初始电量百分比
     */
    fun getLastUnplugLevel(): Int {
        val saved = prefs.getInt(PREF_KEY_LAST_UNPLUG_LEVEL, -1)
        return if (saved in 1..100) saved else getCurrentBatteryStatus().levelPercent
    }

    /**
     * 获取最近一次断开电源时的初始电池剩余能量（瓦时 Wh）。
     * 若本地持久化记录有效则优先返回；若无记录但可获取设备基准容量与拔电初始电量，则基于标称工作电压如实折算；
     * 若均无法获取则如实返回 null，忠实反映系统真实状态。
     *
     * @return 拔电时刻的初始剩余能量（Wh），若无有效数据则返回 null
     */
    fun getLastUnplugEnergyWh(): Float? {
        val saved = prefs.getFloat(PREF_KEY_LAST_UNPLUG_ENERGY, -1f)
        if (saved > 0f) {
            val totalWh = getTotalEnergyWh()
            if (totalWh != null && totalWh > 0f && saved > totalWh) {
                val unplugLvl = getLastUnplugLevel()
                if (unplugLvl in 1..100) {
                    val corrected = (unplugLvl / 100f) * totalWh
                    prefs.edit().putFloat(PREF_KEY_LAST_UNPLUG_ENERGY, corrected).apply()
                    return corrected
                }
            }
            return saved
        }
        val effCap = getEffectiveDeviceCapacityMah()
        val unplugLvl = getLastUnplugLevel()
        if (effCap > 0f && unplugLvl in 1..100) {
            val calculated = BatteryEnergyCalculator.calculateRemainingEnergyWh(
                hardwareEnergyNwh = null,
                hardwareChargeCounterUah = null,
                batteryPercent = unplugLvl,
                nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS,
                effectiveCapacityMah = effCap
            )
            if (calculated > 0f) {
                return calculated
            }
        }
        return null
    }

    /**
     * 获取设备电池总容量对应的物理总能量（瓦时 Wh）。
     * 遵循底层物理优先级：优先采用硬件原生能量/电荷计数器反推满电总能量，其次基于设备有效基准容量与标称电压物理折算；
     * 若均无法获取则如实返回 null，忠实反映系统真实状态。
     *
     * @return 设备电池总能量（单位：Wh），若无有效数据则返回 null
     */
    fun getTotalEnergyWh(): Float? {
        return getTotalEnergyInfo()?.totalWh
    }

    /**
     * 获取设备电池物理总能量及底层物理获取方式详情。
     *
     * @return 设备电池总能量详情对象 [com.battery.analysis.util.BatteryTotalEnergyInfo]，若无有效数据则返回 null
     */
    fun getTotalEnergyInfo(): com.battery.analysis.util.BatteryTotalEnergyInfo? {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val nwh = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
        val uah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val (effCap, source) = getEffectiveDeviceCapacityWithSource()
        return BatteryEnergyCalculator.calculateTotalEnergyInfo(
            hardwareEnergyNwh = nwh,
            hardwareChargeCounterUah = uah,
            batteryPercent = level.takeIf { it in 1..100 },
            effectiveCapacityMah = effCap,
            capacitySource = source,
            nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS
        )
    }

    /**
     * 计算并持久化保存拔电时刻的基准能量（瓦时 Wh）。
     *
     * @param unplugLevel 拔电时刻的电量百分比
     */
    fun saveUnplugEnergy(unplugLevel: Int) {
        val effCap = getEffectiveDeviceCapacityMah()
        if (effCap > 0f && unplugLevel in 1..100) {
            val wh = BatteryEnergyCalculator.calculateRemainingEnergyWh(
                hardwareEnergyNwh = null,
                hardwareChargeCounterUah = null,
                batteryPercent = unplugLevel,
                nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS,
                effectiveCapacityMah = effCap
            )
            if (wh > 0f) {
                prefs.edit().putFloat(PREF_KEY_LAST_UNPLUG_ENERGY, wh).apply()
            }
        }
    }

    /**
     * 判断用户是否已完成过耗电统计检测模式的首次选择配置。
     *
     * @return 若已明确选择过模式返回 true，若为首次进入尚未配置返回 false
     */
    fun isPowerModeConfigured(): Boolean {
        return prefs.getBoolean(PREF_KEY_POWER_CONFIGURED, false)
    }

    /**
     * 标记或更新耗电检测模式已完成配置状态。
     *
     * @param configured 是否已完成配置
     */
    fun setPowerModeConfigured(configured: Boolean) {
        prefs.edit().putBoolean(PREF_KEY_POWER_CONFIGURED, configured).apply()
    }

    /**
     * 检查当前系统环境是否已安装 Shizuku 应用程序。
     *
     * @return 若已安装返回 true，未安装或查询异常返回 false
     */
    fun isShizukuInstalled(): Boolean {
        // 优先检查 Binder：若服务已连接运行，则必然已安装
        if (isShizukuRunning()) {
            return true
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    "moe.shizuku.privileged.api",
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            // 兼容性降级：尝试通过 LaunchIntent 确认安装状态
            try {
                context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") != null
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * 获取当前选中的工作模式。
     * 若用户未曾主动配置过偏好，则根据当前设备是否安装 Shizuku 智能选择默认模式：
     * 安装了 Shizuku 则优先使用 [MODE_SHIZUKU]，未安装则降级为 [MODE_NORMAL]。
     *
     * @return 当前生效的工作模式（[MODE_SHIZUKU] 或 [MODE_NORMAL]）
     */
    fun getSelectedMode(): Int {
        val defaultMode = if (isShizukuInstalled()) MODE_SHIZUKU else MODE_NORMAL
        val mode = prefs.getInt(PREF_KEY_POWER_MODE, defaultMode)
        // 防呆校准：若之前记录为 Shizuku 模式但检测到设备未安装 Shizuku，自动降级为普通模式
        return if (mode == MODE_SHIZUKU && !isShizukuInstalled()) {
            MODE_NORMAL
        } else {
            mode
        }
    }

    /**
     * 设置并持久化用户选择的工作模式。
     *
     * @param mode 工作模式（[MODE_SHIZUKU] 或 [MODE_NORMAL]）
     */
    fun setSelectedMode(mode: Int) {
        prefs.edit().putInt(PREF_KEY_POWER_MODE, mode).apply()
    }



    /**
     * 检查 Shizuku 服务当前是否正在运行且已连接。
     *
     * @return 若服务正常返回 true，否则返回 false
     */
    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 检查当前应用是否已被授予 Shizuku 权限（且未被用户主动停用）。
     *
     * @return 若已授权返回 true，否则返回 false
     */
    fun isShizukuAuthorized(): Boolean {
        return ShizukuManager.isAuthorized(context)
    }

    /**
     * 检查当前应用是否已被用户授予“有权查看使用情况的应用”权限。
     *
     * @return 若已授权返回 true，否则返回 false
     */
    fun hasUsageStatsPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * 当取得 Shizuku 权限后，自动通过 ADB Shell 提权为本应用授予系统“使用情况访问权限” (GET_USAGE_STATS)。
     * 免除用户手动跳转系统深层设置界面的繁琐操作，实现开箱即用的高精度前台使用统计。
     * 若已拥有权限则直接短路返回，避免冷启动与每次刷新时无谓执行昂贵的 Shell 子进程。
     *
     * @return 赋权操作后是否已成功拥有使用情况访问权限
     */
    fun grantUsageStatsPermissionViaShizuku(): Boolean {
        // 先验短路检查：若当前应用已拥有使用情况访问权限，立即返回 true，避免耗费 600ms~1500ms 重复执行 Shell 命令
        if (hasUsageStatsPermission()) {
            return true
        }
        if (!isShizukuAuthorized()) {
            return false
        }
        try {
            val pkg = context.packageName
            // 合并为单次 Shell 调用执行，减少两次子进程创建与 Binder 交互开销
            shizukuParser.executeShizukuShellCommand("appops set $pkg GET_USAGE_STATS allow && appops set $pkg android:get_usage_stats allow && pm grant $pkg android.permission.PACKAGE_USAGE_STATS")
        } catch (_: Exception) {
        }
        return hasUsageStatsPermission()
    }

    /**
     * 读取当前系统的实时电池状态参数。
     * 严防漏判充电状态：全面涵盖系统状态、供电类型（AC/USB/无线/Dock）、硬件 Manager 以及充电统计模块。
     *
     * @return 包含当前电量百分比、电压(V)、温度(℃)、能量(Wh)及充电状态的数据快照 [BatteryStatusSnapshot]
     */
    fun getCurrentBatteryStatus(): BatteryStatusSnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (rawLevel >= 0 && scale > 0) {
            rawLevel * 100 / scale
        } else {
            val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (cap in 0..100) cap else 0
        }

        val rawVoltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val voltageVolts = if (rawVoltage > 0) {
            com.battery.analysis.util.BatteryUnitNormalizer.normalizeVoltageVolts(rawVoltage.toLong())
        } else 0f

        val rawTemp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tempCelsius = if (rawTemp > -100) rawTemp / 10f else 0f

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            ?: BatteryManager.BATTERY_STATUS_DISCHARGING
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isBmCharging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val bmService = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bmService?.isCharging == true
        } else false
        val isCharging = (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged > 0 ||
                isBmCharging ||
                ChargingStatsManager.getInstance(context).checkCurrentSystemChargingState().first)

        // 精确计算当前剩余能量（优先硬件计数器，其次多级真实容量推算）
        val hardwareEnergyNwh = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
        val hardwareChargeCounterUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)

        val (effectiveCapacity, capacitySource) = getEffectiveDeviceCapacityWithSource()
        val energyWh = BatteryEnergyCalculator.calculateRemainingEnergyWh(
            hardwareEnergyNwh = hardwareEnergyNwh,
            hardwareChargeCounterUah = hardwareChargeCounterUah,
            batteryPercent = percent,
            nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS,
            effectiveCapacityMah = effectiveCapacity
        )
        val totalEnergyInfo = BatteryEnergyCalculator.calculateTotalEnergyInfo(
            hardwareEnergyNwh = hardwareEnergyNwh,
            hardwareChargeCounterUah = hardwareChargeCounterUah,
            batteryPercent = percent,
            effectiveCapacityMah = effectiveCapacity,
            capacitySource = capacitySource,
            nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS
        )
        val totalEnergyWh = totalEnergyInfo?.totalWh

        return BatteryStatusSnapshot(
            levelPercent = percent,
            voltageVolts = voltageVolts,
            temperature = tempCelsius,
            energyWh = energyWh,
            isCharging = isCharging,
            totalEnergyWh = totalEnergyWh,
            totalEnergyInfo = totalEnergyInfo
        )
    }

    /**
     * 判断当前系统是否处于充电或连接外部电源状态。
     * 综合校验系统底层电池状态广播、插头状态、硬件管理器以及充电统计模块，严防状态漏判。
     *
     * @return 若当前处于充电状态或连接外部电源返回 true，否则返回 false
     */
    fun isDeviceCharging(): Boolean {
        return getCurrentBatteryStatus().isCharging
    }

    @Volatile
    private var cachedEffectiveCapacity: Float? = null
    @Volatile
    private var cachedCapacitySource: String? = null
    @Volatile
    private var lastCapacityCachedTime: Long = 0L

    /**
     * 获取设备有效基准电池容量及其物理获取来源。
     *
     * 优先级策略：
     * 1. 历史数据库中优先按 "Shizuku" 分类获取最新记录的真实满充容量 [HistoryRecord.fullChargeCapacity]（反映真实电池健康衰减）或设计容量；
     * 2. 历史数据库中若无 Shizuku 记录，按 "系统api" 分类获取最新记录的真实满充容量或设计容量；
     * 3. 若数据库中均无有效记录，尝试从系统内置 PowerProfile.xml 反射获取出厂设计容量；
     * 4. 尝试从底层库仑计实时电荷与当前百分比推算满电容量；
     * 5. 若均无法获取则如实返回 0f（严禁伪造假数据）。
     * 内部具备 60 秒轻量内存缓存与单例复用，消除高频统计计算中的重复数据库 I/O 开销与连接泄漏。
     *
     * @return 包含设备有效容量数值（单位：mAh）与来源描述（如“真实满充容量”、“出厂设计容量”等）的键值对 [Pair<Float, String>]
     */
    fun getEffectiveDeviceCapacityWithSource(): Pair<Float, String> {
        val now = SystemClock.elapsedRealtime()
        val cachedCap = cachedEffectiveCapacity
        val cachedSource = cachedCapacitySource
        val currentEstCap = try {
            BatteryCapacityManager.getInstance(context).capacityState.value?.takeIf { it.hasValidCapacity() }?.fullChargeCapacityMah?.toFloat()
        } catch (e: Exception) {
            null
        }

        if (cachedCap != null && cachedSource != null && (now - lastCapacityCachedTime) < 60_000L) {
            if (currentEstCap != null) {
                if (cachedCap == currentEstCap && cachedSource == "预估满电容量") {
                    return Pair(cachedCap, cachedSource)
                }
            } else {
                return Pair(cachedCap, cachedSource)
            }
        }

        var capacity = 0f
        var source = "未知"

        // 0. 优先从 BatteryCapacityManager 获取经过稳健融合算法自学习的预估满电容量（FCC，反映真实电池健康衰减）
        if (currentEstCap != null && currentEstCap > 0f) {
            capacity = currentEstCap
            source = "预估满电容量"
        }

        // 1. 若自学习未就绪，尝试从历史快照记录中获取真实满充容量与设计容量
        if (capacity <= 0f) {
            try {
                val dbHelper = HistoryDbHelper.getInstance(context)
                val latestRecord = dbHelper.getLatestRecord()
                val fcc = latestRecord?.fullChargeCapacity
                if (fcc != null && fcc > 0f) {
                    capacity = fcc
                    source = "真实满充容量"
                } else {
                    val design = latestRecord?.designCapacity
                    if (design != null && design > 0f) {
                        capacity = design
                        source = "出厂设计容量"
                    }
                }
            } catch (e: Exception) {
                // 数据库读取容错
            }
        }

        // 2. 尝试从系统 PowerProfile 反射获取出厂设计容量
        if (capacity <= 0f) {
            val powerProfileCap = NormalApiProvider.getDesignCapacity(context)
            if (powerProfileCap != null && powerProfileCap > 0f) {
                capacity = powerProfileCap
                source = "出厂设计容量"
            }
        }

        // 3. 尝试从底层库仑计实时电荷与当前百分比推算满电容量
        if (capacity <= 0f) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val chargeCounter = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0
            val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (chargeCounter > 0 && level in 1..100) {
                val currentMah = if (chargeCounter < 100000) chargeCounter.toFloat() else chargeCounter / 1000f
                val fullMah = (currentMah / level) * 100f
                if (fullMah > 0f) {
                    capacity = fullMah
                    source = "硬件实时电荷计数器"
                }
            }
        }

        // 4. 若均无法获取则如实返回 0f（不伪造保底数据）
        cachedEffectiveCapacity = capacity
        cachedCapacitySource = source
        lastCapacityCachedTime = now
        return Pair(capacity, source)
    }

    /**
     * 获取设备当前最精准的基准电池容量（优先实际满充容量 FCC，其次设计容量）。
     *
     * @return 设备基准电池容量（单位：mAh）
     */
    fun getEffectiveDeviceCapacityMah(): Float {
        return getEffectiveDeviceCapacityWithSource().first
    }

    /**
     * 加载当前模式下的完整耗电数据（包含各应用耗电列表与三大核心指标）。
     *
     * @param mode 当前指定的工作模式（[MODE_SHIZUKU] 或 [MODE_NORMAL]）
     * @param enableBackgroundStats 是否开启后台统计（默认 false）
     * @return 完整的功耗与应用列表数据包装 [FullPowerDataPackage]
     */
    fun loadPowerData(mode: Int, enableBackgroundStats: Boolean = false): FullPowerDataPackage {
        ensureDischargeSamplesLoaded()
        val batterySnapshot = getCurrentBatteryStatus()
        if (!batterySnapshot.isCharging) {
            reconcileWithLatestChargingRecord(batterySnapshot.levelPercent, batterySnapshot.isCharging)
        }
        val unplugTime = getLastUnplugTime()
        val unplugLevel = getLastUnplugLevel().coerceIn(0, 100)
        val now = System.currentTimeMillis()

        // 1. Shizuku 模式且已获得授权
        if (mode == MODE_SHIZUKU && isShizukuAuthorized()) {
            val stats = shizukuParser.parseChargedBatteryStats(
                batteryVoltageVolts = batterySnapshot.voltageVolts,
                batteryTempCelsius = batterySnapshot.temperature,
                unplugTime = unplugTime,
                localHistoryTempPoints = getDischargeTempPoints(),
                enableBackgroundStats = enableBackgroundStats
            )

            if (stats.appList.isNotEmpty() || stats.dischargeDurationMs > 0L) {
                // 若探测到底层真实拔电时刻与电量，动态同步至本地存储，纠正首次进入缺乏记录时的错误默认值
                var effectiveUnplugLevel = unplugLevel
                var effectiveUnplugTime = unplugTime
                if (stats.detectedUnplugLevel != null && stats.detectedUnplugLevel >= batterySnapshot.levelPercent) {
                    val detectedTs = stats.detectedUnplugTs
                    val shouldAdoptDetected = detectedTs != null && detectedTs > 0L && detectedTs <= now &&
                            (effectiveUnplugTime <= 0L || detectedTs > effectiveUnplugTime)
                    if (shouldAdoptDetected) {
                        effectiveUnplugLevel = stats.detectedUnplugLevel
                        if (detectedTs != null && detectedTs > 0L) {
                            effectiveUnplugTime = detectedTs
                        }
                        prefs.edit()
                            .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, effectiveUnplugLevel)
                            .putLong(PREF_KEY_LAST_UNPLUG_TIME, effectiveUnplugTime)
                            .apply()
                        saveUnplugEnergy(effectiveUnplugLevel)
                    }
                }

                val durationMs = if (effectiveUnplugTime in 1..now && (now - effectiveUnplugTime) <= (48 * 3600_000L)) {
                    (now - effectiveUnplugTime).coerceAtLeast(1000L)
                } else {
                    stats.dischargeDurationMs.coerceAtLeast(1000L)
                }

                val startTs = now - durationMs
                val (appIntervals, screenIntervals) = queryUsageIntervals(startTs, now)

                // 优先通过高精度系统屏幕事件流校准真实亮屏与息屏时长，彻底杜绝息屏时长被误判为 0
                val eventScreenOnMs = calculateScreenOnDurationFromIntervals(screenIntervals, startTs, now)
                val eventScreenOffMs = (durationMs - eventScreenOnMs).coerceAtLeast(0L)

                val screenOnMs: Long
                val screenOffMs: Long
                if (screenIntervals.isNotEmpty() && eventScreenOnMs > 0L) {
                    screenOnMs = eventScreenOnMs.coerceIn(0L, durationMs)
                    screenOffMs = eventScreenOffMs.coerceIn(0L, durationMs)
                } else if (stats.screenOffDurationMs > 0L) {
                    screenOffMs = stats.screenOffDurationMs.coerceAtMost(durationMs)
                    screenOnMs = stats.screenOnDurationMs.coerceIn(0L, (durationMs - screenOffMs).coerceAtLeast(0L))
                } else {
                    screenOnMs = stats.screenOnDurationMs.coerceIn(0L, durationMs)
                    screenOffMs = (durationMs - screenOnMs).coerceAtLeast(0L)
                }

                val screenOnStr = formatDuration(screenOnMs)
                val totalDurationStr = formatDuration(durationMs)
                val durationStr = "$screenOnStr / $totalDurationStr"

                val effectiveCapacity = getEffectiveDeviceCapacityMah()
                // 能量计算统一遵循工业标准与标称工作电压（标压 3.85V），杜绝端电压瞬时压降与回弹波动对累计能耗产生干扰
                val nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS
                val dischargeHours = durationMs / 3600000f
                val screenOnHours = screenOnMs / 3600000f
                val screenOffHours = screenOffMs / 3600000f

                // 起始电量：严格对齐本次放电周期的真实时间窗口（startTs 至 now），杜绝跨周期历史数据污染当前短周期
                val isDetectedUnplugInCurrentPeriod = stats.detectedUnplugTs != null &&
                        stats.detectedUnplugTs in (startTs - 60_000L)..now &&
                        stats.detectedUnplugLevel != null &&
                        stats.detectedUnplugLevel >= batterySnapshot.levelPercent

                val isLocalUnplugInCurrentPeriod = effectiveUnplugTime in (startTs - 60_000L)..now &&
                        effectiveUnplugLevel >= batterySnapshot.levelPercent

                val intervalHistoryMax = stats.historyLevelPoints
                    .filter { it.first in (startTs - 30_000L)..now }
                    .maxOfOrNull { it.second }

                val startLevel = when {
                    isDetectedUnplugInCurrentPeriod -> {
                        stats.detectedUnplugLevel!!
                    }
                    isLocalUnplugInCurrentPeriod -> {
                        effectiveUnplugLevel
                    }
                    intervalHistoryMax != null && intervalHistoryMax >= batterySnapshot.levelPercent -> {
                        intervalHistoryMax
                    }
                    else -> {
                        batterySnapshot.levelPercent
                    }
                }
                val currentLevel = batterySnapshot.levelPercent
                val dropPercent = (startLevel - currentLevel).coerceAtLeast(0)

                // 1. 优先使用系统 dumpsys batterystats 权威连续放电量 computedDrainMah（高精度浮点），
                // 杜绝整数百分比跳变导致的短期虚假功耗尖峰（如 1% 掉电除以微小时长导致虚高 10W+）；
                // 仅在无底层连续放电量记录时，依硬件电荷计数器、应用能耗累加或百分比变化回退
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                val currentCounterUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0
                val lastCounterUah = prefs.getInt(PREF_KEY_LAST_UNPLUG_CHARGE_COUNTER, 0)
                val hwDischargedMah = if (lastCounterUah > 0 && currentCounterUah > 0 && lastCounterUah >= currentCounterUah) {
                    (lastCounterUah - currentCounterUah) / 1000f
                } else {
                    0f
                }

                // 物理守恒底线校验：整机放电量必不小于各应用实耗电量与屏幕硬件耗电量之和（整体大于等于部分之和）
                // 核心防护：若某些应用包含跨周期历史累积时长（如后台 13 小时），在当前放电周期（如 18 秒）内，
                // 其真实消耗必须按当前放电周期时长进行时间窗口归一，杜绝历史能耗污染当前周期引发 89W 虚假尖峰
                val currentPeriodAppEnergyWh = stats.appList.sumOf { item ->
                    val totalAppTimeMs = item.foregroundTimeMs + item.backgroundTimeMs
                    if (totalAppTimeMs > durationMs && totalAppTimeMs > 0L) {
                        (item.energyWh * (durationMs.toDouble() / totalAppTimeMs.toDouble())).coerceAtMost(item.energyWh.toDouble())
                    } else {
                        item.energyWh.toDouble()
                    }
                }.toFloat()
                val appEnergyMah = if (currentPeriodAppEnergyWh > 0f) (currentPeriodAppEnergyWh * 1000f / nominalVoltageVolts) else 0f
                val minPhysicalMah = appEnergyMah + stats.screenDrainMah

                // 真实放电量计算
                val smoothedDropMah = if (dropPercent > 0) {
                    effectiveCapacity * (dropPercent / 100f)
                } else {
                    0f
                }

                // 物理守恒基础：硬件芯片库仑计差值与纯应用前台实耗电量，绝不采用 dumpsys computedDrainMah 软件估算
                val impliedTotalWatts = if (dischargeHours > 0f) (hwDischargedMah * nominalVoltageVolts / 1000f) / dischargeHours else 0f
                val validHwMah = if (hwDischargedMah > 0f) {
                    if (dropPercent > 0 && hwDischargedMah < (smoothedDropMah * 0.3f)) {
                        // 硬件库仑计处于离散步进滞后状态（例如掉电 1% 约 50mAh，库仑计差值却只有微小的 0.1mAh），采纳真实掉电量
                        0f
                    } else if (durationMs >= 30_000L && impliedTotalWatts < 0.02f) {
                        // 放电时间已超 30 秒但库仑计差值折算功率低于静态待机底噪极限（0.02W），说明处于芯片量化未步进盲区，不可作为全周期基准
                        0f
                    } else {
                        hwDischargedMah
                    }
                } else {
                    0f
                }
                val physicalDrainMah = when {
                    validHwMah > 0f -> validHwMah
                    dropPercent > 0 -> maxOf(smoothedDropMah, minPhysicalMah)
                    else -> 0f
                }
                val physicalTotalEnergyWh = (physicalDrainMah * nominalVoltageVolts) / 1000f

                // 硬件时序实时物理微积分：优先使用 In-Flight 常驻累加器（1秒级高频瞬时真实积分，不受图表抽稀影响）
                val acc = getDischargeAccumulator()
                val hasAccData = (acc.screenOnJoules > 0.0 || acc.screenOffJoules > 0.0) && (acc.screenOnDurationMs > 0L || acc.screenOffDurationMs > 0L)

                val recentSamples = getDischargeRealtimeSamples().filter { it.timestamp in (startTs - 60_000L)..now }
                val dischargeStats = computeDischargePowerStats(recentSamples)

                val intTotalEnergyWh: Float
                val intTotalPowerWatts: Float

                val kernelOffEnergyWh = if (stats.screenOffDrainMah > 0f) {
                    (stats.screenOffDrainMah * nominalVoltageVolts) / 1000f
                } else {
                    0f
                }

                // 维护 dumpsys 步进基准：当 kernelOffEnergyWh 发生实质增加时更新基准时长快照
                if (kernelOffEnergyWh > 0f) {
                    if (kernelOffEnergyWh > lastKernelOffEnergyWh + 0.001f || lastKernelOffDurationMs == 0L) {
                        lastKernelOffEnergyWh = kernelOffEnergyWh
                        lastKernelOffDurationMs = stats.screenOffDurationMs
                    }
                }
                val effectiveBaselineDurationMs = if (kernelOffEnergyWh > 0f && lastKernelOffDurationMs > 0L) {
                    lastKernelOffDurationMs
                } else {
                    confirmedScreenOffDurationMs
                }

                val intOnEnergyWh = if (hasAccData) {
                    (acc.screenOnJoules / 3600.0).toFloat()
                } else {
                    dischargeStats?.screenOnDisplayEnergyWh ?: 0f
                }

                val accOffEnergyWh = if (hasAccData && acc.screenOffJoules > 0.0) {
                    (acc.screenOffJoules / 3600.0).toFloat()
                } else {
                    0f
                }
                val sampleOffEnergyWh = dischargeStats?.screenOffDisplayEnergyWh ?: 0f

                val approxOffAvgWatts = if (screenOffHours > 0f && kernelOffEnergyWh > 0f) {
                    kernelOffEnergyWh / screenOffHours
                } else if (dischargeStats != null && dischargeStats.screenOffPowerWatts > 0f) {
                    dischargeStats.screenOffPowerWatts
                } else {
                    0f
                }
                val dynamicStandbyThreshold = maxOf(MAX_QUIESCENT_STANDBY_WATTS, (approxOffAvgWatts * 0.95f).coerceAtMost(0.45f))
                val quiescentWatts = extractQuiescentStandbyWatts(recentSamples, dynamicStandbyThreshold)
                    ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractQuiescentStandbyWatts(getDischargeRealtimeSamples(), dynamicStandbyThreshold) else null

                val offIntegrated = calculateScreenOffEnergyWithDeltaCompensation(
                    screenOffMs = screenOffMs,
                    baselineDurationMs = effectiveBaselineDurationMs,
                    baselineEnergyWh = kernelOffEnergyWh,
                    accOffEnergyWh = accOffEnergyWh,
                    sampleIntegratedOffEnergyWh = sampleOffEnergyWh,
                    localScreenOffHwEnergyWh = localScreenOffHwEnergyWh,
                    quiescentStandbyWatts = quiescentWatts,
                    confirmedScreenOffEnergyWh = confirmedScreenOffEnergyWh,
                    confirmedScreenOffDurationMs = confirmedScreenOffDurationMs
                )

                val safeIntOffEnergyWh = offIntegrated.offEnergyWh
                val safeIntOffPowerWatts = offIntegrated.offPowerWatts

                intTotalEnergyWh = intOnEnergyWh + safeIntOffEnergyWh
                val intOnPowerWatts = if (screenOnHours > 0f) intOnEnergyWh / screenOnHours else 0f
                intTotalPowerWatts = if (dischargeHours > 0f) intTotalEnergyWh / dischargeHours else 0f

                val hasValidHardwareIntegration = hasAccData || (dischargeStats != null &&
                        (intTotalEnergyWh > 0f || intTotalPowerWatts > 0f || intOnPowerWatts > 0f || safeIntOffPowerWatts > 0f))

                var realTotalEnergyWh: Float
                val avgWatts: Float
                val screenOnWatts: Float
                val screenOffWatts: Float
                val onEnergyWh: Float
                val offEnergyWh: Float

                if (hasValidHardwareIntegration) {
                    val minScreenOffEnergy = if (confirmedScreenOffEnergyWh > 0f) confirmedScreenOffEnergyWh else 0f
                    val dualStats = calculateDualAnchorEnergyAndPower(
                        intOnEnergyWh = intOnEnergyWh,
                        intOffEnergyWh = safeIntOffEnergyWh,
                        intTotalEnergyWh = intTotalEnergyWh,
                        intOnPowerWatts = intOnPowerWatts,
                        intOffPowerWatts = safeIntOffPowerWatts,
                        intTotalPowerWatts = intTotalPowerWatts,
                        physicalTotalEnergyWh = physicalTotalEnergyWh,
                        screenOnHours = screenOnHours,
                        screenOffHours = screenOffHours,
                        dischargeHours = dischargeHours,
                        screenOffMs = screenOffMs,
                        nominalVoltageVolts = nominalVoltageVolts,
                        minScreenOffEnergyWh = minScreenOffEnergy
                    )
                    onEnergyWh = dualStats.onEnergyWh
                    offEnergyWh = dualStats.offEnergyWh
                    realTotalEnergyWh = dualStats.totalEnergyWh
                    screenOnWatts = dualStats.screenOnWatts
                    screenOffWatts = dualStats.screenOffWatts
                    avgWatts = dualStats.avgWatts

                    // confirmedScreenOffEnergyWh 统一在后置自底向上物理合成与分解校验完成后更新，防止未校验的 dumpsys 残差提早污染单调性基准
                } else if (physicalTotalEnergyWh > 0f) {
                    // 2. 无硬件连续采样点时，忠实采用系统底层库仑计/掉电量计算的真实物理能耗：
                    if (screenOffHours <= 0f || screenOffMs < 30000L) {
                        offEnergyWh = 0f
                        onEnergyWh = if (intOnEnergyWh > 0f) intOnEnergyWh else physicalTotalEnergyWh
                    } else if (screenOnHours <= 0f) {
                        onEnergyWh = 0f
                        offEnergyWh = if (offIntegrated.offEnergyWh > 0f) offIntegrated.offEnergyWh else physicalTotalEnergyWh
                    } else {
                        val minScreenOffEnergy = if (confirmedScreenOffEnergyWh > 0f) confirmedScreenOffEnergyWh else 0f
                        val rawOffWh = if (offIntegrated.offEnergyWh > 0f) {
                            offIntegrated.offEnergyWh
                        } else if (localScreenOffHwEnergyWh > 0f) {
                            localScreenOffHwEnergyWh
                        } else if (minScreenOffEnergy > 0f) {
                            minScreenOffEnergy
                        } else {
                            // 物理第一性原理：息屏为待机工况（整机待机功耗远低于亮屏），
                            // 绝不可使用时间占比（screenOnHours / dischargeHours）粗暴平分，否则息屏将吞噬超半数放电量。
                            val standbyWatts = ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS
                            (standbyWatts * screenOffHours).coerceAtMost(physicalTotalEnergyWh)
                        }
                        offEnergyWh = maxOf(rawOffWh, minScreenOffEnergy)
                        onEnergyWh = if (intOnEnergyWh > 0f) intOnEnergyWh else (physicalTotalEnergyWh - offEnergyWh).coerceAtLeast(0f)
                    }
                    realTotalEnergyWh = onEnergyWh + offEnergyWh
                    avgWatts = if (dischargeHours > 0f) realTotalEnergyWh / dischargeHours else 0f
                    screenOnWatts = if (screenOnHours > 0f) onEnergyWh / screenOnHours else avgWatts
                    screenOffWatts = if (screenOffHours > 0f) offEnergyWh / screenOffHours else 0f

                    // confirmedScreenOffEnergyWh 统一在后置自底向上物理合成与分解校验完成后更新，防止未校验的 dumpsys 残差提早污染单调性基准
                } else {
                    // 3. 既无硬件采样点且系统无任何掉电量（如刚拔掉充电器数秒内）：真实数值均为 0
                    realTotalEnergyWh = 0f
                    avgWatts = 0f
                    screenOnWatts = 0f
                    screenOffWatts = 0f
                    onEnergyWh = 0f
                    offEnergyWh = 0f
                }

                // 4. 计算理论剩余续航：当前能量 Wh / 对应工况功耗 W（低于 0.05W 显示 "--" 杜绝荒谬的超长续航）
                val energy = batterySnapshot.energyWh
                val remCompositeStr = if (avgWatts >= 0.05f) formatHoursToText(energy / avgWatts) else "--"
                val remScreenOnStr = if (screenOnWatts >= 0.05f) formatHoursToText(energy / screenOnWatts) else "--"
                val remScreenOffStr = if (screenOffWatts >= 0.05f) formatHoursToText(energy / screenOffWatts) else "--"

                // 不限制在亮屏总时长内，上限以本次放电周期的实际总时长 durationMs 为准
                // 若刚拔电或重置（小于5分钟），仅清除明显超出放电总时长的跨周期超大脏数据（>300秒），采样轻微超出则截断为 durationMs
                val maxAllowedMs = durationMs
                val rawAppList = stats.appList.map { item ->
                    if (item.foregroundTimeMs > maxAllowedMs) {
                        if (effectiveUnplugTime > 0L && (now - effectiveUnplugTime) < 300000L && item.foregroundTimeMs > 300000L) {
                            val totalE = item.energyWh
                            item.copy(
                                foregroundTimeMs = 0L,
                                foregroundEnergyWh = 0f,
                                backgroundEnergyWh = totalE,
                                directEnergyWh = totalE
                            )
                        } else {
                            item.copy(foregroundTimeMs = maxAllowedMs)
                        }
                    } else {
                        item
                    }
                }.filter {
                    if (enableBackgroundStats) {
                        it.foregroundTimeMs > 0L || it.backgroundTimeMs > 0L || it.backgroundEnergyWh > 0.001f || it.energyWh > 0.001f || (it.isUninstalledApp() && it.hasEffectiveEnergy())
                    } else {
                        it.foregroundTimeMs > 0L || isAssistantScreenApp(it.packageName) || (it.isUninstalledApp() && it.hasEffectiveEnergy()) || ((it.directEnergyWh ?: 0f) > 0.001f)
                    }
                }

                // 算法：基于应用前台时间切片与硬件时序瞬时采样点（dischargeRealtimeSamples）
                // 采用梯形数值微积分（E = ∫ P(t) dt）精准归集各前台应用的真实物理平均放电功耗与能量，彻底废除 dumpsys 的拼凑模型
                val validatedAppList = calculateAppPowerAndTempWithTimeSlices(
                    appItems = rawAppList,
                    appIntervals = appIntervals,
                    historyTempPoints = stats.historyTempPoints,
                    realtimeSamples = recentSamples,
                    screenOnWatts = screenOnWatts,
                    defaultTempCelsius = batterySnapshot.temperature
                )

                // 4. 后台所有应用能耗、后台真实活跃时长、平均功耗与剩余续航统计
                val rawAllBgEnergyWh = if (enableBackgroundStats) {
                    validatedAppList.sumOf { it.backgroundEnergyWh.toDouble() }.toFloat()
                } else {
                    0f
                }
                // 物理能量守恒天花板：后台所有应用消耗的能量之和，绝不能超过整机息屏待机总放电量
                val maxAllowedBgEnergyWh = if (offEnergyWh > 0f) offEnergyWh else realTotalEnergyWh
                val allBgEnergyWh = if (enableBackgroundStats) rawAllBgEnergyWh.coerceAtMost(maxAllowedBgEnergyWh) else 0f

                // 整机后台放电时长严格从拔电时刻计算：
                // 物理上整机后台待机时长严格对应本次放电周期内的息屏时间 screenOffMs，
                // 且总时长守恒: 亮屏时长 screenOnMs + 息屏/后台时长 screenOffMs == durationMs。
                val rawBgMs = if (enableBackgroundStats) screenOffMs.coerceIn(0L, durationMs) else 0L
                val effectiveBgMs = if (!enableBackgroundStats) {
                    0L
                } else if (rawBgMs >= 1000L) {
                    rawBgMs
                } else if (durationMs > screenOnMs) {
                    (durationMs - screenOnMs).coerceIn(0L, durationMs)
                } else if (allBgEnergyWh > 0.001f) {
                    durationMs
                } else {
                    0L
                }
                val effectiveBgHours = effectiveBgMs / 3600000f
                val calcBgWatts = if (effectiveBgHours > 0f && allBgEnergyWh > 0f) (allBgEnergyWh / effectiveBgHours) else 0f
                val bgWatts = if (!enableBackgroundStats) {
                    0f
                } else if (screenOffWatts > 0.05f && screenOffMs >= 1000L) {
                    minOf(calcBgWatts, screenOffWatts)
                } else if (calcBgWatts >= 0.005f) {
                    if (screenOffWatts > 0f) minOf(calcBgWatts, screenOffWatts) else calcBgWatts
                } else {
                    0f
                }
                val remBackgroundStr = if (enableBackgroundStats && bgWatts >= 0.05f && energy > 0f) formatHoursToText(energy / bgWatts) else "--"
                val bgDurationStr = if (enableBackgroundStats) formatDuration(effectiveBgMs) else "--"

                // 唤醒与深度睡眠分段统计（依据真实底层数据与瞬时硬件采样点科学决议，严禁过度兜底捏造假数据）
                val rawAwake = if (stats.screenOffAwakeDurationMs > 0L) {
                    stats.screenOffAwakeDurationMs
                } else {
                    localScreenOffAwakeDurationMs
                }
                val rawDeepSleep = if (stats.screenOffDeepSleepDurationMs > 0L) {
                    stats.screenOffDeepSleepDurationMs
                } else {
                    localScreenOffDeepSleepDurationMs
                }
                val (awakeMs, deepSleepMs) = resolveScreenOffAwakeAndDeepSleepDurations(
                    screenOffMs = screenOffMs,
                    rawAwakeMs = rawAwake,
                    rawDeepSleepMs = rawDeepSleep,
                    samples = recentSamples.ifEmpty { getDischargeRealtimeSamples() }
                )

                // 自底向上物理微积分前置验证与守恒闭环：
                // 若实测采样点具备纯净硬件底噪与活跃特征，计算自底向上物理合成能量：
                // E_natural = P_quiescent * T_sleep + P_active * T_awake
                val deepSleepHours = deepSleepMs / 3600_000f
                val awakeHours = awakeMs / 3600_000f
                val effectiveBaselineWatts = quiescentWatts
                    ?: extractQuiescentStandbyWatts(recentSamples, dynamicStandbyThreshold)
                    ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractQuiescentStandbyWatts(getDischargeRealtimeSamples(), dynamicStandbyThreshold) else null

                val effectiveActiveWatts = extractActiveStandbyWatts(recentSamples, effectiveBaselineWatts)
                    ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractActiveStandbyWatts(getDischargeRealtimeSamples(), effectiveBaselineWatts) else null

                val kernelAwakeWatts = if (stats.screenOffAwakeDrainMah > 0f && awakeHours > 0f && nominalVoltageVolts > 0f) {
                    (stats.screenOffAwakeDrainMah * nominalVoltageVolts / 1000f) / awakeHours
                } else {
                    null
                }
                val physicalActiveWatts = effectiveActiveWatts
                    ?: if (kernelAwakeWatts != null && kernelAwakeWatts in 0.05f..2.5f) kernelAwakeWatts else null

                val naturalSleepEnergyWh = if (effectiveBaselineWatts != null && deepSleepHours > 0f) effectiveBaselineWatts * deepSleepHours else 0f
                val naturalAwakeEnergyWh = if (physicalActiveWatts != null && awakeHours > 0f) {
                    physicalActiveWatts * awakeHours
                } else if (awakeHours > 0f && offEnergyWh > naturalSleepEnergyWh) {
                    minOf(offEnergyWh - naturalSleepEnergyWh, (effectiveBaselineWatts ?: 0.15f) * 1.5f * awakeHours)
                } else {
                    0f
                }
                val naturalOffEnergyWh = naturalSleepEnergyWh + naturalAwakeEnergyWh

                // 优先采信外部有效息屏实测能耗，无有效能耗时由自底向上物理合成能量兜底，绝不人为设置超低截断压制真实能耗
                val effectiveOffEnergyWh = if (naturalOffEnergyWh > 0f && (offEnergyWh <= 0f || offEnergyWh > naturalOffEnergyWh * 1.15f)) {
                    naturalOffEnergyWh
                } else if (offEnergyWh > 0f) {
                    offEnergyWh
                } else if (effectiveBaselineWatts != null && naturalOffEnergyWh > 0f) {
                    naturalOffEnergyWh
                } else {
                    0f
                }

                val cleanConfirmedDeepSleepEnergyWh = confirmedDeepSleepEnergyWh
                val cleanConfirmedAwakeEnergyWh = confirmedAwakeEnergyWh

                val decomposedOff = calculateScreenOffAwakeAndDeepSleepEnergy(
                    offEnergyWh = effectiveOffEnergyWh,
                    screenOffMs = screenOffMs,
                    deepSleepMs = deepSleepMs,
                    awakeMs = awakeMs,
                    rawSleepDrainMah = stats.screenOffDeepSleepDrainMah,
                    rawAwakeDrainMah = stats.screenOffAwakeDrainMah,
                    samples = recentSamples,
                    nominalVoltageVolts = nominalVoltageVolts,
                    allCycleSamples = getDischargeRealtimeSamples(),
                    confirmedDeepSleepEnergyWh = cleanConfirmedDeepSleepEnergyWh,
                    confirmedDeepSleepDurationMs = confirmedDeepSleepDurationMs,
                    confirmedAwakeEnergyWh = cleanConfirmedAwakeEnergyWh,
                    confirmedAwakeDurationMs = confirmedAwakeDurationMs
                )
                val awakeEnergyWh = decomposedOff.awakeEnergyWh
                val deepSleepEnergyWh = decomposedOff.deepSleepEnergyWh
                val awakePowerWatts = decomposedOff.awakeWatts
                val deepSleepPowerWatts = decomposedOff.deepSleepWatts

                if (decomposedOff.isDecomposedAvailable) {
                    if (deepSleepEnergyWh > 0f && (deepSleepMs >= confirmedDeepSleepDurationMs || confirmedDeepSleepDurationMs == 0L)) {
                        confirmedDeepSleepEnergyWh = maxOf(confirmedDeepSleepEnergyWh, deepSleepEnergyWh)
                        confirmedDeepSleepDurationMs = maxOf(confirmedDeepSleepDurationMs, deepSleepMs)
                    }
                    if (awakeEnergyWh > 0f && (awakeMs >= confirmedAwakeDurationMs || confirmedAwakeDurationMs == 0L)) {
                        confirmedAwakeEnergyWh = maxOf(confirmedAwakeEnergyWh, awakeEnergyWh)
                        confirmedAwakeDurationMs = maxOf(confirmedAwakeDurationMs, awakeMs)
                    }
                }
                if (stats.screenOffDeepSleepDrainMah > 0f) {
                    lastKernelSleepDrainMah = maxOf(lastKernelSleepDrainMah, stats.screenOffDeepSleepDrainMah)
                }
                if (stats.screenOffAwakeDrainMah > 0f) {
                    lastKernelAwakeDrainMah = maxOf(lastKernelAwakeDrainMah, stats.screenOffAwakeDrainMah)
                }

                val finalOffEnergyWh = if (decomposedOff.isDecomposedAvailable && (deepSleepEnergyWh > 0f || awakeEnergyWh > 0f)) {
                    deepSleepEnergyWh + awakeEnergyWh
                } else {
                    effectiveOffEnergyWh
                }
                if (finalOffEnergyWh > 0f && (screenOffMs >= confirmedScreenOffDurationMs || confirmedScreenOffDurationMs == 0L)) {
                    confirmedScreenOffEnergyWh = maxOf(confirmedScreenOffEnergyWh, finalOffEnergyWh)
                    confirmedScreenOffDurationMs = maxOf(confirmedScreenOffDurationMs, screenOffMs)
                }
                val finalScreenOffWatts = if (screenOffHours > 0f && finalOffEnergyWh > 0f) finalOffEnergyWh / screenOffHours else screenOffWatts
                val finalRealTotalEnergyWh = onEnergyWh + finalOffEnergyWh
                val finalAvgWatts = if (dischargeHours > 0f && finalRealTotalEnergyWh > 0f) finalRealTotalEnergyWh / dischargeHours else avgWatts

                val targetCapacityMah = if (stats.capacityMah > 0f) stats.capacityMah else effectiveCapacity
                val (predictedFullWh, _) = BatteryCapacityManager.getInstance(context)
                    .getPredictedFullCapacityWithFallback(
                        fallbackCapacityWh = if (targetCapacityMah > 0f && nominalVoltageVolts > 0f) (targetCapacityMah * nominalVoltageVolts / 1000f) else null,
                        fallbackCapacityMah = targetCapacityMah
                    )
                val nominalTotalWh = predictedFullWh
                    ?: if (targetCapacityMah > 0f && nominalVoltageVolts > 0f) (targetCapacityMah * nominalVoltageVolts / 1000f) else finalRealTotalEnergyWh
                val screenOffPercent = if (nominalTotalWh > 0f && finalOffEnergyWh > 0f) (finalOffEnergyWh / nominalTotalWh) * 100f else 0f
                val screenOnPercent = if (nominalTotalWh > 0f && onEnergyWh > 0f) (onEnergyWh / nominalTotalWh) * 100f else 0f
                val isDecomposedAvailable = decomposedOff.isDecomposedAvailable
                val awakePercent = if (isDecomposedAvailable && nominalTotalWh > 0f && awakeEnergyWh > 0f) (awakeEnergyWh / nominalTotalWh) * 100f else 0f
                val deepSleepPercent = if (isDecomposedAvailable && nominalTotalWh > 0f && deepSleepEnergyWh > 0f) (deepSleepEnergyWh / nominalTotalWh) * 100f else 0f

                val screenOffDrainMah = if (nominalVoltageVolts > 0f) (finalOffEnergyWh * 1000f) / nominalVoltageVolts else 0f
                val screenOnDrainMah = if (nominalVoltageVolts > 0f) (onEnergyWh * 1000f) / nominalVoltageVolts else 0f
                val awakeDrainMah = if (isDecomposedAvailable && nominalVoltageVolts > 0f) (awakeEnergyWh * 1000f) / nominalVoltageVolts else 0f
                val deepSleepDrainMah = if (isDecomposedAvailable && nominalVoltageVolts > 0f) (deepSleepEnergyWh * 1000f) / nominalVoltageVolts else 0f

                val effectiveAwakeCount = stats.totalWakeupCount ?: if (localScreenOffAwakeCount > 0) localScreenOffAwakeCount else null
                val effectiveDeepSleepCount = if (localScreenOffDeepSleepCount > 0) localScreenOffDeepSleepCount else null
                val effectiveScreenOnCount = stats.screenOnCount ?: if (screenIntervals.isNotEmpty()) screenIntervals.size else null

                val screenOffDurStr = formatCompactDuration(screenOffMs)
                val awakeDurStr = formatCompactDuration(awakeMs)
                val deepSleepDurStr = formatCompactDuration(deepSleepMs)

                val overview = PowerOverviewStats(
                    avgPowerWatts = finalAvgWatts,
                    screenOnPowerWatts = screenOnWatts,
                    screenOffPowerWatts = finalScreenOffWatts,
                    backgroundPowerWatts = bgWatts,
                    screenOnDurationText = screenOnStr,
                    screenOffDurationText = screenOffDurStr,
                    totalDurationText = totalDurationStr,
                    backgroundDurationText = bgDurationStr,
                    remainingScreenOnText = remScreenOnStr,
                    remainingCompositeText = remCompositeStr,
                    remainingScreenOffText = remScreenOffStr,
                    remainingBackgroundText = remBackgroundStr,
                    screenOnEnergyWh = onEnergyWh,
                    totalEnergyWh = finalRealTotalEnergyWh,
                    screenOffEnergyWh = finalOffEnergyWh,
                    backgroundEnergyWh = allBgEnergyWh,
                    usedDurationText = durationStr,
                    remainingLifeText = remCompositeStr,
                    screenOnDurationMs = screenOnMs,
                    screenOffDurationMs = screenOffMs,
                    totalDurationMs = durationMs,
                    screenOffAwakeDurationMs = awakeMs,
                    screenOffDeepSleepDurationMs = deepSleepMs,
                    screenOffAwakeDurationText = awakeDurStr,
                    screenOffDeepSleepDurationText = deepSleepDurStr,
                    screenOffAwakeEnergyWh = awakeEnergyWh,
                    screenOffDeepSleepEnergyWh = deepSleepEnergyWh,
                    screenOffAwakePowerWatts = awakePowerWatts,
                    screenOffDeepSleepPowerWatts = deepSleepPowerWatts,
                    screenOffAwakePercent = awakePercent,
                    screenOffDeepSleepPercent = deepSleepPercent,
                    screenOffPercent = screenOffPercent,
                    screenOffDrainMah = screenOffDrainMah,
                    screenOffAwakeDrainMah = awakeDrainMah,
                    screenOffDeepSleepDrainMah = deepSleepDrainMah,
                    isScreenOffDecomposedAvailable = isDecomposedAvailable,
                    screenOnPercent = screenOnPercent,
                    screenOnDrainMah = screenOnDrainMah,
                    screenOffAwakeCount = effectiveAwakeCount,
                    screenOffDeepSleepCount = effectiveDeepSleepCount,
                    screenOnCount = effectiveScreenOnCount
                )

                val points = getDischargeTrendPoints(
                    startLevel = startLevel,
                    currentLevel = batterySnapshot.levelPercent,
                    appItems = validatedAppList,
                    durationMs = durationMs,
                    screenOnDurationMs = screenOnMs,
                    historyLevelPoints = stats.historyLevelPoints,
                    screenOnPowerWatts = screenOnWatts,
                    screenOffPowerWatts = screenOffWatts,
                    historyTempPoints = stats.historyTempPoints,
                    currentVoltageVolts = batterySnapshot.voltageVolts,
                    defaultTempCelsius = batterySnapshot.temperature
                )

                return FullPowerDataPackage(
                    batterySnapshot = batterySnapshot,
                    overviewStats = overview,
                    appList = validatedAppList,
                    trendPoints = points,
                    isShizukuRealData = true,
                    startLevelPercent = startLevel
                )
            }
        }

        // 2. 普通标准模式（基于 UsageStats）或 Shizuku 备用降级
        val appUsageList = getAppUsageStatsList(currentTempCelsius = batterySnapshot.temperature)
        val overview = calculateOverviewStats(batterySnapshot.levelPercent, appUsageList)
        val elapsedMs = if (unplugTime > 0L && (now - unplugTime) < 24 * 3600000L) {
            (now - unplugTime).coerceAtLeast(1000L)
        } else {
            3600000L * 24L
        }
        val normalScreenOnMs = appUsageList.sumOf { it.foregroundTimeMs }.coerceAtMost(elapsedMs)
        val maxAllowedNormalMs = elapsedMs
        val rawNormalList = appUsageList.map { item ->
            val safeFg = if (item.foregroundTimeMs > maxAllowedNormalMs) {
                if (unplugTime > 0L && (now - unplugTime) < 300000L && item.foregroundTimeMs > 300000L) {
                    0L
                } else {
                    maxAllowedNormalMs
                }
            } else {
                item.foregroundTimeMs
            }
            // 单应用放电物理守恒：前台时长与后台时长之和绝不可超过当前周期放电总时长
            val maxBgForApp = (maxAllowedNormalMs - safeFg).coerceAtLeast(0L)
            val safeBg = item.backgroundTimeMs.coerceIn(0L, maxBgForApp)
            item.copy(foregroundTimeMs = safeFg, backgroundTimeMs = safeBg)
        }.filter {
            it.foregroundTimeMs > 0L || isAssistantScreenApp(it.packageName) || (it.isUninstalledApp() && it.hasEffectiveEnergy()) || ((it.directEnergyWh ?: 0f) > 0.001f) || (enableBackgroundStats && (it.backgroundTimeMs > 0L || it.energyWh > 0.001f))
        }

        // 普通模式物理完善：
        // 各前台应用运行时屏幕始终点亮，整机放电速率即为当前亮屏平均功耗。
        val normalScreenWatts = if (overview.screenOnPowerWatts > 0f) {
            overview.screenOnPowerWatts
        } else if (overview.avgPowerWatts > 0f) {
            overview.avgPowerWatts
        } else {
            0f
        }

        // 算法标准：
        // 分 App 功耗与能量严格基于前台独占运行的硬件物理放电采样切片；
        // 后台由于多应用交替唤醒且与射频基带深度交织，单 App 后台只统计运行工时（活跃工时与常驻时长），
        val startTs = now - elapsedMs
        val (appIntervals, _) = queryUsageIntervals(startTs, now)
        val localTempPoints = getDischargeTempPoints()
        val recentSamples = getDischargeRealtimeSamples().filter { it.timestamp in (startTs - 60_000L)..now }

        // 采用前台活跃时间切片与本地硬件瞬时采样点（梯形数值微积分），精准计算各 App 运行时真实放电功耗、能耗与电池温度
        val finalAppList = calculateAppPowerAndTempWithTimeSlices(
            appItems = rawNormalList,
            appIntervals = appIntervals,
            historyTempPoints = localTempPoints,
            realtimeSamples = recentSamples,
            screenOnWatts = normalScreenWatts,
            defaultTempCelsius = batterySnapshot.temperature
        )

        // 重新基于已核验的前后台能量生成精准的普通模式概览卡片指标（确保包含后台平均功耗与能量）
        val finalOverview = calculateOverviewStats(batterySnapshot.levelPercent, finalAppList)

        val startLevel = if (unplugTime > 0L && unplugLevel >= batterySnapshot.levelPercent) unplugLevel else batterySnapshot.levelPercent
        val points = getDischargeTrendPoints(
            startLevel = startLevel,
            currentLevel = batterySnapshot.levelPercent,
            appItems = finalAppList,
            durationMs = elapsedMs,
            screenOnDurationMs = normalScreenOnMs,
            screenOnPowerWatts = finalOverview.screenOnPowerWatts,
            screenOffPowerWatts = finalOverview.screenOffPowerWatts,
            historyTempPoints = localTempPoints,
            currentVoltageVolts = batterySnapshot.voltageVolts,
            defaultTempCelsius = batterySnapshot.temperature
        )

        return FullPowerDataPackage(
            batterySnapshot = batterySnapshot,
            overviewStats = finalOverview,
            appList = finalAppList,
            trendPoints = points,
            isShizukuRealData = false,
            startLevelPercent = startLevel
        )
    }

    /** 内存级当前完整耗电数据包缓存，供应用内页签切换与返回秒级复用 */
    @Volatile
    private var cachedPowerPackage: FullPowerDataPackage? = null

    /** 内存级最近一次 7 天加权放电统计大样本缓存，供界面刷新与平滑器秒级对齐复用 */
    @Volatile
    private var cachedSevenDaysStats: com.battery.analysis.model.SevenDaysDischargeStats? = null

    /** 本地轻量快照缓存文件对象 */
    private val cacheFile: File
        get() = File(context.cacheDir, "power_package_cache.json")

    /**
     * 判断当前是否存在有效的耗电数据包缓存（包含内存缓存与本地磁盘快照）。
     *
     * @return 若存在有效缓存返回 true，否则返回 false
     */
    fun hasCachedPowerPackage(): Boolean {
        if (cachedPowerPackage != null) return true
        val file = cacheFile
        return file.exists() && file.length() > 0L
    }

    /**
     * 获取最近一次刷新成功的完整耗电数据包。
     * 优先从高频内存中直接读取；若进程刚经历冷启动导致内存为空，则尝试从磁盘私有缓存文件中恢复。
     *
     * @return 还原构建的完整耗电数据包 [FullPowerDataPackage]，若无可用缓存或解析失败返回 null
     */
    fun getCachedPowerPackage(): FullPowerDataPackage? {
        cachedPowerPackage?.let { return it }

        val file = cacheFile
        if (!file.exists() || file.length() <= 0L) return null

        return try {
            val jsonStr = file.readText()
            val record = PowerUsageRecord.fromJsonString(jsonStr) ?: return null
            val restoredPackage = record.toFullPowerPackage(context)
            cachedPowerPackage = restoredPackage
            restoredPackage
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 设置并更新最近一次刷新成功的完整耗电数据包。
     * 同步保存在内存中，并在后台异步线程写入应用私有缓存文件供冷启动秒开复用。
     *
     * @param pkg 刚刚完成抓取与渲染的完整耗电数据包 [FullPowerDataPackage]
     */
    fun setCachedPowerPackage(pkg: FullPowerDataPackage) {
        cachedPowerPackage = pkg
        try {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val timeStr = dateFormatter.get()?.format(Date()) ?: ""
                    val record = PowerUsageRecord.fromFullPowerPackage(
                        fullPackage = pkg,
                        recordTime = timeStr,
                        id = System.currentTimeMillis()
                    )
                    cacheFile.writeText(record.toJsonString())
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } catch (_: Exception) {
            // 忽略异常，降级保留内存缓存
        }
    }

    /**
     * 清理当前已缓存的完整耗电数据包（包含内存与磁盘文件）。
     */
    /**
     * 获取内存中缓存的最近一次 7 天加权放电统计大样本实体。
     *
     * @return 缓存的 [com.battery.analysis.model.SevenDaysDischargeStats] 实例，若无缓存返回 null
     */
    fun getCachedSevenDaysStats(): com.battery.analysis.model.SevenDaysDischargeStats? = cachedSevenDaysStats

    /**
     * 设置并更新内存中缓存的最近一次 7 天加权放电统计大样本实体。
     *
     * @param stats 最新的 [com.battery.analysis.model.SevenDaysDischargeStats] 实例，可为空
     */
    fun setCachedSevenDaysStats(stats: com.battery.analysis.model.SevenDaysDischargeStats?) {
        cachedSevenDaysStats = stats
    }

    fun clearCachedPowerPackage() {
        cachedPowerPackage = null
        cachedSevenDaysStats = null
        try {
            val file = cacheFile
            if (file.exists()) {
                file.delete()
            }
        } catch (_: Exception) {}
    }

    /**
     * 针对单个应用程序查询其在当前放电时间段内的后台相关数据（包括精确网络流量、CPU 算力、持锁唤醒、GPS定位与常驻服务）。
     * 该方法仅在用户主动点击具体应用列表项时由后台协程异步调用，按需定向查询，消除全量下拉刷新的性能瓶颈。
     *
     * @param item 被点击的目标应用当前功耗展示实体 [AppPowerUsageItem]
     * @param startTime 统计区间起始时间戳（毫秒）
     * @param endTime 统计区间结束时间戳（毫秒）
     * @return 补充了后台硬件与网络真实统计数据的完整应用实体 [AppPowerUsageItem]
     */
    fun loadSingleAppBackgroundDetails(
        item: AppPowerUsageItem,
        startTime: Long,
        endTime: Long
    ): AppPowerUsageItem {
        val pm = context.packageManager
        val uid = try {
            pm.getApplicationInfo(item.packageName, 0).uid
        } catch (_: Exception) {
            -1
        }
        if (uid <= 0) {
            return item
        }

        // 1. 定向查询该 UID 在指定时间段内的 Wi-Fi 与移动蜂窝真实网络流量（仅针对单 UID）
        val netBytes = networkStatsHelper.getUidNetworkBytes(uid, startTime, endTime)

        // 2. 定向查询该应用在底层 batterystats 中的真实硬件消耗（CPU、持锁、GPS、常驻服务）
        val hwStats = if (isShizukuAuthorized()) {
            shizukuParser.querySingleAppHardwareStats(item.packageName, uid)
        } else {
            null
        }

        val realCpu = hwStats?.getTotalCpuMs() ?: item.cpuTimeMs
        val realWake = hwStats?.wakelockMs ?: item.wakelockTimeMs
        val realGps = hwStats?.gpsMs ?: item.gpsTimeMs
        val realFgs = hwStats?.fgsMs ?: item.fgsDurationMs

        return item.copy(
            networkBytes = if (netBytes > 0L) netBytes else item.networkBytes,
            cpuTimeMs = realCpu,
            wakelockTimeMs = realWake,
            gpsTimeMs = realGps,
            fgsDurationMs = realFgs
        )
    }

    /**
     * 基于内存中后台常驻服务累积的最新物理放电采样点，轻量级刷新各前台应用的时间切片微积分、持续时长与瞬时指标。
     *
     * 该方法完全不调用底层的 dumpsys batterystats 进程，无任何特权 fork 开销，
     * 仅基于内存中的时序物理采样点（[dischargeRealtimeSamples]）重新计算各应用的真实微积分平均功耗与能量，
     * 为前台 UI 提供极致低功耗的秒级动态刷新支持。
     *
     * @param basePackage 界面当前呈现的基础完整耗电数据包
     * @return 包含最新切片微积分应用列表与瞬时指标的更新数据包，若无新采样数据则返回 null
     */
    fun refreshRealtimeDischargePackage(basePackage: FullPowerDataPackage): FullPowerDataPackage? {
        val now = System.currentTimeMillis()
        val allSamples = getDischargeRealtimeSamples()
        if (allSamples.isEmpty()) return null

        val unplugTime = getLastUnplugTime()
        val durationMs = if (unplugTime in 1..now && (now - unplugTime) in 1000L..(48 * 3600_000L)) {
            (now - unplugTime).coerceAtLeast(1000L)
        } else {
            60_000L
        }
        val startTs = now - durationMs
        val recentSamples = allSamples.filter { it.timestamp in (startTs - 60_000L)..now }
        if (recentSamples.isEmpty()) return null

        val currentBattery = getCurrentBatteryStatus()
        val (_, intTotalPowerWatts) = calculatePhysicalIntegratedEnergyAndPower(recentSamples, filterScreenOn = null)
        val (_, intOnPowerWatts) = calculatePhysicalIntegratedEnergyAndPower(recentSamples, filterScreenOn = true)
        val (_, intOffPowerWatts) = calculatePhysicalIntegratedEnergyAndPower(recentSamples, filterScreenOn = false)

        val updatedAppList = calculateAppPowerAndTempWithTimeSlices(
            appItems = basePackage.appList,
            appIntervals = emptyList(),
            historyTempPoints = emptyList(),
            realtimeSamples = recentSamples,
            screenOnWatts = if (intOnPowerWatts > 0.05f) intOnPowerWatts else basePackage.overviewStats.screenOnPowerWatts,
            defaultTempCelsius = currentBattery.temperature
        )

        val newAvgWatts = if (intTotalPowerWatts > 0.05f) intTotalPowerWatts else basePackage.overviewStats.avgPowerWatts
        val newScreenOnWatts = if (intOnPowerWatts > 0.05f) intOnPowerWatts else basePackage.overviewStats.screenOnPowerWatts
        val newScreenOffWatts = if (intOffPowerWatts > 0.05f) intOffPowerWatts else basePackage.overviewStats.screenOffPowerWatts

        val updatedOverview = basePackage.overviewStats.copy(
            avgPowerWatts = newAvgWatts,
            screenOnPowerWatts = newScreenOnWatts,
            screenOffPowerWatts = newScreenOffWatts
        )

        val updatedSnapshot = basePackage.batterySnapshot.copy(
            voltageVolts = currentBattery.voltageVolts,
            temperature = currentBattery.temperature,
            levelPercent = currentBattery.levelPercent
        )

        return basePackage.copy(
            batterySnapshot = updatedSnapshot,
            overviewStats = updatedOverview,
            appList = updatedAppList
        )
    }

    /**
     * 检查指定包名是否为用户具有明确前台交互 UI 的系统级组件（如通话界面、负一屏、系统设置、文档选择器等）。
     * 严格排除 ADB Shell、权限控制器、YOYO 建议后台服务等无独立用户交互界面的系统底层进程。
     *
     * @param packageName 待检查的应用程序包名
     * @return 若属于用户前台交互系统组件返回 true，否则返回 false
     */
    fun isInteractiveSystemApp(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val lower = packageName.lowercase()
        // 严格过滤系统底层守护、ADB Shell、权限控制器、YOYO 建议后台服务、游戏管家等
        if (com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(packageName)) {
            return false
        }
        // 电话通话前台界面
        val isInCallApp = lower == "com.android.incallui" ||
                lower == "com.google.android.dialer" ||
                lower == "com.samsung.android.incallui" ||
                lower.contains(".incallui") ||
                lower.contains(".dialer")
        // 负一屏前台界面
        val isAssistant = isAssistantScreenApp(packageName)
        // 核心系统工具与前台组件
        val isSystemUtility = lower.contains("settings") ||
                lower.contains("camera") ||
                lower.contains("gallery") ||
                lower.contains("share") ||
                lower.contains("intentresolver") ||
                lower.contains("documentsui") ||
                lower.contains("packageinstaller") ||
                lower.contains("filemanager")

        return isInCallApp || isAssistant || isSystemUtility
    }

    /**
     * 检查指定包名是否属于负一屏前台交互界面组件。
     * 包含荣耀/华为 hiboard（负一屏全屏渲染主进程）、小米 personalassistant、OPPO assistantscreen、
     * vivo assistant 等各大 OEM 真实负一屏界面。
     * 严格排除 YOYO 建议 / 智慧感知后台服务（com.hihonor.intelligent / com.huawei.intelligent），
     * 杜绝桌面常驻建议卡片和后台引擎被误识别为负一屏全屏应用。
     *
     * @param packageName 待检查的应用程序包名
     * @return 若属于真实负一屏交互界面组件返回 true，否则返回 false
     */
    fun isAssistantScreenApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.lowercase()
        return lower == "com.hihonor.hiboard" ||
                lower == "com.huawei.hiboard" ||
                lower == "com.miui.personalassistant" ||
                lower == "com.coloros.assistantscreen" ||
                lower == "com.vivo.assistant" ||
                lower.contains("hiboard") ||
                lower.contains("personalassistant") ||
                lower.contains("assistantscreen")
    }

    /**
     * 判断指定包名是否为用户应用（三方应用、可更新系统应用、有桌面启动入口、属于桌面启动器或具备前台交互的系统组件）。
     *
     * @param packageName 目标包名
     * @return 若为用户交互应用返回 true，否则返回 false
     */
    fun isUserInstalledApp(packageName: String): Boolean {
        if (AppPowerUsageItem.isUninstalledPackage(packageName)) {
            return true
        }
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val hasLauncher = pm.getLaunchIntentForPackage(packageName) != null
            val isHome = isHomeLauncher(packageName)
            val isInteractiveSys = isInteractiveSystemApp(packageName)
            !isSystem || isUpdatedSystem || hasLauncher || isHome || isInteractiveSys
        } catch (_: Exception) {
            // 若系统已查无此包（已卸载），若在本地磁盘有图标/名称持久化缓存或属于有效第三方包名，如实判定为用户应用
            if (AppIconCacheManager.getSavedAppName(context, packageName) != null ||
                AppIconCacheManager.hasAppIcon(context, packageName) ||
                (packageName.contains(".") && !packageName.startsWith("android") && !packageName.startsWith("com.android."))) {
                !isInteractiveSystemApp(packageName)
            } else {
                isInteractiveSystemApp(packageName)
            }
        }
    }

    @Volatile
    private var cachedDefaultHomePackage: String? = null
    private val homeLauncherCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 获取当前系统默认桌面（Home Launcher）包名。
     * 优先直接读取静态缓存；若未命中则通过 PackageManager 解析 Intent.CATEGORY_HOME 意图，
     * 确保秒级精准获取当前生效的系统桌面包名（如荣耀桌面 com.hihonor.android.launcher）。
     *
     * @return 默认桌面启动器包名，若无法解析则返回 null
     */
    fun getDefaultHomeLauncherPackage(): String? {
        val cached = cachedDefaultHomePackage
        if (!cached.isNullOrEmpty()) return cached

        return try {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolveInfo = pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val pkg = resolveInfo?.activityInfo?.packageName
            if (!pkg.isNullOrEmpty() && pkg != "android") {
                cachedDefaultHomePackage = pkg
                homeLauncherCache[pkg] = true
                pkg
            } else {
                val resolveInfos = pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                val found = resolveInfos.firstOrNull {
                    val p = it.activityInfo?.packageName ?: ""
                    p.isNotEmpty() && p != "android"
                }?.activityInfo?.packageName
                if (!found.isNullOrEmpty()) {
                    cachedDefaultHomePackage = found
                    homeLauncherCache[found] = true
                }
                found
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 检查指定包名是否为系统内置或当前的桌面启动器（Launcher / Home）。
     * 内部具备高性能 ConcurrentHashMap 内存缓存，彻底消除高频遍历时的跨进程 Binder IPC 开销。
     *
     * @param packageName 目标应用包名
     * @return 若为桌面启动器返回 true，否则返回 false
     */
    fun isHomeLauncher(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val cached = homeLauncherCache[packageName]
        if (cached != null) return cached

        val defaultHome = getDefaultHomeLauncherPackage()
        if (defaultHome == packageName) {
            homeLauncherCache[packageName] = true
            return true
        }

        val isHome = try {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolveInfos = pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolveInfos.any { it.activityInfo?.packageName == packageName } ||
                    packageName.contains("launcher", ignoreCase = true) ||
                    packageName.contains("home", ignoreCase = true)
        } catch (_: Exception) {
            packageName.contains("launcher", ignoreCase = true) ||
                    packageName.contains("home", ignoreCase = true)
        }
        homeLauncherCache[packageName] = isHome
        return isHome
    }

    /**
     * 判断指定包名是否为游戏应用。
     * 优先从内存缓存中获取；若未命中则通过 PackageManager 检查系统内置类别 CATEGORY_GAME 或应用清单中的 FLAG_IS_GAME 标识；
     * 并容错检查常见游戏特质包名（如包含 .game、.clash 等）。
     *
     * @param packageName 目标应用包名
     * @return 若为游戏应用返回 true，否则返回 false
     */
    @Suppress("DEPRECATION")
    fun isGameApp(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val cached = gameAppCache[packageName]
        if (cached != null) return cached

        val result = try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val isCatGame = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                appInfo.category == ApplicationInfo.CATEGORY_GAME
            } else {
                false
            }
            val isFlagGame = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            val isNameGame = packageName.contains(".game", ignoreCase = true) ||
                    packageName.contains(".clash", ignoreCase = true)
            isCatGame || isFlagGame || isNameGame
        } catch (_: Exception) {
            packageName.contains(".game", ignoreCase = true) ||
                    packageName.contains(".clash", ignoreCase = true)
        }
        gameAppCache[packageName] = result
        return result
    }

    /**
     * 基于 UsageEvents 精准提取指定时间区间 [startTime, endTime] 内各应用的前台活跃毫秒数。
     * 采用严格的单前台应用生命周期状态机，仅认准真实 ACTIVITY_RESUMED 至 ACTIVITY_PAUSED。
     * 针对熄屏再亮屏直接进入应用、小窗/画中画导航、弹窗切换等复杂场景，严格保持前台应用连续性，
     * 绝不盲目判定为系统桌面 Launcher，彻底根除高德地图等第三方应用时长被桌面窃取的致命缺陷。
     *
     * @param usm UsageStatsManager 实例
     * @param startTime 统计起始时间戳（毫秒）
     * @param endTime 统计结束时间戳（毫秒）
     * @return 包名对应的前台活跃时长（毫秒）映射表
     */
    fun queryPreciseForegroundTimes(
        usm: UsageStatsManager,
        startTime: Long,
        endTime: Long
    ): Map<String, Long> {
        val resultMap = mutableMapOf<String, Long>()
        if (startTime >= endTime) return resultMap

        try {
            // 向前回溯探测在 startTime 瞬间正处于前台活跃状态的应用（最多回溯 15 分钟）
            val lookbackStart = (startTime - 15 * 60 * 1000L).coerceAtLeast(0L)
            val events = usm.queryEvents(lookbackStart, endTime)
            val event = UsageEvents.Event()
            var currentForegroundPkg: String? = null
            var currentForegroundStartTs: Long = 0L
            var lastActivePkgBeforeScreenOff: String? = null

            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName
                val ts = event.timeStamp

                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> {
                        if (!pkg.isNullOrEmpty() && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(pkg)) {
                            if (currentForegroundPkg != null) {
                                val activeStart = maxOf(currentForegroundStartTs, startTime)
                                val activeEnd = minOf(ts, endTime)
                                if (activeEnd > activeStart) {
                                    resultMap[currentForegroundPkg] = (resultMap[currentForegroundPkg] ?: 0L) + (activeEnd - activeStart)
                                }
                            }
                            currentForegroundPkg = pkg
                            currentForegroundStartTs = ts
                            lastActivePkgBeforeScreenOff = pkg
                        }
                    }
                    UsageEvents.Event.ACTIVITY_PAUSED -> {
                        if (currentForegroundPkg == pkg) {
                            val activeStart = maxOf(currentForegroundStartTs, startTime)
                            val activeEnd = minOf(ts, endTime)
                            if (activeEnd > activeStart) {
                                resultMap[pkg] = (resultMap[pkg] ?: 0L) + (activeEnd - activeStart)
                            }
                            // 切出当前应用后置空前台，等待下一 RESUMED 事件或系统桌面显式 Resume 事件；
                            // 严禁监听 ACTIVITY_STOPPED，避免应用内多 Activity 切页转场时旧 Activity 停止导致当前前台状态被误杀置空；
                            // 同时保留 lastActivePkgBeforeScreenOff，以便在息屏后重新点亮时无缝恢复该应用
                            currentForegroundPkg = null
                            currentForegroundStartTs = 0L
                        }
                    }
                    UsageEvents.Event.USER_INTERACTION -> {
                        if (!pkg.isNullOrEmpty()) {
                            if (isAssistantScreenApp(pkg) && currentForegroundPkg != pkg) {
                                // 负一屏产生交互事件：确立负一屏为前台
                                if (currentForegroundPkg != null) {
                                    val activeStart = maxOf(currentForegroundStartTs, startTime)
                                    val activeEnd = minOf(ts, endTime)
                                    if (activeEnd > activeStart) {
                                        resultMap[currentForegroundPkg] = (resultMap[currentForegroundPkg] ?: 0L) + (activeEnd - activeStart)
                                    }
                                }
                                currentForegroundPkg = pkg
                                currentForegroundStartTs = ts
                            } else if (currentForegroundPkg != null && isAssistantScreenApp(currentForegroundPkg) && isHomeLauncher(pkg)) {
                                // 用户从负一屏回到桌面产生交互：切断负一屏前台活跃
                                val activeStart = maxOf(currentForegroundStartTs, startTime)
                                val activeEnd = minOf(ts, endTime)
                                if (activeEnd > activeStart) {
                                    resultMap[currentForegroundPkg] = (resultMap[currentForegroundPkg] ?: 0L) + (activeEnd - activeStart)
                                }
                                currentForegroundPkg = pkg
                                currentForegroundStartTs = ts
                            }
                        }
                    }
                    UsageEvents.Event.SCREEN_INTERACTIVE -> {
                        // 屏幕点亮瞬间：若灭屏前存在活跃应用且尚未收到新 Resume 事件，继承该应用（如熄屏前的高德导航或阅读），
                        // 绝不盲目归属给系统桌面，杜绝直接点亮屏幕时桌面时长异常膨胀
                        if (currentForegroundPkg == null && !lastActivePkgBeforeScreenOff.isNullOrEmpty()) {
                            currentForegroundPkg = lastActivePkgBeforeScreenOff
                            currentForegroundStartTs = ts
                        }
                    }
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                        if (currentForegroundPkg != null) {
                            val activeStart = maxOf(currentForegroundStartTs, startTime)
                            val activeEnd = minOf(ts, endTime)
                            if (activeEnd > activeStart) {
                                resultMap[currentForegroundPkg] = (resultMap[currentForegroundPkg] ?: 0L) + (activeEnd - activeStart)
                            }
                            lastActivePkgBeforeScreenOff = currentForegroundPkg
                            currentForegroundPkg = null
                            currentForegroundStartTs = 0L
                        }
                    }
                }
            }

            // 处理在 endTime 时刻仍然驻留前台的应用（包含桌面）
            if (currentForegroundPkg != null) {
                val activeStart = maxOf(currentForegroundStartTs, startTime)
                val activeEnd = endTime
                if (activeEnd > activeStart) {
                    resultMap[currentForegroundPkg] = (resultMap[currentForegroundPkg] ?: 0L) + (activeEnd - activeStart)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 关键融合：若系统 UsageStats 缺失负一屏或交互系统组件的前台记录，但硬件物理采样已记录真实工时，
        // 将其实打实补充进结果映射表，忠实反映真实工时，绝不人为削弱或篡改桌面启动器的正常活跃时长
        val realtimeMap = synchronized(this) { appRealtimeEnergyMap.toMap() }
        for ((pkg, acc) in realtimeMap) {
            if (com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(pkg)) continue
            if ((isAssistantScreenApp(pkg) || isInteractiveSystemApp(pkg)) && acc.durationMs > 0L) {
                val currentMs = resultMap[pkg] ?: 0L
                if (acc.durationMs > currentMs) {
                    resultMap[pkg] = acc.durationMs
                }
            }
        }

        return resultMap
    }

    /**
     * 基于 UsageEvents 事件流精准查询指定时间区间内各应用前台服务（后台运行保活）的真实活跃耗时（毫秒）。
     * 严格从 startTime（拔电时刻）开始截取，彻底杜绝把拔电前的历史前台服务累积时间计入当前放电周期。
     *
     * @param usm 系统 UsageStatsManager 实例
     * @param startTime 统计起始时间戳（毫秒，通常为断开外部电源的瞬间）
     * @param endTime 统计结束时间戳（毫秒，通常为当前系统时间）
     * @return 包名对应的前台服务运行活跃时长（毫秒）映射表
     */
    fun queryPreciseForegroundServiceTimes(
        usm: UsageStatsManager,
        startTime: Long,
        endTime: Long
    ): Map<String, Long> {
        val resultMap = mutableMapOf<String, Long>()
        if (startTime >= endTime || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return resultMap

        try {
            val lookbackStart = (startTime - 15 * 60 * 1000L).coerceAtLeast(0L)
            val events = usm.queryEvents(lookbackStart, endTime)
            val event = UsageEvents.Event()
            val runningServiceStartMap = mutableMapOf<String, Long>()

            val eventFgStart = 19 // UsageEvents.Event.FOREGROUND_SERVICE_START
            val eventFgStop = 20  // UsageEvents.Event.FOREGROUND_SERVICE_STOP

            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                val ts = event.timeStamp

                when (event.eventType) {
                    eventFgStart -> {
                        runningServiceStartMap[pkg] = ts
                    }
                    eventFgStop -> {
                        val startTs = runningServiceStartMap.remove(pkg)
                        if (startTs != null) {
                            val activeStart = maxOf(startTs, startTime)
                            val activeEnd = minOf(ts, endTime)
                            if (activeEnd > activeStart) {
                                resultMap[pkg] = (resultMap[pkg] ?: 0L) + (activeEnd - activeStart)
                            }
                        }
                    }
                }
            }

            // 处理在 endTime 时刻仍然处于运行中的前台服务
            for ((pkg, startTs) in runningServiceStartMap) {
                val activeStart = maxOf(startTs, startTime)
                val activeEnd = endTime
                if (activeEnd > activeStart) {
                    resultMap[pkg] = (resultMap[pkg] ?: 0L) + (activeEnd - activeStart)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return resultMap
    }

    /**
     * 基于 UsageStatsManager 获取普通模式下的应用使用场景与耗电排行列表。
     * 若存在有效的拔电时间戳，则仅截取断电以来的应用使用数据；否则统计过去 24 小时。
     *
     * @param customStartTime 可选的自定义统计起始时间戳（毫秒）
     * @param currentTempCelsius 可选的当前电池温度（摄氏度），用于校准应用平均与最高运行温度
     * @return 应用耗电列表 [List<AppPowerUsageItem>]
     */
    fun getAppUsageStatsList(
        customStartTime: Long? = null,
        currentTempCelsius: Float? = null
    ): List<AppPowerUsageItem> {
        val pm = context.packageManager
        val resultList = mutableListOf<AppPowerUsageItem>()

        if (hasUsageStatsPermission()) {
            val unplugTime = getLastUnplugTime()
            val now = System.currentTimeMillis()
            val startTime = customStartTime ?: if (unplugTime > 0L) unplugTime else (now - 86400000L)
            val elapsedMs = (now - startTime).coerceAtLeast(1000L)

            // 优先通过自拔电以来的精确增量数据
            val deltas = getUnplugUsageDeltas()
            val bgServiceTimes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                    val eventTimes = if (usm != null) queryPreciseForegroundServiceTimes(usm, startTime, now) else emptyMap()
                    if (eventTimes.isNotEmpty()) {
                        eventTimes
                    } else if (usm != null) {
                        val bgSnapshotStr = prefs.getString(PREF_KEY_UNPLUG_BG_SERVICE_SNAPSHOT, null)
                        val bgSnapshotJson = if (!bgSnapshotStr.isNullOrEmpty()) org.json.JSONObject(bgSnapshotStr) else null
                        val cal = Calendar.getInstance()
                        cal.add(Calendar.DAY_OF_YEAR, -1)
                        val currentStats = usm.queryAndAggregateUsageStats(cal.timeInMillis, now)
                        val deltaMap = mutableMapOf<String, Long>()
                        for ((pkg, usage) in currentStats) {
                            val curService = usage.totalTimeForegroundServiceUsed
                            val baseline = bgSnapshotJson?.optLong(pkg, 0L) ?: 0L
                            val diff = if (bgSnapshotJson != null) (curService - baseline).coerceAtLeast(0L) else 0L
                            if (diff > 0L) {
                                deltaMap[pkg] = diff
                            }
                        }
                        deltaMap
                    } else {
                        emptyMap()
                    }
                } catch (_: Exception) {
                    emptyMap()
                }
            } else {
                emptyMap()
            }

            if (deltas.isNotEmpty()) {
                val baseTemp = (currentTempCelsius ?: getCurrentBatteryStatus().temperature)
                val formattedBaseTemp = (Math.round(baseTemp * 10f) / 10f)
                for ((pkgName, pair) in deltas) {
                    val timeMs = pair.first.coerceAtMost(elapsedMs)
                    val lastUsed = pair.second
                    if (timeMs > 0L && isUserInstalledApp(pkgName)) {
                        try {
                            val appInfo = pm.getApplicationInfo(pkgName, 0)
                            val appName = pm.getApplicationLabel(appInfo).toString()

                            val avgTemp = formattedBaseTemp
                            val maxTemp = formattedBaseTemp

                            val serviceBgMs = bgServiceTimes[pkgName] ?: 0L
                            // 物理时间守恒：应用在本次放电周期内的后台服务存活时间，上限不超过当前周期的非前台时长
                            val maxAllowedBg = (elapsedMs - timeMs).coerceAtLeast(0L)
                            val effectiveFgsMs = serviceBgMs.coerceIn(0L, maxAllowedBg)
                            val activeBgMs = effectiveFgsMs

                            // 不再使用包名哈希伪随机功耗。时长数据为精确采集，
                            // avgPowerWatts 与能量字段将在 loadPowerData 计算整机功耗后按前台时长占比分配。
                            resultList.add(
                                AppPowerUsageItem(
                                    packageName = pkgName,
                                    appName = appName,
                                    icon = null,
                                    foregroundTimeMs = timeMs,
                                    avgPowerWatts = 0f,
                                    avgTemperature = avgTemp,
                                    maxTemperature = maxTemp,
                                    lastUsedTimeMs = lastUsed,
                                    directEnergyWh = null,
                                    backgroundTimeMs = activeBgMs,
                                    foregroundEnergyWh = 0f,
                                    backgroundEnergyWh = 0f,
                                    fgsDurationMs = effectiveFgsMs
                                )
                            )
                        } catch (_: PackageManager.NameNotFoundException) {
                            val fallbackName = if (pkgName.contains(".")) {
                                context.getString(com.battery.analysis.R.string.power_uninstalled_app_with_pkg, pkgName.substringAfterLast('.'))
                            } else {
                                context.getString(com.battery.analysis.R.string.power_uninstalled_app)
                            }
                            val avgTemp = formattedBaseTemp
                            val maxTemp = formattedBaseTemp
                            val serviceBgMs = bgServiceTimes[pkgName] ?: 0L
                            val maxAllowedBg = (elapsedMs - timeMs).coerceAtLeast(0L)
                            val effectiveFgsMs = serviceBgMs.coerceIn(0L, maxAllowedBg)

                            resultList.add(
                                AppPowerUsageItem(
                                    packageName = pkgName,
                                    appName = fallbackName,
                                    icon = null,
                                    foregroundTimeMs = timeMs,
                                    avgPowerWatts = 0f,
                                    avgTemperature = avgTemp,
                                    maxTemperature = maxTemp,
                                    lastUsedTimeMs = lastUsed,
                                    directEnergyWh = null,
                                    backgroundTimeMs = effectiveFgsMs,
                                    foregroundEnergyWh = 0f,
                                    backgroundEnergyWh = 0f,
                                    fgsDurationMs = effectiveFgsMs
                                )
                            )
                        }
                    }
                }
            }

            // 补充在硬件瞬时采样中记录、但系统 UsageStats 缺失的交互式系统组件（如负一屏、电话等）
            val realtimeAccMap = synchronized(this) { appRealtimeEnergyMap.toMap() }
            val existingPkgs = resultList.map { it.packageName }.toSet()

            for ((pkg, acc) in realtimeAccMap) {
                if (com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(pkg)) continue
                if (!existingPkgs.contains(pkg) && (isAssistantScreenApp(pkg) || isInteractiveSystemApp(pkg)) && acc.durationMs > 0L) {
                    val safeDuration = acc.durationMs.coerceAtMost(elapsedMs)
                    if (safeDuration <= 0L) continue
                    try {
                        val appInfo = pm.getApplicationInfo(pkg, 0)
                        val appName = pm.getApplicationLabel(appInfo).toString()
                        val baseTemp = (currentTempCelsius ?: getCurrentBatteryStatus().temperature)
                        val formattedBaseTemp = (Math.round(baseTemp * 10f) / 10f)

                        resultList.add(
                            AppPowerUsageItem(
                                packageName = pkg,
                                appName = appName,
                                icon = null,
                                foregroundTimeMs = safeDuration,
                                avgPowerWatts = 0f,
                                avgTemperature = formattedBaseTemp,
                                maxTemperature = formattedBaseTemp,
                                lastUsedTimeMs = now,
                                directEnergyWh = null,
                                backgroundTimeMs = 0L,
                                foregroundEnergyWh = 0f,
                                backgroundEnergyWh = 0f,
                                fgsDurationMs = 0L
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }

        resultList.sortByDescending { it.foregroundTimeMs }
        return resultList
    }

    /**
     * 基于应用前台时间切片与底层时序硬件放电采样点（dischargeRealtimeSamples / historyTempPoints），
     * 采用梯形数值微积分（E = ∫ P(t) dt）精准计算各前台应用运行期间的真实物理放电平均功耗、消耗能量与真实温度。
     * 算法标准：将整机电池在各应用前台活跃区间的物理瞬时放电功率进行微积分归集，
     * 彻底废除 dumpsys 的静态 UID 能耗与屏幕底座估算拼凑。纯后台运行应用仅统计工时，功耗与能量归零。
     *
     * @param appItems 原始解析出的应用耗电实体列表
     * @param appIntervals 各应用的前台活跃时间切片区间列表
     * @param historyTempPoints 系统底层记录的时序温度采样点列表（时间戳 -> 摄氏度）
     * @param realtimeSamples 硬件放电时序瞬时采样点列表（时间戳、电压、瞬时放电功率、亮屏状态等）
     * @param screenOnWatts 整机亮屏综合平均功耗（单位：W，用于极短时长未命中采样点时的基准保底）
     * @param defaultTempCelsius 默认/基准电池温度（摄氏度）
     * @return 经过梯形数值微积分与切片温度归集后的应用耗电实体列表 [List<AppPowerUsageItem>]
     */
    private fun calculateAppPowerAndTempWithTimeSlices(
        appItems: List<AppPowerUsageItem>,
        appIntervals: List<AppActivityInterval>,
        historyTempPoints: List<Pair<Long, Float>>,
        realtimeSamples: List<PowerDischargePoint>,
        screenOnWatts: Float,
        defaultTempCelsius: Float
    ): List<AppPowerUsageItem> {
        val intervalMap = appIntervals.groupBy { it.packageName }

        // 微积分聚合器
        class SliceAccumulator {
            var sampledDurationMs: Long = 0L
            var sampledEnergyWs: Double = 0.0 // 瓦秒 W*s
            var tempDurationMs: Long = 0L
            var weightedTempSum: Double = 0.0
            var maxTempCelsius: Float? = null
        }
        val appSliceMap = mutableMapOf<String, SliceAccumulator>()

        val sortedSamples = realtimeSamples.sortedBy { it.timestamp }
        if (sortedSamples.size >= 2) {
            var prev = sortedSamples[0]
            for (i in 1 until sortedSamples.size) {
                val curr = sortedSamples[i]
                val dt = curr.timestamp - prev.timestamp

                // 仅对屏幕点亮状态且合理时间间隔（1ms ~ 120s）进行前台切片连续梯形微积分，
                // 严禁将息屏休眠切片（0.1W~0.2W）计入前台应用累加器，彻底杜绝应用 AVG 功耗被待机低功耗严重拉低跳变
                val isScreenActive = prev.isScreenOn && curr.isScreenOn
                if (isScreenActive && dt in 1L..120_000L) {
                    val sliceStart = prev.timestamp
                    val sliceEnd = curr.timestamp
                    val midTs = (sliceStart + sliceEnd) / 2
                    val avgPower = (prev.powerWatts + curr.powerWatts) * 0.5
                    val avgT = (prev.temperature + curr.temperature) * 0.5
                    val stepMax = maxOf(prev.temperature, curr.temperature)

                    // 1. 优先检查当前物理采样点是否明确记录了前台应用（如负一屏、电话等交互组件）
                    val samplePkg = curr.packageName?.takeIf { it.isNotEmpty() } ?: prev.packageName?.takeIf { it.isNotEmpty() }
                    val isSampleAssistantOrSpecial = samplePkg != null && (isAssistantScreenApp(samplePkg) || isInteractiveSystemApp(samplePkg))

                    val overlappingIntervals = appIntervals.filter { interval ->
                        maxOf(sliceStart, interval.startTs) < minOf(sliceEnd, interval.endTs)
                    }

                    if (isSampleAssistantOrSpecial && samplePkg != null) {
                        // 物理事实优先：硬件采样在当前物理瞬时精准捕捉到了负一屏或系统电话，
                        // 无论系统 UsageStats 此时是否记录了桌面 Launcher 大区间，此物理切片均归属该交互组件，杜绝被桌面全盘吞噬
                        val acc = appSliceMap.getOrPut(samplePkg) { SliceAccumulator() }
                        val dEnergyWs = avgPower * (dt / 1000.0)
                        acc.sampledDurationMs += dt
                        acc.sampledEnergyWs += dEnergyWs
                        acc.tempDurationMs += dt
                        acc.weightedTempSum += avgT * dt
                        val currentMax = acc.maxTempCelsius
                        acc.maxTempCelsius = if (currentMax == null) stepMax else maxOf(currentMax, stepMax)
                    } else if (overlappingIntervals.isNotEmpty()) {
                        var allocatedOverlapMs = 0L
                        for (interval in overlappingIntervals) {
                            val overlapStart = maxOf(sliceStart, interval.startTs)
                            val overlapEnd = minOf(sliceEnd, interval.endTs)
                            val overlapMs = (overlapEnd - overlapStart).coerceAtLeast(0L)
                            if (overlapMs > 0L) {
                                allocatedOverlapMs += overlapMs
                                val acc = appSliceMap.getOrPut(interval.packageName) { SliceAccumulator() }
                                val dEnergyWs = avgPower * (overlapMs / 1000.0)
                                acc.sampledDurationMs += overlapMs
                                acc.sampledEnergyWs += dEnergyWs
                                acc.tempDurationMs += overlapMs
                                acc.weightedTempSum += avgT * overlapMs
                                val currentMax = acc.maxTempCelsius
                                acc.maxTempCelsius = if (currentMax == null) stepMax else maxOf(currentMax, stepMax)
                            }
                        }
                        // 若重叠分配后仍有剩余未覆盖的时间切片，且处于亮屏状态，优先归入采样点包名，未命中任何应用时归集为系统界面与桌面待机
                        val remainingMs = dt - allocatedOverlapMs
                        if (remainingMs > 0L) {
                            val fallbackPkg = curr.packageName?.takeIf { it.isNotEmpty() } ?: prev.packageName?.takeIf { it.isNotEmpty() }
                            val effectivePkg = if (fallbackPkg != null && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(fallbackPkg) && !overlappingIntervals.any { it.packageName == fallbackPkg }) {
                                fallbackPkg
                            } else {
                                com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
                            }
                            val acc = appSliceMap.getOrPut(effectivePkg) { SliceAccumulator() }
                            val dEnergyWs = avgPower * (remainingMs / 1000.0)
                            acc.sampledDurationMs += remainingMs
                            acc.sampledEnergyWs += dEnergyWs
                            acc.tempDurationMs += remainingMs
                            acc.weightedTempSum += avgT * remainingMs
                            val currentMax = acc.maxTempCelsius
                            acc.maxTempCelsius = if (currentMax == null) stepMax else maxOf(currentMax, stepMax)
                        }
                    } else {
                        // 2. 无重叠区间时（如 UsageStats 未采集到或未授权）：亮屏状态下使用采样点前台包名，未命中任何应用时如实归集为“系统界面 / 桌面待机”
                        val matchedPkg = curr.packageName?.takeIf { it.isNotEmpty() }
                            ?: prev.packageName?.takeIf { it.isNotEmpty() }
                            ?: appIntervals.firstOrNull { midTs in it.startTs..it.endTs }?.packageName

                        val effectivePkg = if (matchedPkg != null && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(matchedPkg)) {
                            matchedPkg
                        } else {
                            com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
                        }

                        val acc = appSliceMap.getOrPut(effectivePkg) { SliceAccumulator() }
                        val dEnergyWs = avgPower * (dt / 1000.0)
                        acc.sampledDurationMs += dt
                        acc.sampledEnergyWs += dEnergyWs
                        acc.tempDurationMs += dt
                        acc.weightedTempSum += avgT * dt
                        val currentMax = acc.maxTempCelsius
                        acc.maxTempCelsius = if (currentMax == null) stepMax else maxOf(currentMax, stepMax)
                    }
                }
                prev = curr
            }
        }

        // 针对单点采样落入区间的补充统计（必须为亮屏状态点）
        if (sortedSamples.isNotEmpty()) {
            for (sample in sortedSamples) {
                if (sample.powerWatts > 0f && sample.isScreenOn) {
                    for (interval in appIntervals) {
                        if (sample.timestamp in interval.startTs..interval.endTs) {
                            val acc = appSliceMap.getOrPut(interval.packageName) { SliceAccumulator() }
                            if (acc.sampledDurationMs <= 0L) {
                                val intervalDurationMs = (interval.endTs - interval.startTs).coerceAtLeast(1L)
                                acc.sampledDurationMs = intervalDurationMs
                                acc.sampledEnergyWs = sample.powerWatts * (intervalDurationMs / 1000.0)
                            }
                            if (acc.maxTempCelsius == null) {
                                acc.maxTempCelsius = sample.temperature
                            }
                        }
                    }
                    if (!sample.packageName.isNullOrEmpty() && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(sample.packageName)) {
                        val acc = appSliceMap.getOrPut(sample.packageName) { SliceAccumulator() }
                        if (acc.maxTempCelsius == null) {
                            acc.maxTempCelsius = sample.temperature
                        }
                    }
                }
            }
        }

        val realtimeAccMap = synchronized(this) { appRealtimeEnergyMap.toMap() }

        val mappedItems = appItems.map { item ->
            val acc = appSliceMap[item.packageName]
            val realtimeAcc = realtimeAccMap[item.packageName]

            // 关键：针对负一屏或交互式系统组件，优先采纳硬件放电采样实测壁钟工时（realtimeAcc.durationMs / acc.sampledDurationMs 与 item.foregroundTimeMs 的真实最大值），杜绝时长严重缩水
            val isAssistantOrSpecial = isAssistantScreenApp(item.packageName) || isInteractiveSystemApp(item.packageName)
            val sampleDuration = maxOf(realtimeAcc?.durationMs ?: 0L, acc?.sampledDurationMs ?: 0L)
            val effectiveFgMs = if (isAssistantOrSpecial && sampleDuration > 0L) {
                maxOf(item.foregroundTimeMs, sampleDuration)
            } else if (item.foregroundTimeMs > 0L) {
                item.foregroundTimeMs
            } else if (sampleDuration > 0L) {
                sampleDuration
            } else {
                0L
            }

            val fgHours = if (effectiveFgMs > 0L) effectiveFgMs / 3600000f else 0f
            val finalFgWatts: Float
            val finalFgEnergy: Float

            if (effectiveFgMs > 0L) {
                if (realtimeAcc != null && realtimeAcc.durationMs > 0L && realtimeAcc.energyJoules > 0.0) {
                    // 1. 优先采用运行时即刻累加的真实硬件微积分（1秒级高频瞬时真实积分，绝不受历史图表抽稀影响）
                    val sampledWatts = (realtimeAcc.energyJoules / (realtimeAcc.durationMs / 1000.0)).toFloat()
                    finalFgWatts = (Math.round(sampledWatts * 100f) / 100f).coerceAtLeast(0f)
                    finalFgEnergy = (finalFgWatts * fgHours).coerceAtLeast(0f)
                } else if (acc != null && acc.sampledDurationMs > 0L && acc.sampledEnergyWs > 0.0) {
                    // 2. 采样切片时间区间匹配的梯形微积分真实功率
                    val sampledWatts = (acc.sampledEnergyWs / (acc.sampledDurationMs / 1000.0)).toFloat()
                    finalFgWatts = (Math.round(sampledWatts * 100f) / 100f).coerceAtLeast(0f)
                    finalFgEnergy = (finalFgWatts * fgHours).coerceAtLeast(0f)
                } else {
                    // 3. 短时运行应用：在活跃时间区间窗口内查找真实瞬时采样均值
                    val appIntervalList = intervalMap[item.packageName] ?: emptyList()
                    val windowSamples = if (appIntervalList.isNotEmpty()) {
                        sortedSamples.filter { sample ->
                            sample.isScreenOn && sample.powerWatts > 0f &&
                                appIntervalList.any { interval ->
                                    sample.timestamp in (interval.startTs - 1500L)..(interval.endTs + 1500L)
                                }
                        }
                    } else {
                        val refTs = item.lastUsedTimeMs
                        val windowStart = refTs - effectiveFgMs - 1500L
                        val windowEnd = refTs + 1500L
                        sortedSamples.filter { it.isScreenOn && it.powerWatts > 0f && it.timestamp in windowStart..windowEnd }
                    }
                    val windowAvgWatts = if (windowSamples.isNotEmpty()) {
                        windowSamples.map { it.powerWatts }.average().toFloat()
                    } else {
                        null
                    }

                    val selfCalcWatts = if (item.foregroundPowerWatts > 0.05f) {
                        item.foregroundPowerWatts
                    } else if (item.foregroundEnergyWh > 0.0001f && fgHours > 0f) {
                        (item.foregroundEnergyWh / fgHours).toFloat()
                    } else if (item.avgPowerWatts > 0.05f && !isHomeLauncher(item.packageName)) {
                        item.avgPowerWatts
                    } else {
                        null
                    }

                    // 严格遵循真实物理数据原则：若无硬件采样且无底层权威指标，不人为保底成整机亮屏功耗（杜绝全员雷同 1.85W）
                    val detectedWatts = windowAvgWatts ?: selfCalcWatts ?: 0f
                    finalFgWatts = (Math.round(detectedWatts * 100f) / 100f).coerceAtLeast(0f)
                    finalFgEnergy = (finalFgWatts * fgHours).coerceAtLeast(0f)
                }
            } else {
                finalFgWatts = 0f
                finalFgEnergy = if (item.foregroundEnergyWh > 0f) item.foregroundEnergyWh else (item.directEnergyWh ?: 0f)
            }

            // 计算真实电池温度（优先采用该应用运行时实测加权平均温度与最高温度）
            val avgTemp: Float
            val maxTemp: Float
            if (realtimeAcc != null && realtimeAcc.durationMs > 0L && realtimeAcc.tempWeightSum > 0.0) {
                val rawAvg = (realtimeAcc.tempWeightSum / realtimeAcc.durationMs.toDouble()).toFloat()
                avgTemp = (Math.round(rawAvg * 10f) / 10f)
                maxTemp = (Math.round(realtimeAcc.maxTempCelsius * 10f) / 10f).coerceAtLeast(avgTemp)
            } else if (acc != null && acc.tempDurationMs > 0L) {
                val rawAvg = (acc.weightedTempSum / acc.tempDurationMs.toDouble()).toFloat()
                avgTemp = (Math.round(rawAvg * 10f) / 10f)
                maxTemp = (Math.round((acc.maxTempCelsius ?: avgTemp) * 10f) / 10f).coerceAtLeast(avgTemp)
            } else {
                val intervals = intervalMap[item.packageName] ?: emptyList()
                val matchedTemps = if (intervals.isNotEmpty() && historyTempPoints.isNotEmpty()) {
                    historyTempPoints.filter { (ts, _) ->
                        intervals.any { interval -> ts in (interval.startTs - 1500L)..(interval.endTs + 1500L) }
                    }.map { it.second }
                } else {
                    emptyList()
                }
                if (matchedTemps.isNotEmpty()) {
                    val rawAvg = matchedTemps.average().toFloat()
                    val rawMax = matchedTemps.maxOrNull() ?: rawAvg
                    avgTemp = (Math.round(rawAvg * 10f) / 10f)
                    maxTemp = (Math.round(rawMax * 10f) / 10f).coerceAtLeast(avgTemp)
                } else if (historyTempPoints.isNotEmpty()) {
                    val refTs = intervals.lastOrNull()?.endTs ?: item.lastUsedTimeMs
                    // 仅当历史温度点与应用运行时间在合理邻近范围（如 5 分钟内）时才采用，杜绝数小时前的 App 被打上当前高温
                    val closest = historyTempPoints.minByOrNull { Math.abs(it.first - refTs) }
                    if (closest != null && Math.abs(closest.first - refTs) <= 300_000L) {
                        val formattedTemp = (Math.round(closest.second * 10f) / 10f)
                        avgTemp = formattedTemp
                        maxTemp = formattedTemp
                    } else {
                        avgTemp = 0f
                        maxTemp = 0f
                    }
                } else {
                    avgTemp = 0f
                    maxTemp = 0f
                }
            }

            item.copy(
                foregroundTimeMs = effectiveFgMs,
                avgPowerWatts = if (effectiveFgMs > 0L) finalFgWatts else item.avgPowerWatts,
                foregroundPowerWatts = finalFgWatts,
                backgroundPowerWatts = item.backgroundPowerWatts,
                avgTemperature = avgTemp,
                maxTemperature = maxTemp,
                foregroundEnergyWh = finalFgEnergy,
                backgroundEnergyWh = item.backgroundEnergyWh,
                directEnergyWh = if (effectiveFgMs > 0L) finalFgEnergy else item.directEnergyWh
            )
        }.toMutableList()

        val existingPkgs = mappedItems.map { it.packageName }.toMutableSet()

        // 4. 补全在硬件瞬时采样切片或即时累加器中记录、但在系统 UsageStats 中缺失的应用（如负一屏、电话等）
        val allSamplePkgs = (appSliceMap.keys + realtimeAccMap.keys).toSet()
        for (pkg in allSamplePkgs) {
            if (existingPkgs.contains(pkg)) continue
            val isStandbyPkg = pkg == com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
            if (!isStandbyPkg && com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(pkg)) continue
            if (!isStandbyPkg && !isInteractiveSystemApp(pkg) && !isUserInstalledApp(pkg)) continue

            val realtimeAcc = realtimeAccMap[pkg]
            val sliceAcc = appSliceMap[pkg]

            val durationMs = if (realtimeAcc != null && realtimeAcc.durationMs > 0L) {
                realtimeAcc.durationMs
            } else {
                sliceAcc?.sampledDurationMs ?: 0L
            }
            if (durationMs <= 0L) continue
            // 严格要求：负一屏与系统界面待机只要有真实工时即展示；普通应用或其它系统组件必须有至少 2 秒的真实持续运行工时，杜绝 1 秒幽灵切片
            if (!isAssistantScreenApp(pkg) && !isStandbyPkg && durationMs < 2000L) continue

            val energyWs = if (realtimeAcc != null && realtimeAcc.energyJoules > 0.0) {
                realtimeAcc.energyJoules
            } else {
                sliceAcc?.sampledEnergyWs ?: 0.0
            }

            val fgHours = durationMs / 3600000f
            val sampledWatts = if (durationMs > 0L && energyWs > 0.0) {
                (energyWs / (durationMs / 1000.0)).toFloat()
            } else {
                0f
            }
            val finalFgWatts = (Math.round(sampledWatts * 100f) / 100f).coerceAtLeast(0f)
            val finalFgEnergy = (finalFgWatts * fgHours).coerceAtLeast(0f)

            val avgTemp: Float
            val maxTemp: Float
            if (realtimeAcc != null && realtimeAcc.durationMs > 0L && realtimeAcc.tempWeightSum > 0.0) {
                val rawAvg = (realtimeAcc.tempWeightSum / realtimeAcc.durationMs.toDouble()).toFloat()
                avgTemp = (Math.round(rawAvg * 10f) / 10f)
                maxTemp = (Math.round(realtimeAcc.maxTempCelsius * 10f) / 10f).coerceAtLeast(avgTemp)
            } else if (sliceAcc != null && sliceAcc.tempDurationMs > 0L) {
                val rawAvg = (sliceAcc.weightedTempSum / sliceAcc.tempDurationMs.toDouble()).toFloat()
                avgTemp = (Math.round(rawAvg * 10f) / 10f)
                maxTemp = (Math.round((sliceAcc.maxTempCelsius ?: avgTemp) * 10f) / 10f).coerceAtLeast(avgTemp)
            } else {
                avgTemp = defaultTempCelsius
                maxTemp = defaultTempCelsius
            }

            val (_, name, _) = getAppInfo(pkg)
            val newItem = AppPowerUsageItem(
                packageName = pkg,
                appName = name,
                icon = null,
                foregroundTimeMs = durationMs,
                avgPowerWatts = finalFgWatts,
                avgTemperature = avgTemp,
                maxTemperature = maxTemp,
                lastUsedTimeMs = sortedSamples.lastOrNull { it.packageName == pkg }?.timestamp ?: System.currentTimeMillis(),
                directEnergyWh = finalFgEnergy,
                backgroundTimeMs = 0L,
                foregroundEnergyWh = finalFgEnergy,
                backgroundEnergyWh = 0f,
                foregroundPowerWatts = finalFgWatts,
                backgroundPowerWatts = 0f,
                fgsDurationMs = 0L
            )
            mappedItems.add(newItem)
            existingPkgs.add(pkg)
        }

        // 6. 负一屏同构条目聚合（如荣耀 hiboard 与 intelligent 协同运作时，统一聚合为一个完整“负一屏”主条目）
        val assistantItems = mappedItems.filter { isAssistantScreenApp(it.packageName) }
        val consolidatedItems = if (assistantItems.size > 1) {
            val nonAssistantItems = mappedItems.filterNot { isAssistantScreenApp(it.packageName) }.toMutableList()
            val totalFgMs = assistantItems.sumOf { it.foregroundTimeMs }
            val totalBgMs = assistantItems.sumOf { it.backgroundTimeMs }
            val totalFgEnergy = assistantItems.sumOf { it.foregroundEnergyWh.toDouble() }.toFloat()
            val totalBgEnergy = assistantItems.sumOf { it.backgroundEnergyWh.toDouble() }.toFloat()
            val totalDirectEnergy = assistantItems.sumOf { (it.directEnergyWh ?: 0f).toDouble() }.toFloat()
            val totalFgHours = totalFgMs / 3600000f
            val consolidatedWatts = if (totalFgHours > 0f) {
                (totalFgEnergy / totalFgHours).coerceAtLeast(0f)
            } else {
                assistantItems.map { it.avgPowerWatts }.filter { it > 0f }.average().toFloat().takeIf { !it.isNaN() } ?: 0f
            }
            val validTemps = assistantItems.map { it.avgTemperature }.filter { it > 0f }
            val consolidatedAvgTemp = if (validTemps.isNotEmpty()) validTemps.average().toFloat() else defaultTempCelsius
            val consolidatedMaxTemp = assistantItems.map { it.maxTemperature }.filter { it > 0f }.maxOrNull() ?: consolidatedAvgTemp
            val primaryItem = assistantItems.firstOrNull { it.packageName.contains("hiboard") } ?: assistantItems.first()

            val mergedAssistant = primaryItem.copy(
                appName = "负一屏",
                foregroundTimeMs = totalFgMs,
                backgroundTimeMs = totalBgMs,
                foregroundEnergyWh = totalFgEnergy,
                backgroundEnergyWh = totalBgEnergy,
                directEnergyWh = totalDirectEnergy,
                avgPowerWatts = (Math.round(consolidatedWatts * 100f) / 100f).coerceAtLeast(0f),
                foregroundPowerWatts = (Math.round(consolidatedWatts * 100f) / 100f).coerceAtLeast(0f),
                avgTemperature = (Math.round(consolidatedAvgTemp * 10f) / 10f),
                maxTemperature = (Math.round(consolidatedMaxTemp * 10f) / 10f),
                lastUsedTimeMs = assistantItems.maxOf { it.lastUsedTimeMs }
            )
            nonAssistantItems.add(mergedAssistant)
            nonAssistantItems
        } else {
            mappedItems
        }

        return consolidatedItems.sortedByDescending { it.energyWh }
    }

    @Volatile
    private var cachedUsageIntervalsStart: Long = 0L
    @Volatile
    private var cachedUsageIntervalsEnd: Long = 0L
    @Volatile
    private var cachedUsageIntervalsTime: Long = 0L
    private var cachedUsageIntervalsResult: Pair<List<AppActivityInterval>, List<ScreenInteractiveInterval>>? = null

    /**
     * 从系统 UsageStatsManager 检索并提取指定时间范围内的全部应用前台活动区间及屏幕点亮区间。
     * 内部具备 5 秒智能短时内存缓存，单次下拉刷新链路（loadPowerData、getDischargeTrendPoints、buildTimelineState）
     * 连续发起的 3 次等价时间窗口查询将自动命中缓存，削减 66.7% 的系统 UsageEvents 全量跨进程遍历与解析开销。
     *
     * @param startTime 检索起始时间戳（毫秒）
     * @param endTime 检索结束时间戳（毫秒）
     * @return 包含应用活动区间列表与屏幕点亮区间列表的二元组 [Pair]
     */
    private fun queryUsageIntervals(
        startTime: Long,
        endTime: Long
    ): Pair<List<AppActivityInterval>, List<ScreenInteractiveInterval>> {
        val appIntervals = mutableListOf<AppActivityInterval>()
        val screenIntervals = mutableListOf<ScreenInteractiveInterval>()
        if (startTime >= endTime) return Pair(appIntervals, screenIntervals)

        // 智能短时内存缓存（5 秒有效期）：
        // 单次下拉刷新过程中，以近乎相同的 (startTs, now) 时间窗口重复调用本方法 3 次时，
        // 直接复用已提取并归并好的区间对象，杜绝重复跨进程拉取数万条系统事件
        val now = System.currentTimeMillis()
        val isInteractive = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
        synchronized(this) {
            val cachedResult = cachedUsageIntervalsResult
            if (cachedResult != null && (now - cachedUsageIntervalsTime) < 10_000L) {
                // 情况 1：起止时间几乎完全相同（3秒内微小漂移）
                if (kotlin.math.abs(startTime - cachedUsageIntervalsStart) <= 3_000L &&
                    kotlin.math.abs(endTime - cachedUsageIntervalsEnd) <= 3_000L
                ) {
                    if (isInteractive && endTime > cachedUsageIntervalsEnd) {
                        val adjustedScreens = adjustScreenIntervalsForInteractiveScreen(
                            screens = cachedResult.second,
                            startTime = startTime,
                            cachedEnd = cachedUsageIntervalsEnd,
                            newEndTime = endTime
                        )
                        val adjustedApps = adjustAppIntervalsForInteractiveScreen(
                            apps = cachedResult.first,
                            cachedEnd = cachedUsageIntervalsEnd,
                            newEndTime = endTime
                        )
                        return Pair(adjustedApps, adjustedScreens)
                    }
                    return cachedResult
                }
                // 情况 2：当前缓存时间窗口已完全覆盖目标请求窗口（如 loadPowerData 全周期覆盖 buildTimelineState 子区间）
                if (cachedUsageIntervalsStart <= (startTime + 5_000L) && cachedUsageIntervalsEnd >= (endTime - 5_000L)) {
                    val filteredApps = cachedResult.first.mapNotNull { app ->
                        val actStart = maxOf(app.startTs, startTime)
                        val actEnd = minOf(app.endTs, endTime)
                        if (actEnd > actStart) {
                            AppActivityInterval(app.packageName, actStart, actEnd)
                        } else null
                    }
                    val filteredScreens = cachedResult.second.mapNotNull { screen ->
                        val sStart = maxOf(screen.startTs, startTime)
                        val sEnd = minOf(screen.endTs, endTime)
                        if (sEnd > sStart) {
                            ScreenInteractiveInterval(sStart, sEnd)
                        } else null
                    }
                    // 若当前处于亮屏且时间向前推进，无缝延展亮屏活跃区间至当前最新时刻，保持时间轴连续平滑
                    if (isInteractive && endTime > cachedUsageIntervalsEnd) {
                        val adjustedScreens = adjustScreenIntervalsForInteractiveScreen(
                            screens = filteredScreens,
                            startTime = startTime,
                            cachedEnd = cachedUsageIntervalsEnd,
                            newEndTime = endTime
                        )
                        val adjustedApps = adjustAppIntervalsForInteractiveScreen(
                            apps = filteredApps,
                            cachedEnd = cachedUsageIntervalsEnd,
                            newEndTime = endTime
                        )
                        return Pair(adjustedApps, adjustedScreens)
                    }
                    return Pair(filteredApps, filteredScreens)
                }
            }
        }

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return Pair(appIntervals, screenIntervals)

        val defaultHome = getDefaultHomeLauncherPackage()

        try {
            val lookbackStart = (startTime - 60 * 60 * 1000L).coerceAtLeast(0L)
            val events = usm.queryEvents(lookbackStart, endTime)
            val event = UsageEvents.Event()
            var currentForegroundPkg: String? = null
            var currentForegroundStartTs: Long = 0L
            var lastActivePkgBeforeScreenOff: String? = null
            var screenOnStart: Long? = null

            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val ts = event.timeStamp
                val pkg = event.packageName

                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> {
                        if (screenOnStart == null) {
                            screenOnStart = ts
                        }
                        if (!pkg.isNullOrEmpty() && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(pkg)) {
                            if (currentForegroundPkg != null) {
                                val activeStart = maxOf(currentForegroundStartTs, startTime)
                                val activeEnd = minOf(ts, endTime)
                                if (activeEnd > activeStart) {
                                    appIntervals.add(AppActivityInterval(currentForegroundPkg, activeStart, activeEnd))
                                }
                            }
                            currentForegroundPkg = pkg
                            currentForegroundStartTs = ts
                            lastActivePkgBeforeScreenOff = pkg
                        }
                    }
                    UsageEvents.Event.ACTIVITY_PAUSED -> {
                        if (currentForegroundPkg == pkg) {
                            val activeStart = maxOf(currentForegroundStartTs, startTime)
                            val activeEnd = minOf(ts, endTime)
                            if (activeEnd > activeStart) {
                                appIntervals.add(AppActivityInterval(pkg, activeStart, activeEnd))
                            }
                            // 暂存应用切换断点，保留暂停时间戳，不盲目判定为系统桌面，杜绝应用内部切换 Activity 导致时序断流；
                            // 严禁监听 ACTIVITY_STOPPED，避免应用内多 Activity 切页转场时旧 Activity 停止导致当前前台状态被误杀置空；
                            // 同时保留 lastActivePkgBeforeScreenOff，以便在息屏后重新点亮时无缝恢复该应用
                            currentForegroundPkg = null
                            currentForegroundStartTs = ts
                        }
                    }
                    UsageEvents.Event.USER_INTERACTION -> {
                        if (!pkg.isNullOrEmpty()) {
                            if (isAssistantScreenApp(pkg) && currentForegroundPkg != pkg) {
                                // 负一屏产生交互事件：确立负一屏为前台活跃区间
                                if (currentForegroundPkg != null) {
                                    val activeStart = maxOf(currentForegroundStartTs, startTime)
                                    val activeEnd = minOf(ts, endTime)
                                    if (activeEnd > activeStart) {
                                        appIntervals.add(AppActivityInterval(currentForegroundPkg, activeStart, activeEnd))
                                    }
                                }
                                currentForegroundPkg = pkg
                                currentForegroundStartTs = ts
                            } else if (currentForegroundPkg != null && isAssistantScreenApp(currentForegroundPkg) && isHomeLauncher(pkg)) {
                                // 从负一屏回到桌面产生交互：切断负一屏前台活跃区间
                                val activeStart = maxOf(currentForegroundStartTs, startTime)
                                val activeEnd = minOf(ts, endTime)
                                if (activeEnd > activeStart) {
                                    appIntervals.add(AppActivityInterval(currentForegroundPkg, activeStart, activeEnd))
                                }
                                currentForegroundPkg = pkg
                                currentForegroundStartTs = ts
                            }
                        }
                    }
                    UsageEvents.Event.SCREEN_INTERACTIVE -> {
                        screenOnStart = ts
                        // 屏幕点亮瞬间：若存在熄屏前活跃应用，无缝恢复，绝不盲目归属桌面
                        if (currentForegroundPkg == null && !lastActivePkgBeforeScreenOff.isNullOrEmpty()) {
                            currentForegroundPkg = lastActivePkgBeforeScreenOff
                            currentForegroundStartTs = ts
                        }
                    }
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                        // 纯亮屏第一性原理：仅在明确捕获到有效开屏起点时才闭合亮屏区间；
                        // 严禁在缺失开屏事件时盲目回溯到 startTime 虚构出覆盖整个息屏待机周期的伪亮屏区间
                        val onStart = screenOnStart
                        if (onStart != null) {
                            val activeStart = maxOf(onStart, startTime)
                            val activeEnd = minOf(ts, endTime)
                            if (activeEnd > activeStart) {
                                screenIntervals.add(ScreenInteractiveInterval(activeStart, activeEnd))
                            }
                        }
                        if (currentForegroundPkg != null) {
                            val fgStart = maxOf(currentForegroundStartTs, startTime)
                            val fgEnd = minOf(ts, endTime)
                            if (fgEnd > fgStart) {
                                appIntervals.add(AppActivityInterval(currentForegroundPkg, fgStart, fgEnd))
                            }
                            lastActivePkgBeforeScreenOff = currentForegroundPkg
                            currentForegroundPkg = null
                            currentForegroundStartTs = 0L
                        }
                        screenOnStart = null
                    }
                }
            }

            // 处理在 endTime 时刻未结束的应用与屏幕常亮事件
            var finalFgPkg = currentForegroundPkg
            var finalFgStartTs = currentForegroundStartTs

            val isNearCurrentTime = abs(endTime - now) <= 120_000L

            // 若查询终点接近当前真实时刻且屏幕亮屏，校准当前系统的真实前台置顶应用（消除系统 UsageStats 缓冲区异步写入延迟）
            if (isNearCurrentTime && (screenOnStart != null || isInteractive)) {
                val realPkg = ShizukuForegroundAppDetector.getForegroundPackageName(context)
                    ?: KeepAliveAccessibilityService.currentForegroundPackage

                if (!realPkg.isNullOrEmpty() && realPkg != defaultHome) {
                    if (finalFgPkg == realPkg) {
                        // 延续当前前台应用
                    } else {
                        if (finalFgPkg != null && finalFgStartTs > 0L && finalFgStartTs < endTime) {
                            val activeStart = maxOf(finalFgStartTs, startTime)
                            if (endTime > activeStart) {
                                appIntervals.add(AppActivityInterval(finalFgPkg, activeStart, endTime))
                            }
                        }
                        // 严禁将刚打开的宿主本 App 或缺乏明确事件的应用回溯到放电周期起点 startTime 虚构整个放电时序
                        if (realPkg != context.packageName) {
                            finalFgPkg = realPkg
                            finalFgStartTs = if (finalFgStartTs > 0L) finalFgStartTs else (screenOnStart ?: (endTime - 30_000L).coerceAtLeast(startTime))
                        } else if (finalFgStartTs > 0L) {
                            finalFgPkg = realPkg
                        } else {
                            finalFgPkg = null
                            finalFgStartTs = 0L
                        }
                    }
                }
            }

            if (finalFgPkg != null && finalFgStartTs > 0L) {
                val activeStart = maxOf(finalFgStartTs, startTime)
                val activeEnd = endTime
                if (activeEnd > activeStart) {
                    appIntervals.add(AppActivityInterval(finalFgPkg, activeStart, activeEnd))
                }
            }
            if (isInteractive && endTime > startTime) {
                if (screenOnStart != null && endTime > screenOnStart) {
                    val activeStart = maxOf(screenOnStart, startTime)
                    if (endTime > activeStart) {
                        screenIntervals.add(ScreenInteractiveInterval(activeStart, endTime))
                    }
                } else if (screenIntervals.isEmpty() || screenIntervals.last().endTs < endTime) {
                    // 若当前屏幕处于交互点亮中但缺失开屏事件，安全保守推算最近活跃片段（不超过最近 60 秒），绝不盲目回溯至放电起点
                    val safeStart = maxOf(endTime - 60_000L, startTime)
                    val lastEnd = if (screenIntervals.isNotEmpty()) screenIntervals.last().endTs else safeStart
                    val activeStart = maxOf(lastEnd, safeStart)
                    if (endTime > activeStart) {
                        screenIntervals.add(ScreenInteractiveInterval(activeStart, endTime))
                    }
                }
            } else if (screenOnStart != null && endTime > screenOnStart) {
                val activeStart = maxOf(screenOnStart, startTime)
                if (endTime > activeStart) {
                    screenIntervals.add(ScreenInteractiveInterval(activeStart, endTime))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val mergedAppIntervals = mergeAdjacentIntervals(appIntervals)
        val result = Pair(mergedAppIntervals, screenIntervals)
        synchronized(this) {
            cachedUsageIntervalsStart = startTime
            cachedUsageIntervalsEnd = endTime
            cachedUsageIntervalsTime = now
            cachedUsageIntervalsResult = result
        }
        return result
    }

    /**
     * 查询指定起止时间范围内系统前台活跃应用时间轴事件集合。
     * 用于在充电走势图（ChargingChartView）底部状态指示条上方紧凑打点堆叠展示前台应用小图标。
     *
     * @param startTime 查询起始时间戳（毫秒）
     * @param endTime 查询终止时间戳（毫秒）
     * @return 前台活跃应用时间轴事件列表 [List<AppTimelineEvent>]
     */
    fun queryChargingAppTimelineEvents(startTime: Long, endTime: Long): List<AppTimelineEvent> {
        if (startTime <= 0L || endTime <= startTime) return emptyList()
        val (appIntervals, _) = queryUsageIntervals(startTime, endTime)
        if (appIntervals.isEmpty()) return emptyList()

        val events = mutableListOf<AppTimelineEvent>()
        for (interval in appIntervals) {
            val pkg = interval.packageName
            val duration = (interval.endTs - interval.startTs).coerceAtLeast(0L)
            val info = getAppInfo(pkg)
            val icon = info.first
            val appName = info.second
            val uid = info.third

            events.add(
                AppTimelineEvent(
                    packageName = pkg,
                    uid = uid,
                    appName = appName,
                    icon = icon,
                    startTime = interval.startTs,
                    endTime = interval.endTs,
                    durationMs = duration,
                    screenOn = true
                )
            )
        }
        return events
    }

    /**
     * 根据合并后的屏幕交互区间列表，计算指定时间范围 [startTs, endTs] 内的真实亮屏总时长（毫秒）。
     *
     * @param screenIntervals 屏幕点亮时间区间列表
     * @param startTs 统计起始时间戳（毫秒）
     * @param endTs 统计结束时间戳（毫秒）
     * @return 范围内的真实亮屏毫秒数
     */
    private fun calculateScreenOnDurationFromIntervals(
        screenIntervals: List<ScreenInteractiveInterval>,
        startTs: Long,
        endTs: Long
    ): Long {
        if (screenIntervals.isEmpty() || startTs >= endTs) return 0L
        val clamped = screenIntervals.mapNotNull {
            val s = maxOf(it.startTs, startTs)
            val e = minOf(it.endTs, endTs)
            if (s < e) ScreenInteractiveInterval(s, e) else null
        }.sortedBy { it.startTs }

        if (clamped.isEmpty()) return 0L

        var totalOnMs = 0L
        var curStart = clamped[0].startTs
        var curEnd = clamped[0].endTs

        for (i in 1 until clamped.size) {
            val next = clamped[i]
            if (next.startTs <= curEnd) {
                curEnd = maxOf(curEnd, next.endTs)
            } else {
                totalOnMs += (curEnd - curStart)
                curStart = next.startTs
                curEnd = next.endTs
            }
        }
        totalOnMs += (curEnd - curStart)
        return totalOnMs.coerceIn(0L, endTs - startTs)
    }

    /**
     * 计算放电过程走势轨迹采样点列表（严格根据各时间对应的真实电量精确划线，包含活跃应用图标垂直堆叠及亮屏/息屏状态指示）。
     * 彻底废除假数据拟合，优先使用系统内核历史记录中各时刻对应的真实电量；无历史记录时基于各时间切片亮/息屏真实能耗积分推导。
     *
     * @param startLevel 放电起始电量百分比（默认 100）
     * @param currentLevel 当前电量百分比
     * @param appItems 活跃应用列表
     * @param durationMs 放电跨度毫秒数
     * @param screenOnDurationMs 亮屏持续总毫秒数（默认 -1L，若小于0则自动估算）
     * @param historyLevelPoints 系统底层解析得到的历史各时刻真实电量点序列（时间戳 -> 电量）
     * @param screenOnPowerWatts 亮屏平均功耗（W）
     * @param screenOffPowerWatts 息屏平均功耗（W）
     * @param historyTempPoints 系统底层记录的历史温度采样点序列（时间戳 -> 摄氏度），用于插值各时刻温度
     * @param currentVoltageVolts 当前实时电池电压（V），用于替换趋势点中的硬编码电压
     * @param defaultTempCelsius 无历史温度点时的默认温度（摄氏度）
     * @return 放电趋势点序列 [List<PowerDischargePoint>]
     */
    fun getDischargeTrendPoints(
        startLevel: Int = -1,
        currentLevel: Int,
        appItems: List<AppPowerUsageItem>,
        durationMs: Long,
        screenOnDurationMs: Long = -1L,
        historyLevelPoints: List<Pair<Long, Int>> = emptyList(),
        screenOnPowerWatts: Float = 0f,
        screenOffPowerWatts: Float = 0f,
        historyTempPoints: List<Pair<Long, Float>> = emptyList(),
        currentVoltageVolts: Float = 0f,
        defaultTempCelsius: Float = 0f
    ): List<PowerDischargePoint> {
        val points = mutableListOf<PowerDischargePoint>()
        val duration = durationMs.coerceAtLeast(60000L)
        val steps = 40 // 40 个密集采样时间切片，实现紧凑的俄罗斯方块柱状排布效果

        val targetLevel = currentLevel.coerceIn(0, 100)
        val safeStart = if (startLevel in 0..100) startLevel else targetLevel
        val actualStartLevel = max(safeStart, targetLevel)
        val delta = (actualStartLevel - targetLevel).coerceAtLeast(0)
        val totalDischargeHours = duration / 3600000f
        val effectiveDeviceCapacity = getEffectiveDeviceCapacityMah()
        val nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS
        val defaultAvgWatts = if (totalDischargeHours > 0f && delta > 0) {
            val rawMah = effectiveDeviceCapacity * (delta / 100f)
            (rawMah * nominalVoltageVolts) / (1000f * totalDischargeHours)
        } else {
            0f
        }
        val effectiveOnWatts = if (screenOnPowerWatts > 0f) screenOnPowerWatts else defaultAvgWatts
        val effectiveOffWatts = if (screenOffPowerWatts > 0f) screenOffPowerWatts else 0f

        val now = System.currentTimeMillis()
        val startTs = now - duration

        // 1. 查询真实应用活动时间区间与屏幕点亮区间
        val (appIntervals, screenIntervals) = queryUsageIntervals(startTs, now)

        // 应用图标与名称缓存，优先利用已解析好的 appItems
        val appInfoMap = mutableMapOf<String, Pair<android.graphics.drawable.Drawable?, String>>()
        for (item in appItems) {
            appInfoMap[item.packageName] = Pair(item.icon, item.appName)
        }

        // 优先采用放电期间后台精准采集的秒级瞬时物理数据点（包含瞬时实时功率、温度、电压与电量）
        val realtimeSamples = getDischargeRealtimeSamples().filter { it.timestamp in (startTs - 15000L)..now }
        if (realtimeSamples.size >= 2) {
            val sortedSamples = realtimeSamples.sortedBy { it.timestamp }
            // 耗电趋势图表采样点：若点数在 12000 点以内（足以覆盖全天日常或 3~4 小时持续亮屏高频采样），
            // 100% 完整保留底层物理真实硬件采样点，绝不抽稀，由 BatteryTimelineView 的像素列分桶极值渲染引擎以 120fps 高性能呈现，
            // 彻底杜绝连续刷新时波峰丢失或曲线抖动问题；
            // 仅在超长放电周期数据量极大时，调用高保真波峰波谷锁定算法进行平稳抽稀。
            val chartSamples = if (sortedSamples.size > 12000) {
                downsampleDischargeSamplesUniformly(sortedSamples, targetCount = 6000)
            } else {
                sortedSamples
            }
            val sortedScreenIntervals = screenIntervals.sortedBy { it.startTs }
            val sortedAppIntervals = appIntervals.sortedBy { it.startTs }
            var screenPtr = 0
            var appPtr = 0

            for (s in chartSamples) {
                val pointTs = s.timestamp
                val elapsedHours = (pointTs - startTs).coerceAtLeast(0L) / 3600000f

                // 线性扫描匹配亮屏区间（pointTs 单调递增，供前台应用与图表切片匹配辅助）
                while (screenPtr < sortedScreenIntervals.size && sortedScreenIntervals[screenPtr].endTs < pointTs) {
                    screenPtr++
                }
                // 纯亮屏第一性原理：底层采样点来自硬件 PowerManager.isInteractive 秒级真实轮询，
                // 硬件真实状态为绝对事实真理，严禁上层粗粒度异步 UsageStats 区间粗暴覆盖篡改！
                val isScreenOn = s.isScreenOn

                // 线性扫描匹配应用前台区间（pointTs 单调递增）
                while (appPtr < sortedAppIntervals.size && sortedAppIntervals[appPtr].endTs < pointTs) {
                    appPtr++
                }
                var matchedPkg: String? = null
                if (appPtr < sortedAppIntervals.size && pointTs in sortedAppIntervals[appPtr].startTs..sortedAppIntervals[appPtr].endTs) {
                    matchedPkg = sortedAppIntervals[appPtr].packageName
                }
                // 若区间未覆盖但物理采样点自带真实记录包名，且非忽略系统组件
                if (matchedPkg == null && !s.packageName.isNullOrEmpty() && !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(s.packageName)) {
                    matchedPkg = s.packageName
                }
                // 若未命中前台三方应用与桌面启动器且当前处于亮屏状态，如实归集为系统界面 / 桌面待机
                if (matchedPkg == null && isScreenOn) {
                    matchedPkg = com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
                }

                val icons: List<android.graphics.drawable.Drawable>
                val names: List<String>
                if (isScreenOn && matchedPkg != null) {
                    val info = appInfoMap.getOrPut(matchedPkg) {
                        val (icon, name, _) = getAppInfo(matchedPkg)
                        Pair(icon, name)
                    }
                    icons = if (info.first != null) listOf(info.first!!) else emptyList()
                    names = if (info.second.isNotEmpty()) listOf(info.second) else emptyList()
                } else {
                    icons = emptyList()
                    names = emptyList()
                }

                points.add(
                    PowerDischargePoint(
                        timestamp = pointTs,
                        elapsedHours = elapsedHours,
                        batteryLevel = s.batteryLevel,
                        voltageVolts = s.voltageVolts,
                        temperature = s.temperature,
                        powerWatts = s.powerWatts,
                        activeAppIcons = icons,
                        isScreenOn = isScreenOn,
                        activeAppNames = names,
                        packageName = matchedPkg,
                        batteryCurrentUa = s.batteryCurrentUa,
                        currentAvgUa = s.currentAvgUa,
                        currentSource = s.currentSource,
                        currentPolarity = s.currentPolarity,
                        dischargeCurrentMa = s.dischargeCurrentMa,
                        currentMeasured = s.currentMeasured,
                        provenance = s.provenance,
                        chargeCounterUah = s.chargeCounterUah
                    )
                )
            }

            // 若最新采样点距今超过 2 秒，自动闭合注入当前瞬时终点（屏幕状态读取真实硬件状态）
            val lastSample = chartSamples.last()
            if (now > lastSample.timestamp + 2000L) {
                val currentStatus = getCurrentBatteryStatus()
                val isInteractive = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
                val latestWatts = if (lastSample.powerWatts > 0f) lastSample.powerWatts else defaultAvgWatts
                val endIcons = mutableListOf<android.graphics.drawable.Drawable>()
                val endNames = mutableListOf<String>()
                val endPkg = if (isInteractive) {
                    val rawEndPkg = chartSamples.lastOrNull()?.packageName?.takeIf { !com.battery.analysis.service.KeepAliveAccessibilityService.isIgnoredSystemComponent(it) }
                    rawEndPkg ?: com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
                } else null
                if (endPkg != null) {
                    val info = appInfoMap.getOrPut(endPkg) {
                        val (icon, name, _) = getAppInfo(endPkg)
                        Pair(icon, name)
                    }
                    if (info.first != null) {
                        endIcons.add(info.first!!)
                        endNames.add(info.second)
                    }
                }
                points.add(
                    PowerDischargePoint(
                        timestamp = now,
                        elapsedHours = (now - startTs) / 3600000f,
                        batteryLevel = currentStatus.levelPercent,
                        voltageVolts = currentStatus.voltageVolts,
                        temperature = currentStatus.temperature,
                        powerWatts = latestWatts,
                        activeAppIcons = endIcons,
                        isScreenOn = isInteractive,
                        activeAppNames = endNames,
                        packageName = endPkg,
                        chargeCounterUah = SysfsBatterySampler.readValidChargeCounterUah(context)
                    )
                )
            }

            return points
        }

        // 2. 计算每个采样步长对应的时间切片范围 [slotStart, slotEnd]
        val stepSpan = duration.toDouble() / steps
        val stepIconsMap = mutableMapOf<Int, MutableList<android.graphics.drawable.Drawable>>()
        val stepNamesMap = mutableMapOf<Int, MutableList<String>>()
        val isScreenOnArray = BooleanArray(steps + 1) { false }

        // A. 依据系统事件探测真实亮屏区间，未采集到则真实反映，绝不人为从后往前倒序伪造
        for (i in 0..steps) {
            stepIconsMap[i] = mutableListOf()
            stepNamesMap[i] = mutableListOf()

            val slotStart = (startTs + i * stepSpan).toLong()
            val slotEnd = (startTs + (i + 1) * stepSpan).toLong().coerceAtMost(now)

            var isScreenOn = false
            for (screenInt in screenIntervals) {
                if (max(screenInt.startTs, slotStart) < kotlin.math.min(screenInt.endTs, slotEnd)) {
                    isScreenOn = true
                    break
                }
            }
            isScreenOnArray[i] = isScreenOn
        }

        // B. 仅当息屏时间极短（<= 3000ms）时视为全亮屏；若已精确探测到亮屏与息屏区间，严格保留真实物理切片状态
        if ((durationMs - screenOnDurationMs) <= 3000L) {
            for (i in 0..steps) isScreenOnArray[i] = true
        }

        // 3. 为每个切片按系统真实活跃区间严格匹配前台应用，未检测到前台事件时忠实保留为 null，绝不虚构主力应用填充或扩散平铺
        val assignedPkgArray = arrayOfNulls<String>(steps + 1)
        for (i in 0..steps) {
            if (!isScreenOnArray[i]) continue
            val slotStart = (startTs + i * stepSpan).toLong()
            val slotEnd = (startTs + (i + 1) * stepSpan).toLong().coerceAtMost(now)

            for (interval in appIntervals) {
                if (max(interval.startTs, slotStart) < kotlin.math.min(interval.endTs, slotEnd)) {
                    assignedPkgArray[i] = if (isHomeLauncher(interval.packageName)) {
                        com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
                    } else {
                        interval.packageName
                    }
                    break
                }
            }
            if (assignedPkgArray[i] == null) {
                assignedPkgArray[i] = com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY
            }
        }

        // D. 将分配到的各切片应用图标填入对应步长，保证连续性与单前台纯净性
        for (i in 0..steps) {
            val pkg = assignedPkgArray[i] ?: continue
            val cached = appInfoMap.getOrPut(pkg) {
                val (icon, name, _) = getAppInfo(pkg)
                Pair(icon, name)
            }

            val icon = cached.first
            if (icon != null && !stepIconsMap[i]!!.contains(icon)) {
                stepIconsMap[i]!!.add(icon)
                stepNamesMap[i]!!.add(cached.second)
            }
        }

        // 5. 预先计算各时间切片的能耗积分权重（当缺乏系统底层逐点历史时，按各时段亮息屏真实能耗积分推导真实电量，息屏平缓微降，亮屏陡降）
        val accumEnergyArray = FloatArray(steps + 1) { 0f }
        var currentAccumEnergy = 0f
        val stepHours = (stepSpan / 3600000.0).toFloat()
        for (j in 0 until steps) {
            val sliceWatts = if (isScreenOnArray[j]) effectiveOnWatts else effectiveOffWatts
            currentAccumEnergy += sliceWatts * stepHours
            accumEnergyArray[j + 1] = currentAccumEnergy
        }
        val totalAccumEnergy = currentAccumEnergy

        // 6. 生成走势曲线数据点（严格按每个时间对应的真实电量划线）
        val sortedHistory = historyLevelPoints.filter { it.second in 1..100 }.sortedBy { it.first }
        // 预先对历史温度采样点排序，用于后续按时间插值计算各趋势点的真实温度（取代硬编码 30.5f）
        val sortedHistoryTemps = historyTempPoints.sortedBy { it.first }

        for (i in 0..steps) {
            val ratio = i.toFloat() / steps
            val pointTs = (startTs + duration * ratio).toLong()
            val elapsedHours = (duration * ratio) / 3600000f

            val level = if (delta == 0) {
                targetLevel
            } else if (sortedHistory.isNotEmpty()) {
                // 方案 A：从系统 Battery History 获取该时刻对应的真实电量（前后区间线性插值）
                if (pointTs <= sortedHistory.first().first) {
                    sortedHistory.first().second
                } else if (pointTs >= sortedHistory.last().first) {
                    sortedHistory.last().second
                } else {
                    val nextIdx = sortedHistory.indexOfFirst { it.first >= pointTs }
                    if (nextIdx > 0) {
                        val pPrev = sortedHistory[nextIdx - 1]
                        val pNext = sortedHistory[nextIdx]
                        val tSpan = (pNext.first - pPrev.first).coerceAtLeast(1L)
                        val tRatio = (pointTs - pPrev.first).toFloat() / tSpan
                        (pPrev.second + (pNext.second - pPrev.second) * tRatio).roundToInt()
                    } else {
                        sortedHistory.first().second
                    }
                }
            } else {
                // 方案 B：严格按各时间段亮/息屏真实能耗积分推导每个时刻的电量
                val energyRatio = if (totalAccumEnergy > 0f) {
                    (accumEnergyArray[i] / totalAccumEnergy).coerceIn(0f, 1f)
                } else {
                    ratio
                }
                (actualStartLevel - delta * energyRatio).roundToInt().coerceIn(targetLevel, actualStartLevel)
            }

            val iconsForPoint = stepIconsMap[i] ?: emptyList()
            val namesForPoint = stepNamesMap[i] ?: emptyList()
            val isScreenOn = isScreenOnArray[i]

            // 按亮/息屏状态动态计算该时刻功耗
            val pointPowerWatts = if (isScreenOn) effectiveOnWatts else effectiveOffWatts

            // 从历史温度采样点线性插值当前时刻温度（取代硬编码 30.5f）
            val pointTemp: Float = if (sortedHistoryTemps.isNotEmpty()) {
                when {
                    pointTs <= sortedHistoryTemps.first().first -> sortedHistoryTemps.first().second
                    pointTs >= sortedHistoryTemps.last().first -> sortedHistoryTemps.last().second
                    else -> {
                        val nextIdx = sortedHistoryTemps.indexOfFirst { it.first >= pointTs }
                        if (nextIdx > 0) {
                            val p1 = sortedHistoryTemps[nextIdx - 1]
                            val p2 = sortedHistoryTemps[nextIdx]
                            val tSpan = (p2.first - p1.first).coerceAtLeast(1L)
                            val tRatio = (pointTs - p1.first).toFloat() / tSpan
                            p1.second + (p2.second - p1.second) * tRatio
                        } else sortedHistoryTemps.first().second
                    }
                }
            } else {
                defaultTempCelsius
            }

            points.add(
                PowerDischargePoint(
                    timestamp = pointTs,
                    elapsedHours = elapsedHours,
                    batteryLevel = level,
                    voltageVolts = currentVoltageVolts,   // 传入的实时电压（取代硬编码 3.972f）
                    temperature = pointTemp,               // 插值温度（取代硬编码 30.5f）
                    powerWatts = pointPowerWatts,          // 动态亮/息屏功耗（取代硬编码 2.10f）
                    activeAppIcons = iconsForPoint,
                    isScreenOn = isScreenOn,
                    activeAppNames = namesForPoint
                )
            )
        }

        return points
    }

    /**
     * 重置当前放电周期的采样记录与基准快照。
     * 若当前处于充电状态，清空放电采样点、温度点与会话上下文，严禁将插电时刻作为拔电时刻记录；
     * 若处于非充电状态，重新初始化放电周期的起点时间戳与电量基准。
     *
     * @param explicitIsCharging 显式指定的充电状态标识（可选，若传入则跳过广播状态推断直接以此为准）
     */
    fun resetPowerStats(explicitIsCharging: Boolean? = null) {
        val now = System.currentTimeMillis()
        try {
            clearSessionLearnedBins(currentDischargeSessionId)
            clearSessionLearnedBins(getLastUnplugTime())
        } catch (_: Exception) {}
        val curStatus = getCurrentBatteryStatus()
        val isCharging = explicitIsCharging ?: curStatus.isCharging

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val counterUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0
        val editor = prefs.edit()
            .putLong("last_reset_time", now)
            .remove(PREF_KEY_UNPLUG_USAGE_SNAPSHOT)
            .remove(PREF_KEY_UNPLUG_BG_SERVICE_SNAPSHOT)

        if (isCharging) {
            // 核心守卫：若当前为充电状态，严禁设置拔电基准时间，清空当前进行中放电会话并删除草稿
            editor.putLong(PREF_KEY_LAST_UNPLUG_TIME, 0L)
                .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, 0)
                .putFloat(PREF_KEY_LAST_UNPLUG_ENERGY, 0f)
                .putLong("pref_current_discharge_session_id", 0L)
            currentDischargeSessionId = 0L
            try {
                PowerUsageDbHelper.getInstance(context).deleteRunningRecords()
            } catch (_: Exception) {}

            // 充电状态下彻底清空放电采样点与温度点，严禁插入插电瞬间的虚假放电点
            clearDischargeRealtimeSamples()
            clearDischargeTempPoints()
            // 充电物理隔离：接入外部电源时立即彻底清空所有维度剩余续航时序平滑记忆，杜绝跨周期污染
            com.battery.analysis.domain.estimator.EnduranceRuntimeSmoother.getInstance().reset()
        } else {
            resetDischargeTempPoints(now, curStatus.temperature)
            val initHwSample = SysfsBatterySampler.sampleHardwareDischarge(context, curStatus.voltageVolts, curStatus.temperature)
            val initPower = initHwSample?.powerWatts ?: 0f
            resetDischargeRealtimeSamples(now, curStatus.levelPercent, curStatus.voltageVolts, curStatus.temperature, initPower, true, initHwSample)

            editor.putLong(PREF_KEY_LAST_UNPLUG_TIME, now)
                .putInt(PREF_KEY_LAST_UNPLUG_LEVEL, curStatus.levelPercent.coerceIn(0, 100))
                .putFloat(PREF_KEY_LAST_UNPLUG_ENERGY, curStatus.energyWh)
                .putLong("pref_last_archived_unplug_time", 0L)
            lastArchivedUnplugTime = 0L
            saveUnplugUsageSnapshot()
        }

        if (counterUah > 0) {
            editor.putInt(PREF_KEY_LAST_UNPLUG_CHARGE_COUNTER, counterUah)
        }
        editor.apply()

        if (isShizukuAuthorized()) {
            shizukuParser.resetBatteryStats()
        }
    }

    /**
     * 计算普通模式下的三大指标概览数据（基于真实电池衰减损耗有效容量与物理能量严格守恒）。
     *
     * @param currentLevel 当前电量百分比
     * @param appList 应用列表
     * @return 功耗指标对象 [PowerOverviewStats]
     */
    fun calculateOverviewStats(
        currentLevel: Int,
        appList: List<AppPowerUsageItem>
    ): PowerOverviewStats {
        val now = System.currentTimeMillis()
        val unplugTime = getLastUnplugTime()
        val totalMs = if (unplugTime > 0L && (now - unplugTime) < 24 * 3600000L) {
            (now - unplugTime).coerceAtLeast(1000L)
        } else {
            android.os.SystemClock.elapsedRealtime().coerceAtLeast(3600000L)
        }
        val startTs = now - totalMs
        val (_, screenIntervals) = queryUsageIntervals(startTs, now)
        val eventScreenOnMs = calculateScreenOnDurationFromIntervals(screenIntervals, startTs, now)
        val fgSum = appList.sumOf { it.foregroundTimeMs }
        val screenOnMs = if (screenIntervals.isNotEmpty() && eventScreenOnMs > 0L) {
            eventScreenOnMs.coerceIn(0L, totalMs)
        } else if (fgSum > 0) {
            fgSum.coerceAtMost(totalMs)
        } else {
            0L
        }
        val screenOffMs = (totalMs - screenOnMs).coerceAtLeast(0L)

        val screenOnStr = formatDuration(screenOnMs)
        val totalStr = formatDuration(totalMs)

        val effectiveCapacity = getEffectiveDeviceCapacityMah()
        val isUnplugSession = unplugTime > 0L && (now - unplugTime) < 24 * 3600000L
        val unplugLevel = if (isUnplugSession) getLastUnplugLevel().coerceIn(0, 100) else currentLevel
        val startLevel = if (unplugLevel >= currentLevel) unplugLevel else currentLevel
        val dropPercent = (startLevel - currentLevel).coerceAtLeast(0)
        val dischargeHours = totalMs / 3600000f
        val screenOnHours = screenOnMs / 3600000f
        val screenOffHours = screenOffMs / 3600000f
        // 能量计算统一遵循工业标准与标称工作电压（标压 3.85V），杜绝端电压瞬时压降与回弹波动对累计能耗产生干扰
        val nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS

        // 基于真实电量变化独立计算整机总能耗，不依赖 App 能耗列表
        // （普通模式 App 能耗由此处整机功耗反向分配，不可循环依赖）
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val currentCounterUah = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: 0
        val lastCounterUah = prefs.getInt(PREF_KEY_LAST_UNPLUG_CHARGE_COUNTER, 0)
        val hwDischargedMah = if (lastCounterUah > 0 && currentCounterUah > 0 && lastCounterUah >= currentCounterUah) {
            (lastCounterUah - currentCounterUah) / 1000f
        } else {
            0f
        }

        val smoothedDropMah = if (dropPercent > 0) {
            effectiveCapacity * (dropPercent / 100f)
        } else {
            0f
        }

        // 物理电量基础：优先采用硬件芯片库仑计差值，若无则采用掉电百分比折算
        val impliedTotalWatts = if (dischargeHours > 0f) (hwDischargedMah * nominalVoltageVolts / 1000f) / dischargeHours else 0f
        val validHwMah = if (hwDischargedMah > 0f) {
            if (dropPercent > 0 && hwDischargedMah < (smoothedDropMah * 0.3f)) {
                // 硬件库仑计处于离散步进滞后状态（例如掉电 1% 约 50mAh，库仑计差值却只有微小的 0.1mAh），采纳真实掉电量
                0f
            } else if (totalMs >= 30_000L && impliedTotalWatts < 0.02f) {
                // 放电时间已超 30 秒但库仑计差值折算功率低于静态待机底噪极限（0.02W），说明处于芯片量化未步进盲区，不可作为全周期基准
                0f
            } else {
                hwDischargedMah
            }
        } else {
            0f
        }
        val physicalDrainMah = when {
            validHwMah > 0f -> validHwMah
            dropPercent > 0 -> smoothedDropMah
            else -> 0f
        }
        val physicalTotalEnergyWh = (physicalDrainMah * nominalVoltageVolts) / 1000f

        // 硬件时序实时物理微积分：优先使用 In-Flight 常驻累加器（1秒级高频瞬时真实积分，不受图表抽稀影响）
        val acc = getDischargeAccumulator()
        val hasAccData = (acc.screenOnJoules > 0.0 || acc.screenOffJoules > 0.0) && (acc.screenOnDurationMs > 0L || acc.screenOffDurationMs > 0L)

        val recentSamples = getDischargeRealtimeSamples().filter { it.timestamp in startTs..now }
        val dischargeStats = computeDischargePowerStats(recentSamples)

        val intTotalEnergyWh: Float
        val intTotalPowerWatts: Float

        val intOnEnergyWh = if (hasAccData) {
            (acc.screenOnJoules / 3600.0).toFloat()
        } else {
            dischargeStats?.screenOnDisplayEnergyWh ?: 0f
        }

        val accOffEnergyWh = if (hasAccData && acc.screenOffJoules > 0.0) {
            (acc.screenOffJoules / 3600.0).toFloat()
        } else {
            0f
        }
        val sampleOffEnergyWh = dischargeStats?.screenOffDisplayEnergyWh ?: 0f

        val approxOffAvgWatts = if (screenOffHours > 0f && lastKernelOffEnergyWh > 0f) {
            lastKernelOffEnergyWh / screenOffHours
        } else {
            dischargeStats?.screenOffPowerWatts ?: 0f
        }
        val dynamicStandbyThreshold = maxOf(MAX_QUIESCENT_STANDBY_WATTS, (approxOffAvgWatts * 0.95f).coerceAtMost(0.45f))
        val quiescentWatts = extractQuiescentStandbyWatts(recentSamples, dynamicStandbyThreshold)
            ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractQuiescentStandbyWatts(getDischargeRealtimeSamples(), dynamicStandbyThreshold) else null

        val effectiveBaselineDurationMs = if (lastKernelOffEnergyWh > 0f && lastKernelOffDurationMs > 0L) {
            lastKernelOffDurationMs
        } else {
            confirmedScreenOffDurationMs
        }
        val effectiveBaselineEnergyWh = if (lastKernelOffEnergyWh > 0f) {
            lastKernelOffEnergyWh
        } else {
            confirmedScreenOffEnergyWh
        }

        val offIntegrated = calculateScreenOffEnergyWithDeltaCompensation(
            screenOffMs = screenOffMs,
            baselineDurationMs = effectiveBaselineDurationMs,
            baselineEnergyWh = effectiveBaselineEnergyWh,
            accOffEnergyWh = accOffEnergyWh,
            sampleIntegratedOffEnergyWh = sampleOffEnergyWh,
            localScreenOffHwEnergyWh = localScreenOffHwEnergyWh,
            quiescentStandbyWatts = quiescentWatts,
            confirmedScreenOffEnergyWh = confirmedScreenOffEnergyWh,
            confirmedScreenOffDurationMs = confirmedScreenOffDurationMs
        )

        val safeIntOffEnergyWh = offIntegrated.offEnergyWh
        val safeIntOffPowerWatts = offIntegrated.offPowerWatts

        intTotalEnergyWh = intOnEnergyWh + safeIntOffEnergyWh
        val intOnPowerWatts = if (screenOnHours > 0f) intOnEnergyWh / screenOnHours else 0f
        intTotalPowerWatts = if (dischargeHours > 0f) intTotalEnergyWh / dischargeHours else 0f

        val hasValidHardwareIntegration = hasAccData || (dischargeStats != null &&
                (intTotalEnergyWh > 0f || intTotalPowerWatts > 0f || intOnPowerWatts > 0f || safeIntOffPowerWatts > 0f))

        var realTotalEnergyWh: Float
        val avgPower: Float
        val screenOnPower: Float
        val screenOffPower: Float
        val onEnergyWh: Float
        val offEnergyWh: Float

        if (hasValidHardwareIntegration) {
            val minScreenOffEnergy = if (confirmedScreenOffEnergyWh > 0f) confirmedScreenOffEnergyWh else 0f
            val dualStats = calculateDualAnchorEnergyAndPower(
                intOnEnergyWh = intOnEnergyWh,
                intOffEnergyWh = safeIntOffEnergyWh,
                intTotalEnergyWh = intTotalEnergyWh,
                intOnPowerWatts = intOnPowerWatts,
                intOffPowerWatts = safeIntOffPowerWatts,
                intTotalPowerWatts = intTotalPowerWatts,
                physicalTotalEnergyWh = physicalTotalEnergyWh,
                screenOnHours = screenOnHours,
                screenOffHours = screenOffHours,
                dischargeHours = dischargeHours,
                screenOffMs = screenOffMs,
                nominalVoltageVolts = nominalVoltageVolts,
                minScreenOffEnergyWh = minScreenOffEnergy
            )
            onEnergyWh = dualStats.onEnergyWh
            offEnergyWh = dualStats.offEnergyWh
            realTotalEnergyWh = dualStats.totalEnergyWh
            screenOnPower = dualStats.screenOnWatts
            screenOffPower = dualStats.screenOffWatts
            avgPower = dualStats.avgWatts

            // confirmedScreenOffEnergyWh 统一在后置自底向上物理合成与分解校验完成后更新，防止未校验的 dumpsys 残差提早污染单调性基准
        } else if (physicalTotalEnergyWh > 0f) {
            // 2. 无硬件连续采样点时，忠实采用系统底层库仑计/掉电量计算的真实物理能耗：
            if (screenOffHours <= 0f || screenOffMs < 30000L) {
                offEnergyWh = 0f
                onEnergyWh = if (intOnEnergyWh > 0f) intOnEnergyWh else physicalTotalEnergyWh
            } else if (screenOnHours <= 0f) {
                onEnergyWh = 0f
                offEnergyWh = if (offIntegrated.offEnergyWh > 0f) offIntegrated.offEnergyWh else physicalTotalEnergyWh
            } else {
                val minScreenOffEnergy = if (confirmedScreenOffEnergyWh > 0f) confirmedScreenOffEnergyWh else 0f
                val rawOffWh = if (offIntegrated.offEnergyWh > 0f) {
                    offIntegrated.offEnergyWh
                } else if (localScreenOffHwEnergyWh > 0f) {
                    localScreenOffHwEnergyWh
                } else if (minScreenOffEnergy > 0f) {
                    minScreenOffEnergy
                } else {
                    // 物理第一性原理：息屏为待机工况（整机待机功耗远低于亮屏），
                    // 绝不可使用时间占比（screenOnHours / dischargeHours）粗暴平分，否则息屏将吞噬超半数放电量。
                    val standbyWatts = ShizukuBatteryStatsParser.DEFAULT_STANDBY_BASE_WATTS
                    (standbyWatts * screenOffHours).coerceAtMost(physicalTotalEnergyWh)
                }
                offEnergyWh = maxOf(rawOffWh, minScreenOffEnergy)
                onEnergyWh = if (intOnEnergyWh > 0f) intOnEnergyWh else (physicalTotalEnergyWh - offEnergyWh).coerceAtLeast(0f)
            }
            realTotalEnergyWh = onEnergyWh + offEnergyWh
            avgPower = if (dischargeHours > 0f) realTotalEnergyWh / dischargeHours else 0f
            screenOnPower = if (screenOnHours > 0f) onEnergyWh / screenOnHours else avgPower
            screenOffPower = if (screenOffHours > 0f) offEnergyWh / screenOffHours else 0f

            // confirmedScreenOffEnergyWh 统一在后置自底向上物理合成与分解校验完成后更新，防止未校验的 dumpsys 残差提早污染单调性基准
        } else {
            // 3. 既无硬件采样点且系统无任何掉电量（如刚拔掉充电器数秒内）：真实数值均为 0
            realTotalEnergyWh = 0f
            avgPower = 0f
            screenOnPower = 0f
            screenOffPower = 0f
            onEnergyWh = 0f
            offEnergyWh = 0f
        }

        // 剩余续航时间科学推算（基于剩余电量可用能量及各工况功耗真实推算，能量按标压折算）
        val remainingEnergyWh = (effectiveCapacity * (currentLevel / 100f) * nominalVoltageVolts) / 1000f
        val remCompStr = if (avgPower >= 0.05f) formatHoursToText(remainingEnergyWh / avgPower) else "--"
        val remOnStr = if (screenOnPower >= 0.05f) formatHoursToText(remainingEnergyWh / screenOnPower) else "--"
        val remOffStr = if (screenOffPower >= 0.05f) formatHoursToText(remainingEnergyWh / screenOffPower) else "--"

        //算法标准：分 App 不统计后台能耗与平均功耗，整机待机放电统一忠实由息屏三态承载
        val allBgEnergyWh = 0f
        val bgWatts = 0f
        val remBgStr = "--"
        val rawBgMs = screenOffMs.coerceIn(0L, totalMs)
        val bgDurationStr = formatDuration(rawBgMs)

        // 唤醒与深度睡眠分段统计（依据真实底层数据与瞬时硬件采样点科学决议，严禁过度兜底捏造假数据）
        val (awakeMs, deepSleepMs) = resolveScreenOffAwakeAndDeepSleepDurations(
            screenOffMs = screenOffMs,
            rawAwakeMs = localScreenOffAwakeDurationMs,
            rawDeepSleepMs = localScreenOffDeepSleepDurationMs,
            samples = recentSamples.ifEmpty { getDischargeRealtimeSamples() }
        )

        val deepSleepHours = deepSleepMs / 3600_000f
        val awakeHours = awakeMs / 3600_000f
        val effectiveBaselineWatts = quiescentWatts
            ?: extractQuiescentStandbyWatts(recentSamples, dynamicStandbyThreshold)
            ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractQuiescentStandbyWatts(getDischargeRealtimeSamples(), dynamicStandbyThreshold) else null

        val effectiveActiveWatts = extractActiveStandbyWatts(recentSamples, effectiveBaselineWatts)
            ?: if (getDischargeRealtimeSamples().isNotEmpty()) extractActiveStandbyWatts(getDischargeRealtimeSamples(), effectiveBaselineWatts) else null

        val kernelAwakeWatts = if (lastKernelAwakeDrainMah > 0f && awakeHours > 0f && nominalVoltageVolts > 0f) {
            (lastKernelAwakeDrainMah * nominalVoltageVolts / 1000f) / awakeHours
        } else {
            null
        }
        val physicalActiveWatts = effectiveActiveWatts
            ?: if (kernelAwakeWatts != null && kernelAwakeWatts in 0.05f..2.5f) kernelAwakeWatts else null

        val naturalSleepEnergyWh = if (effectiveBaselineWatts != null && deepSleepHours > 0f) effectiveBaselineWatts * deepSleepHours else 0f
        val naturalAwakeEnergyWh = if (physicalActiveWatts != null && awakeHours > 0f) {
            physicalActiveWatts * awakeHours
        } else if (awakeHours > 0f && offEnergyWh > naturalSleepEnergyWh) {
            minOf(offEnergyWh - naturalSleepEnergyWh, (effectiveBaselineWatts ?: 0.15f) * 1.5f * awakeHours)
        } else {
            0f
        }
        val naturalOffEnergyWh = naturalSleepEnergyWh + naturalAwakeEnergyWh

        // 优先采信外部有效息屏实测能耗，无有效能耗时由自底向上物理合成能量兜底，绝不人为设置超低截断压制真实能耗
        val effectiveOffEnergyWh = if (naturalOffEnergyWh > 0f && (offEnergyWh <= 0f || offEnergyWh > naturalOffEnergyWh * 1.15f)) {
            naturalOffEnergyWh
        } else if (offEnergyWh > 0f) {
            offEnergyWh
        } else if (effectiveBaselineWatts != null && naturalOffEnergyWh > 0f) {
            naturalOffEnergyWh
        } else {
            0f
        }

        val cleanConfirmedDeepSleepEnergyWh = confirmedDeepSleepEnergyWh
        val cleanConfirmedAwakeEnergyWh = confirmedAwakeEnergyWh

        val decomposedOff = calculateScreenOffAwakeAndDeepSleepEnergy(
            offEnergyWh = effectiveOffEnergyWh,
            screenOffMs = screenOffMs,
            deepSleepMs = deepSleepMs,
            awakeMs = awakeMs,
            rawSleepDrainMah = lastKernelSleepDrainMah,
            rawAwakeDrainMah = lastKernelAwakeDrainMah,
            samples = recentSamples,
            nominalVoltageVolts = nominalVoltageVolts,
            allCycleSamples = getDischargeRealtimeSamples(),
            confirmedDeepSleepEnergyWh = cleanConfirmedDeepSleepEnergyWh,
            confirmedDeepSleepDurationMs = confirmedDeepSleepDurationMs,
            confirmedAwakeEnergyWh = cleanConfirmedAwakeEnergyWh,
            confirmedAwakeDurationMs = confirmedAwakeDurationMs
        )
        val awakeEnergyWh = decomposedOff.awakeEnergyWh
        val deepSleepEnergyWh = decomposedOff.deepSleepEnergyWh
        val awakePowerWatts = decomposedOff.awakeWatts
        val deepSleepPowerWatts = decomposedOff.deepSleepWatts

        if (decomposedOff.isDecomposedAvailable) {
            if (deepSleepEnergyWh > 0f && (deepSleepMs >= confirmedDeepSleepDurationMs || confirmedDeepSleepDurationMs == 0L)) {
                confirmedDeepSleepEnergyWh = maxOf(confirmedDeepSleepEnergyWh, deepSleepEnergyWh)
                confirmedDeepSleepDurationMs = maxOf(confirmedDeepSleepDurationMs, deepSleepMs)
            }
            if (awakeEnergyWh > 0f && (awakeMs >= confirmedAwakeDurationMs || confirmedAwakeDurationMs == 0L)) {
                confirmedAwakeEnergyWh = maxOf(confirmedAwakeEnergyWh, awakeEnergyWh)
                confirmedAwakeDurationMs = maxOf(confirmedAwakeDurationMs, awakeMs)
            }
        }

        val finalOffEnergyWh = if (decomposedOff.isDecomposedAvailable && (deepSleepEnergyWh > 0f || awakeEnergyWh > 0f)) {
            deepSleepEnergyWh + awakeEnergyWh
        } else {
            effectiveOffEnergyWh
        }
        if (finalOffEnergyWh > 0f && (screenOffMs >= confirmedScreenOffDurationMs || confirmedScreenOffDurationMs == 0L)) {
            confirmedScreenOffEnergyWh = maxOf(confirmedScreenOffEnergyWh, finalOffEnergyWh)
            confirmedScreenOffDurationMs = maxOf(confirmedScreenOffDurationMs, screenOffMs)
        }
        val finalScreenOffWatts = if (screenOffHours > 0f && finalOffEnergyWh > 0f) finalOffEnergyWh / screenOffHours else screenOffPower
        val finalRealTotalEnergyWh = onEnergyWh + finalOffEnergyWh
        val finalAvgWatts = if (dischargeHours > 0f && finalRealTotalEnergyWh > 0f) finalRealTotalEnergyWh / dischargeHours else avgPower

        val (predictedFullWh, _) = BatteryCapacityManager.getInstance(context)
            .getPredictedFullCapacityWithFallback(
                fallbackCapacityWh = if (effectiveCapacity > 0f && nominalVoltageVolts > 0f) (effectiveCapacity * nominalVoltageVolts / 1000f) else null,
                fallbackCapacityMah = effectiveCapacity
            )
        val nominalTotalWh = predictedFullWh
            ?: if (effectiveCapacity > 0f && nominalVoltageVolts > 0f) (effectiveCapacity * nominalVoltageVolts / 1000f) else finalRealTotalEnergyWh
        val screenOffPercent = if (nominalTotalWh > 0f && finalOffEnergyWh > 0f) (finalOffEnergyWh / nominalTotalWh) * 100f else 0f
        val screenOnPercent = if (nominalTotalWh > 0f && onEnergyWh > 0f) (onEnergyWh / nominalTotalWh) * 100f else 0f
        val isDecomposedAvailable = decomposedOff.isDecomposedAvailable
        val awakePercent = if (isDecomposedAvailable && nominalTotalWh > 0f && awakeEnergyWh > 0f) (awakeEnergyWh / nominalTotalWh) * 100f else 0f
        val deepSleepPercent = if (isDecomposedAvailable && nominalTotalWh > 0f && deepSleepEnergyWh > 0f) (deepSleepEnergyWh / nominalTotalWh) * 100f else 0f

        val screenOffDrainMah = if (nominalVoltageVolts > 0f) (finalOffEnergyWh * 1000f) / nominalVoltageVolts else 0f
        val screenOnDrainMah = if (nominalVoltageVolts > 0f && onEnergyWh > 0f) (onEnergyWh * 1000f) / nominalVoltageVolts else 0f
        val awakeDrainMah = if (isDecomposedAvailable && nominalVoltageVolts > 0f) (awakeEnergyWh * 1000f) / nominalVoltageVolts else 0f
        val deepSleepDrainMah = if (isDecomposedAvailable && nominalVoltageVolts > 0f) (deepSleepEnergyWh * 1000f) / nominalVoltageVolts else 0f

        val effectiveAwakeCount = if (localScreenOffAwakeCount > 0) localScreenOffAwakeCount else null
        val effectiveDeepSleepCount = if (localScreenOffDeepSleepCount > 0) localScreenOffDeepSleepCount else null

        val screenOffDurStr = formatCompactDuration(screenOffMs)
        val awakeDurStr = formatCompactDuration(awakeMs)
        val deepSleepDurStr = formatCompactDuration(deepSleepMs)

        return PowerOverviewStats(
            avgPowerWatts = finalAvgWatts,
            screenOnPowerWatts = screenOnPower,
            screenOffPowerWatts = finalScreenOffWatts,
            backgroundPowerWatts = bgWatts,
            screenOnDurationText = screenOnStr,
            screenOffDurationText = screenOffDurStr,
            totalDurationText = totalStr,
            backgroundDurationText = bgDurationStr,
            remainingScreenOnText = remOnStr,
            remainingCompositeText = remCompStr,
            remainingScreenOffText = remOffStr,
            remainingBackgroundText = remBgStr,
            screenOnEnergyWh = onEnergyWh,
            totalEnergyWh = finalRealTotalEnergyWh,
            screenOffEnergyWh = finalOffEnergyWh,
            backgroundEnergyWh = allBgEnergyWh,
            usedDurationText = "$screenOnStr / $totalStr",
            remainingLifeText = remCompStr,
            screenOnDurationMs = screenOnMs,
            screenOffDurationMs = screenOffMs,
            totalDurationMs = totalMs,
            screenOffAwakeDurationMs = awakeMs,
            screenOffDeepSleepDurationMs = deepSleepMs,
            screenOffAwakeDurationText = awakeDurStr,
            screenOffDeepSleepDurationText = deepSleepDurStr,
            screenOffAwakeEnergyWh = awakeEnergyWh,
            screenOffDeepSleepEnergyWh = deepSleepEnergyWh,
            screenOffAwakePowerWatts = awakePowerWatts,
            screenOffDeepSleepPowerWatts = deepSleepPowerWatts,
            screenOffAwakePercent = awakePercent,
            screenOffDeepSleepPercent = deepSleepPercent,
            screenOffPercent = screenOffPercent,
            screenOffDrainMah = screenOffDrainMah,
            screenOffAwakeDrainMah = awakeDrainMah,
            screenOffDeepSleepDrainMah = deepSleepDrainMah,
            isScreenOffDecomposedAvailable = isDecomposedAvailable,
            screenOnPercent = screenOnPercent,
            screenOnDrainMah = screenOnDrainMah,
            screenOffAwakeCount = effectiveAwakeCount,
            screenOffDeepSleepCount = effectiveDeepSleepCount
        )
    }

    /**
     * 将浮点小时数格式化为 "14h46m" 或 "02d18h" 等友好文本。
     * 若小时数异常过大（大于 720 小时即 30 天）或为无效数值，返回 "--"。
     *
     * @param hours 小时浮点数
     * @return 格式化后的时间文本
     */
    private fun formatHoursToText(hours: Float): String {
        if (hours <= 0f || hours.isNaN() || hours.isInfinite() || hours > 720f) {
            return "--"
        }
        val totalMinutes = (hours * 60).toLong().coerceAtLeast(1L)
        val days = totalMinutes / 1440
        val h = (totalMinutes % 1440) / 60
        val m = totalMinutes % 60
        return when {
            days > 0 -> String.format(Locale.getDefault(), "%02dd%02dh", days, h)
            h > 0 -> String.format(Locale.getDefault(), "%02dh%02dm", h, m)
            else -> String.format(Locale.getDefault(), "%02dm", m)
        }
    }

    /**
     * 将毫秒时长格式化为 "01d02h"、"02h30m" 或 "58m45s" 友善文本。
     *
     * @param ms 毫秒数
     * @return 格式化文本
     */
    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val days = totalSec / 86400
        val hours = (totalSec % 86400) / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60

        return when {
            days > 0 -> String.format(Locale.getDefault(), "%02dd%02dh", days, hours)
            hours > 0 -> String.format(Locale.getDefault(), "%02dh%02dm", hours, minutes)
            else -> String.format(Locale.getDefault(), "%02dm%02ds", minutes, seconds)
        }
    }

    /**
     * 将全量耗电数据包转换为功耗时间轴状态模型。
     * 时间轴严格以开始这次放电时间（最近一次拔电时刻）为起点，当前时刻为终点。
     *
     * 将包含采样点与应用列表的完整数据包转换为功耗时间轴状态模型 [BatteryTimelineState]。
     *
     * @param fullPackage 包含采样点与应用列表的完整数据包 [FullPowerDataPackage]
     * @param metric 默认选中的指标类型，默认为 POWER [TimelineMetric]
     * @param isHistoryRecord 是否为历史快照记录，若为 true 则强制使用快照自身的起止时间与数据点构建时间轴
     * @return 转换后的时间轴状态模型 [BatteryTimelineState]
     */
    /**
     * 将硬件瞬时采样点中记录的负一屏、系统桌面与通话组件区间融合切入时间轴应用区间。
     * 若在桌面启动器区间内检测到物理采样属于负一屏或通话组件，如实切割桌面区间并将负一屏区间嵌入；
     * 若系统 UsageStats 缺失桌面事件，从物理采样点中提取桌面启动器真实活动区间，确保时间轴展示忠实反映用户真实交互。
     *
     * @param originalIntervals 原始基于 UsageStats 的应用区间列表
     * @param points 硬件放电时序采样点列表
     * @param startTs 统计起始时间戳
     * @param endTs 统计结束时间戳
     * @return 经过负一屏与桌面启动器校准后的最终应用区间列表 [List<AppActivityInterval>]
     */
    private fun reconcileAssistantIntervals(
        originalIntervals: List<AppActivityInterval>,
        points: List<PowerDischargePoint>,
        startTs: Long,
        endTs: Long
    ): List<AppActivityInterval> {
        if (points.isEmpty()) return originalIntervals

        // 1. 提取物理采样点中记录的负一屏与交互式系统组件切片
        val assistantSegments = mutableListOf<AppActivityInterval>()
        var curPkg: String? = null
        var segStart = 0L
        var segEnd = 0L

        for (pt in points.sortedBy { it.timestamp }) {
            val pkg = pt.packageName
            val isAssistantOrSpecial = !pkg.isNullOrEmpty() && (isAssistantScreenApp(pkg) || isInteractiveSystemApp(pkg)) && pt.isScreenOn
            if (isAssistantOrSpecial && pkg != null) {
                if (curPkg == pkg && pt.timestamp <= segEnd + 3000L) {
                    segEnd = pt.timestamp
                } else {
                    if (curPkg != null && segEnd > segStart) {
                        assistantSegments.add(AppActivityInterval(curPkg, segStart, segEnd))
                    }
                    curPkg = pkg
                    segStart = pt.timestamp - 1000L
                    segEnd = pt.timestamp + 500L
                }
            } else if (pt.isScreenOn && !pkg.isNullOrEmpty()) {
                // 收到桌面启动器或其它明确的三方应用亮屏点：立即切断负一屏区间，杜绝负一屏跨越桌面持续渗透
                if (curPkg != null && segEnd > segStart) {
                    assistantSegments.add(AppActivityInterval(curPkg, segStart, segEnd))
                }
                curPkg = null
                segStart = 0L
                segEnd = 0L
            }
        }
        if (curPkg != null && segEnd > segStart) {
            assistantSegments.add(AppActivityInterval(curPkg, segStart, segEnd))
        }

        // 2. 检查系统 UsageStats 是否缺失桌面启动器区间。若缺失，从采样点中提取桌面启动器切片
        val launcherSegments = mutableListOf<AppActivityInterval>()
        val hasOriginalLauncher = originalIntervals.any { isHomeLauncher(it.packageName) }
        if (!hasOriginalLauncher) {
            var curLauncherPkg: String? = null
            var launcherStart = 0L
            var launcherEnd = 0L
            for (pt in points.sortedBy { it.timestamp }) {
                val pkg = pt.packageName
                if (pt.isScreenOn && !pkg.isNullOrEmpty() && isHomeLauncher(pkg)) {
                    if (curLauncherPkg == pkg && pt.timestamp <= launcherEnd + 3000L) {
                        launcherEnd = pt.timestamp
                    } else {
                        if (curLauncherPkg != null && launcherEnd > launcherStart) {
                            launcherSegments.add(AppActivityInterval(curLauncherPkg, launcherStart, launcherEnd))
                        }
                        curLauncherPkg = pkg
                        launcherStart = pt.timestamp - 1000L
                        launcherEnd = pt.timestamp + 500L
                    }
                } else if (!pkg.isNullOrEmpty() && !isHomeLauncher(pkg)) {
                    if (curLauncherPkg != null && launcherEnd > launcherStart) {
                        launcherSegments.add(AppActivityInterval(curLauncherPkg, launcherStart, launcherEnd))
                    }
                    curLauncherPkg = null
                    launcherStart = 0L
                    launcherEnd = 0L
                }
            }
            if (curLauncherPkg != null && launcherEnd > launcherStart) {
                launcherSegments.add(AppActivityInterval(curLauncherPkg, launcherStart, launcherEnd))
            }
        }

        if (assistantSegments.isEmpty() && launcherSegments.isEmpty()) return originalIntervals

        // 3. 将原区间中的三方应用保留，对原桌面区间与新提取的桌面区间统一融合负一屏
        val allLauncherCandidates = mutableListOf<AppActivityInterval>()
        val result = mutableListOf<AppActivityInterval>()
        for (orig in originalIntervals) {
            if (!isHomeLauncher(orig.packageName)) {
                result.add(orig)
            } else {
                allLauncherCandidates.add(orig)
            }
        }
        allLauncherCandidates.addAll(launcherSegments)

        // 对所有桌面区间执行负一屏重叠切割
        for (launcher in allLauncherCandidates) {
            var currentSpans = listOf(Pair(launcher.startTs, launcher.endTs))
            for (assist in assistantSegments) {
                val nextSpans = mutableListOf<Pair<Long, Long>>()
                for (span in currentSpans) {
                    val overlapStart = maxOf(span.first, assist.startTs)
                    val overlapEnd = minOf(span.second, assist.endTs)
                    if (overlapStart < overlapEnd) {
                        if (span.first < overlapStart) {
                            nextSpans.add(Pair(span.first, overlapStart))
                        }
                        if (span.second > overlapEnd) {
                            nextSpans.add(Pair(overlapEnd, span.second))
                        }
                    } else {
                        nextSpans.add(span)
                    }
                }
                currentSpans = nextSpans
            }
            for (span in currentSpans) {
                val st = maxOf(span.first, startTs)
                val et = minOf(span.second, endTs)
                if (et > st) {
                    result.add(AppActivityInterval(launcher.packageName, st, et))
                }
            }
        }

        // 4. 加入所有负一屏区间
        for (assist in assistantSegments) {
            val st = maxOf(assist.startTs, startTs)
            val et = minOf(assist.endTs, endTs)
            if (et > st) {
                result.add(AppActivityInterval(assist.packageName, st, et))
            }
        }

        return result.sortedBy { it.startTs }
    }

    fun buildTimelineState(
        fullPackage: FullPowerDataPackage,
        metric: TimelineMetric = TimelineMetric.POWER,
        isHistoryRecord: Boolean = false
    ): BatteryTimelineState {
        val points = fullPackage.trendPoints
        val now = System.currentTimeMillis()
        val unplugTime = getLastUnplugTime()

        // 判断是否为历史快照记录（调用方显式指定，或点集最后时间早于当前拔电时刻，或点集首尾均在24小时以前）
        val isHistory = isHistoryRecord || (points.isNotEmpty() && (points.last().timestamp < (now - 3600_000L * 24) || (unplugTime > 0L && points.last().timestamp < unplugTime)))

        // 确定时间轴起点与终点：历史记录严格取快照点集首尾时间戳，实时放电取当前拔电时刻与当前时刻
        val startTs: Long
        val endTs: Long

        if (isHistory) {
            val durMs = if (fullPackage.overviewStats.totalDurationMs > 0L) {
                fullPackage.overviewStats.totalDurationMs
            } else {
                ShizukuBatteryStatsParser.parseDurationStringToMs(fullPackage.overviewStats.totalDurationText)
            }
            val firstTs = points.firstOrNull()?.timestamp ?: (now - durMs)
            val lastTs = points.lastOrNull()?.timestamp ?: now
            startTs = if (firstTs < lastTs) firstTs else (lastTs - durMs).coerceAtLeast(0L)
            endTs = maxOf(lastTs, startTs + 1000L)
        } else {
            val effectiveUnplug = if (unplugTime in 1..now) unplugTime else (points.firstOrNull()?.timestamp ?: (now - 3600_000L))
            startTs = effectiveUnplug
            endTs = max(now, startTs + 1000L)
        }

        // 1. 转换物理采样点（确保 startTs 与 endTs 100% 闭合覆盖）
        val samples = mutableListOf<BatterySample>()
        val effectiveCapacity = getEffectiveDeviceCapacityMah()
        val (predictedFullWh, _) = BatteryCapacityManager.getInstance(context)
            .getPredictedFullCapacityWithFallback(fullPackage.batterySnapshot.totalEnergyWh, effectiveCapacity)
        val totalEnergyWh = predictedFullWh
            ?: fullPackage.batterySnapshot.totalEnergyWh
            ?: BatteryEnergyCalculator.calculateTotalEnergyWh(effectiveCapacity)

        if (points.isNotEmpty()) {
            val firstPt = points.first()
            val snap = fullPackage.batterySnapshot
            val lastPt = points.last()

            val initialLevel = if (isHistory) {
                if (fullPackage.startLevelPercent in 1..100) fullPackage.startLevelPercent else firstPt.batteryLevel
            } else {
                val unplugLvl = getLastUnplugLevel()
                if (unplugLvl in 1..100 && startTs < (firstPt.timestamp - 30_000L) && unplugLvl >= firstPt.batteryLevel) {
                    unplugLvl
                } else {
                    firstPt.batteryLevel
                }
            }

            // 根据整机平均功耗与当前电压估算放电电流（取代硬编码 500mA）
            val estAvgCurrentMa = if (snap.voltageVolts > 0.5f) {
                (fullPackage.overviewStats.avgPowerWatts * 1000.0) / snap.voltageVolts
            } else {
                500.0
            }

            val initialEnergyWh = if (!isHistory) {
                val unplugWh = getLastUnplugEnergyWh()
                if (unplugWh != null && unplugWh > 0f && (totalEnergyWh == null || unplugWh <= totalEnergyWh)) {
                    unplugWh.toDouble()
                } else if (totalEnergyWh != null && totalEnergyWh > 0f) {
                    (initialLevel / 100.0) * totalEnergyWh
                } else null
            } else if (totalEnergyWh != null && totalEnergyWh > 0f) {
                (initialLevel / 100.0) * totalEnergyWh
            } else null

            // 必须包含起点采样点 (startTs)
            samples.add(
                BatterySample(
                    timestamp = startTs,
                    batteryLevel = initialLevel,
                    voltageMv = (firstPt.voltageVolts * 1000).toInt(),
                    currentMa = if (firstPt.voltageVolts > 0.5f) (firstPt.powerWatts * 1000.0 / firstPt.voltageVolts) else estAvgCurrentMa,
                    temperatureC = firstPt.temperature.toDouble(),
                    powerMw = (firstPt.powerWatts * 1000).toDouble(),
                    energyWh = initialEnergyWh
                )
            )

            for (pt in points) {
                if (pt.timestamp > startTs && pt.timestamp < endTs) {
                    val vMv = (pt.voltageVolts * 1000).toInt()
                    val pMw = (pt.powerWatts * 1000).toDouble()
                    val cMa = if (pt.voltageVolts > 0f) (pMw / pt.voltageVolts) else estAvgCurrentMa
                    val ptEnergyWh = if (totalEnergyWh != null && totalEnergyWh > 0f) {
                        (pt.batteryLevel / 100.0) * totalEnergyWh
                    } else null
                    samples.add(
                        BatterySample(
                            timestamp = pt.timestamp,
                            batteryLevel = pt.batteryLevel,
                            voltageMv = vMv,
                            currentMa = cMa,
                            temperatureC = pt.temperature.toDouble(),
                            powerMw = pMw,
                            energyWh = ptEnergyWh
                        )
                    )
                }
            }

            // 包含终点采样点 (endTs)
            if (endTs > startTs) {
                val latestPwrMw = if (lastPt.powerWatts > 0.05f) {
                    (lastPt.powerWatts * 1000).toDouble()
                } else if (fullPackage.overviewStats.avgPowerWatts > 0f) {
                    (fullPackage.overviewStats.avgPowerWatts * 1000).toDouble()
                } else {
                    0.0
                }
                val finalLevel = if (isHistory) lastPt.batteryLevel else snap.levelPercent
                val finalVoltMv = if (isHistory) {
                    if (lastPt.voltageVolts > 0f) (lastPt.voltageVolts * 1000).toInt() else (snap.voltageVolts * 1000).toInt()
                } else {
                    if (snap.voltageVolts > 0f) (snap.voltageVolts * 1000).toInt() else (lastPt.voltageVolts * 1000).toInt()
                }
                val finalTemp = if (isHistory) lastPt.temperature.toDouble() else snap.temperature.toDouble()
                val finalEnergyWh = if (totalEnergyWh != null && totalEnergyWh > 0f) {
                    (finalLevel / 100.0) * totalEnergyWh
                } else if (!isHistory && snap.energyWh > 0f) {
                    snap.energyWh.toDouble()
                } else null

                samples.add(
                    BatterySample(
                        timestamp = endTs,
                        batteryLevel = finalLevel,
                        voltageMv = finalVoltMv,
                        currentMa = estAvgCurrentMa,
                        temperatureC = finalTemp,
                        powerMw = latestPwrMw,
                        energyWh = finalEnergyWh
                    )
                )
            }
        }

        // 2. 查询高精度前台应用与屏幕状态区间，并融合硬件瞬时采样中记录的负一屏与通话切片
        val (rawAppIntervals, screenIntervals) = queryUsageIntervals(startTs, endTs)
        val appIntervals = reconcileAssistantIntervals(rawAppIntervals, points, startTs, endTs)

        // 3. 构建高精度屏幕状态区间（亮屏绿色 / 息屏浅红唤醒 / 息屏深红深度睡眠，精确到秒）
        val screenEvents = mutableListOf<ScreenEvent>()
        val realtimeSamples = if (isHistory) emptyList() else getDischargeRealtimeSamples()
        val totalAwakeMs = fullPackage.overviewStats.screenOffAwakeDurationMs
        val totalDeepSleepMs = fullPackage.overviewStats.screenOffDeepSleepDurationMs

        val onIntervals = mutableListOf<Pair<Long, Long>>()
        if (screenIntervals.isNotEmpty()) {
            for (s in screenIntervals) {
                val st = maxOf(s.startTs, startTs)
                val et = minOf(s.endTs, endTs)
                if (et > st) onIntervals.add(Pair(st, et))
            }
        } else {
            // 当缺乏底层系统屏幕交互事件流时，优先采用硬件物理采样中的真实点亮状态，其次容错提取非桌面的真实三方前台应用区间
            val onSamples = realtimeSamples.filter { it.isScreenOn && it.timestamp in startTs..endTs }
            if (onSamples.size >= 2) {
                var segStart = onSamples.first().timestamp
                var lastTs = segStart
                for (i in 1 until onSamples.size) {
                    val sTs = onSamples[i].timestamp
                    if (sTs - lastTs <= 15_000L) {
                        lastTs = sTs
                    } else {
                        onIntervals.add(Pair(segStart, lastTs))
                        segStart = sTs
                        lastTs = sTs
                    }
                }
                onIntervals.add(Pair(segStart, lastTs))
            } else {
                for (a in appIntervals) {
                    // 核心防护：严禁将桌面启动器或待机伪区间误当做亮屏区间，杜绝息屏时段被伪造为全亮屏
                    if (isHomeLauncher(a.packageName) || com.battery.analysis.model.AppPowerUsageItem.isSystemUiStandbyPackage(a.packageName)) continue
                    val st = maxOf(a.startTs, startTs)
                    val et = minOf(a.endTs, endTs)
                    if (et > st) onIntervals.add(Pair(st, et))
                }
            }
        }

        if (onIntervals.isNotEmpty()) {
            val sortedOn = onIntervals.sortedBy { it.first }
            val mergedOn = mutableListOf<Pair<Long, Long>>()
            var cur = sortedOn[0]
            for (i in 1 until sortedOn.size) {
                val nxt = sortedOn[i]
                if (nxt.first <= cur.second + 1000L) {
                    cur = Pair(cur.first, maxOf(cur.second, nxt.second))
                } else {
                    mergedOn.add(cur)
                    cur = nxt
                }
            }
            mergedOn.add(cur)

            var cursor = startTs
            for (onSpan in mergedOn) {
                if (onSpan.first > cursor) {
                    // 息屏区间（细分为浅红唤醒与深红深度睡眠）
                    screenEvents.addAll(
                        splitScreenOffEvents(
                            offStartTs = cursor,
                            offEndTs = onSpan.first,
                            realtimeSamples = realtimeSamples,
                            totalAwakeMs = totalAwakeMs,
                            totalDeepSleepMs = totalDeepSleepMs
                        )
                    )
                }
                val onStart = maxOf(onSpan.first, cursor)
                if (onSpan.second > onStart) {
                    // 亮屏区间（精确到秒，绿色）
                    screenEvents.add(ScreenEvent(onStart, onSpan.second, true))
                }
                cursor = maxOf(cursor, onSpan.second)
            }
            if (cursor < endTs) {
                // 尾部息屏区间（细分为浅红唤醒与深红深度睡眠）
                screenEvents.addAll(
                    splitScreenOffEvents(
                        offStartTs = cursor,
                        offEndTs = endTs,
                        realtimeSamples = realtimeSamples,
                        totalAwakeMs = totalAwakeMs,
                        totalDeepSleepMs = totalDeepSleepMs
                    )
                )
            }
        } else if (points.isNotEmpty()) {
            // 回退到 points 中的亮/息屏标记
            var currentScreenOn = points[0].isScreenOn
            var segmentStart = startTs
            for (i in 1 until points.size) {
                val pt = points[i]
                if (pt.isScreenOn != currentScreenOn) {
                    if (currentScreenOn) {
                        screenEvents.add(ScreenEvent(segmentStart, pt.timestamp, true))
                    } else {
                        screenEvents.addAll(
                            splitScreenOffEvents(
                                offStartTs = segmentStart,
                                offEndTs = pt.timestamp,
                                realtimeSamples = realtimeSamples,
                                totalAwakeMs = totalAwakeMs,
                                totalDeepSleepMs = totalDeepSleepMs
                            )
                        )
                    }
                    segmentStart = pt.timestamp
                    currentScreenOn = pt.isScreenOn
                }
            }
            if (currentScreenOn) {
                screenEvents.add(ScreenEvent(segmentStart, endTs, true))
            } else {
                screenEvents.addAll(
                    splitScreenOffEvents(
                        offStartTs = segmentStart,
                        offEndTs = endTs,
                        realtimeSamples = realtimeSamples,
                        totalAwakeMs = totalAwakeMs,
                        totalDeepSleepMs = totalDeepSleepMs
                    )
                )
            }
        }

        // 4. 构建 App 活动时间轴事件列表
        val appMap = fullPackage.appList.associateBy { it.packageName }
        val appEvents = mutableListOf<AppTimelineEvent>()

        // 预先批量一次性查询时间轴全区间内的双通道网络流量，过滤掉无流量 UID 的高频跨进程 IPC
        val totalNetMap = if (appIntervals.isNotEmpty() && startTs < endTs) {
            networkStatsHelper.getAllUidsNetworkBytes(startTs, endTs)
        } else {
            emptyMap()
        }

        for (interval in appIntervals) {
            val pkg = interval.packageName
            val item = appMap[pkg]
            val isStandby = com.battery.analysis.model.AppPowerUsageItem.isSystemUiStandbyPackage(pkg)
            val isLauncher = isHomeLauncher(pkg)
            val rawDuration = (interval.endTs - interval.startTs).coerceAtLeast(0L)
            val effectiveEndTs = if ((isStandby || isLauncher) && item != null && item.foregroundTimeMs > 0L && rawDuration > item.foregroundTimeMs) {
                // 物理约束：若桌面启动器或待机区间因缺乏暂停事件导致未闭合泄露，截断至真实已核验的前台工时，杜绝虚假跨越息屏
                minOf(interval.endTs, interval.startTs + item.foregroundTimeMs)
            } else {
                interval.endTs
            }
            val duration = (effectiveEndTs - interval.startTs).coerceAtLeast(0L)
            val info = getAppInfo(pkg)
            val appName = item?.appName ?: info.second
            val uid = info.third

            val directWh = item?.energyWh?.toDouble()
            val directMwh = directWh?.times(1000.0)
            val avgMw = item?.let { it.avgPowerWatts * 1000.0 } ?: 0.0
            val peakMw = avgMw // 无瞬时时序切片时峰值等于平均功率

            val appCpuMs = if (duration > 0L && item != null && item.foregroundTimeMs > 0L) {
                ((item.cpuTimeMs * duration) / item.foregroundTimeMs).coerceAtMost(duration)
            } else {
                item?.cpuTimeMs ?: 0L
            }

            // 极致性能优化：网络流量采用时间加权比例分配，彻底消除针对每个子切片频繁发起的 40~100+ 次系统 NetworkStatsManager 跨进程远程 Binder IPC
            val totalUidNetBytes = if (totalNetMap.isNotEmpty()) (totalNetMap[uid] ?: 0L) else (item?.networkBytes ?: 0L)
            val appNetBytes = if (totalUidNetBytes <= 0L) {
                0L
            } else if (duration > 0L && item != null && item.foregroundTimeMs > 0L) {
                ((totalUidNetBytes * duration) / item.foregroundTimeMs).coerceAtMost(totalUidNetBytes)
            } else {
                totalUidNetBytes
            }
            val appWakeMs = item?.wakelockTimeMs ?: 0L
            val appGpsMs = item?.gpsTimeMs ?: 0L

            appEvents.add(
                AppTimelineEvent(
                    packageName = pkg,
                    uid = uid,
                    appName = appName,
                    icon = null,
                    startTime = interval.startTs,
                    endTime = effectiveEndTs,
                    durationMs = duration,
                    screenOn = true,
                    energyMwh = directMwh,
                    averagePowerMw = avgMw,
                    peakPowerMw = peakMw,
                    cpuTimeMs = appCpuMs,
                    networkBytes = appNetBytes,
                    wakelockTimeMs = appWakeMs,
                    gpsTimeMs = appGpsMs,
                    confidence = if (fullPackage.isShizukuRealData) ConfidenceLevel.HIGH else ConfidenceLevel.MEDIUM,
                    source = if (fullPackage.isShizukuRealData) EnergySource.BATTERY_STATS else EnergySource.ESTIMATED
                )
            )
        }

        // 5. 补全亮屏期间未运行第三方应用的空白空隙为“系统界面 / 桌面待机”时间轴事件
        fillStandbyEventsForUncoveredScreenOn(screenEvents, appEvents, appMap, fullPackage)

        // 6. 实时监控状态闭合校准：确保最新时刻（endTs / now）若处于亮屏状态且存在真实前台事件，平滑顺延至 endTs
        if (!isHistory && endTs >= now - 120_000L && screenEvents.any { it.isScreenOn && it.endTime >= endTs - 10_000L }) {
            val lastAppEvent = appEvents.maxByOrNull { it.endTime }
            if (lastAppEvent != null && lastAppEvent.endTime < endTs && lastAppEvent.endTime >= endTs - 60_000L) {
                // 若末尾最后一个真实前台应用事件与当前时间接近（60 秒内），平滑顺延其 endTime 至 endTs
                val idx = appEvents.indexOf(lastAppEvent)
                if (idx >= 0) {
                    appEvents[idx] = lastAppEvent.copy(
                        endTime = endTs,
                        durationMs = max(0L, endTs - lastAppEvent.startTime)
                    )
                }
            }
            // 若末尾原本缺失前台事件或整个周期无前台事件，严格如实保持为空，绝不凭空捏造事件闭合
        }

        return BatteryTimelineState(
            startTimestamp = startTs,
            endTimestamp = endTs,
            visibleStartTimestamp = startTs,
            visibleEndTimestamp = endTs,
            zoomScale = 1.0f,
            scrollOffset = 0.0f,
            screenEvents = screenEvents,
            appEvents = appEvents,
            batterySamples = samples,
            selectedMetric = metric,
            totalEnergyWh = totalEnergyWh
        )
    }

    /**
     * 补全亮屏时间段内未命中第三方前台应用的时间空隙，生成系统界面与桌面待机时间轴事件。
     * 严格忠实反映亮屏期间未运行三方应用时（如处于系统桌面、负一屏或锁屏）的系统界面待机真实能耗与时长。
     *
     * @param screenEvents 屏幕点亮与熄屏状态事件列表
     * @param appEvents 已构建的应用前台活动事件列表
     * @param appMap 包含“系统界面 / 桌面待机”统计项的应用映射表
     * @param fullPackage 完整放电周期能耗数据包
     */
    private fun fillStandbyEventsForUncoveredScreenOn(
        screenEvents: List<ScreenEvent>,
        appEvents: MutableList<AppTimelineEvent>,
        appMap: Map<String, AppPowerUsageItem>,
        fullPackage: FullPowerDataPackage
    ) {
        val standbyItem = appMap[com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY]
        val standbyInfo = getAppInfo(com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY)
        val standbyName = standbyItem?.appName ?: standbyInfo.second
        val standbyUid = standbyInfo.third
        val standbyAvgMw = standbyItem?.let { it.avgPowerWatts * 1000.0 } ?: 0.0
        // 若列表未提供待机功耗，采用整机亮屏物理平均功耗作为备选，杜绝虚假编造
        val screenOnFallbackMw = (fullPackage.overviewStats.screenOnPowerWatts.toDouble() * 1000.0).takeIf { it > 0.0 } ?: 1000.0
        val effectiveStandbyAvgMw = if (standbyAvgMw > 0.0) standbyAvgMw else screenOnFallbackMw

        // 筛选出所有有效亮屏事件区间
        val onEvents = screenEvents.filter { it.isScreenOn && it.endTime > it.startTime }
        if (onEvents.isEmpty()) return

        for (onEvent in onEvents) {
            val onStart = onEvent.startTime
            val onEnd = onEvent.endTime

            // 筛选出该亮屏区间内与其有交集的已有应用事件（排除桌面待机本身以防重复累加）
            val overlaps = appEvents.filter {
                it.packageName != com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY &&
                it.startTime < onEnd && it.endTime > onStart
            }.sortedBy { it.startTime }

            var curCursor = onStart
            for (overlap in overlaps) {
                val appStart = maxOf(overlap.startTime, onStart)
                val appEnd = minOf(overlap.endTime, onEnd)
                if (appStart > curCursor + 500L) {
                    val gapDuration = appStart - curCursor
                    val standbyEnd = appStart
                    val gapEnergyMwh = if (standbyItem != null && standbyItem.foregroundTimeMs > 0L) {
                        (standbyItem.energyWh * 1000.0 * gapDuration) / standbyItem.foregroundTimeMs
                    } else {
                        (effectiveStandbyAvgMw * gapDuration) / 3600000.0
                    }
                    appEvents.add(
                        AppTimelineEvent(
                            packageName = com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY,
                            uid = standbyUid,
                            appName = standbyName,
                            icon = null,
                            startTime = curCursor,
                            endTime = standbyEnd,
                            durationMs = gapDuration,
                            screenOn = true,
                            energyMwh = gapEnergyMwh,
                            averagePowerMw = effectiveStandbyAvgMw,
                            peakPowerMw = effectiveStandbyAvgMw,
                            cpuTimeMs = 0L,
                            networkBytes = 0L,
                            wakelockTimeMs = 0L,
                            gpsTimeMs = 0L,
                            confidence = ConfidenceLevel.HIGH,
                            source = EnergySource.ESTIMATED
                        )
                    )
                }
                curCursor = maxOf(curCursor, appEnd)
            }

            if (onEnd > curCursor + 500L) {
                val gapDuration = onEnd - curCursor
                val standbyEnd = onEnd
                val gapEnergyMwh = if (standbyItem != null && standbyItem.foregroundTimeMs > 0L) {
                    (standbyItem.energyWh * 1000.0 * gapDuration) / standbyItem.foregroundTimeMs
                } else {
                    (effectiveStandbyAvgMw * gapDuration) / 3600000.0
                }
                appEvents.add(
                    AppTimelineEvent(
                        packageName = com.battery.analysis.model.AppPowerUsageItem.PACKAGE_SYSTEM_UI_STANDBY,
                        uid = standbyUid,
                        appName = standbyName,
                        icon = null,
                        startTime = curCursor,
                        endTime = standbyEnd,
                        durationMs = gapDuration,
                        screenOn = true,
                        energyMwh = gapEnergyMwh,
                        averagePowerMw = effectiveStandbyAvgMw,
                        peakPowerMw = effectiveStandbyAvgMw,
                        cpuTimeMs = 0L,
                        networkBytes = 0L,
                        wakelockTimeMs = 0L,
                        gpsTimeMs = 0L,
                        confidence = ConfidenceLevel.HIGH,
                        source = EnergySource.ESTIMATED
                    )
                )
            }
        }
        // 补充完成后重新按照事件起始时间正序排列
        appEvents.sortBy { it.startTime }
    }



    /**
     * 将唤醒或深度睡眠时长毫秒数格式化为贴合界面的自然中文显示文本（如 "50 分钟"、"6 时 3 分"）。
     *
     * @param durationMs 时长（毫秒）
     * @return 格式化后的中文时长文本
     */
    private fun formatSleepAwakeDuration(durationMs: Long): String {
        val isZh = java.util.Locale.getDefault().language.startsWith("zh")
        if (durationMs <= 0L) return if (isZh) "0 分钟" else "0 min"
        val totalSecs = durationMs / 1000L
        if (totalSecs < 60L) {
            return if (isZh) "${totalSecs.coerceAtLeast(1L)} 秒" else "${totalSecs.coerceAtLeast(1L)}s"
        }
        val totalMins = totalSecs / 60L
        if (totalMins < 60L) {
            return if (isZh) "$totalMins 分钟" else "${totalMins}m"
        }
        val hours = totalMins / 60L
        val mins = totalMins % 60L
        return if (mins > 0L) {
            if (isZh) "$hours 时 $mins 分" else "${hours}h ${mins}m"
        } else {
            if (isZh) "$hours 小时" else "${hours}h"
        }
    }

    /**
     * 加权功率样本数据类，用于按切片持续时长加权统计功率分位数。
     *
     * @property powerWatts 该时间切片内的平均放电功率（单位：瓦特 W）
     * @property durationMs 该时间切片的持续时长（单位：毫秒）
     */
    private data class WeightedPowerSample(
        val powerWatts: Double,
        val durationMs: Long
    )

    /**
     * 息屏休眠长间隔断层样本数据类。
     *
     * @property energyWh 该长间隔端点梯形积分能量（单位：瓦时 Wh）
     * @property durationMs 该长间隔持续时长（单位：毫秒）
     */
    private data class LongIntervalSample(
        val energyWh: Double,
        val durationMs: Long
    )

    /**
     * 放电时序微积分与工况功率统计结果数据类。
     * 能量与各工况平均功耗完全由真实微积分与稳健基线外推闭环产生。
     *
     * @property totalDisplayEnergyWh 总消耗能量（单位：瓦时 Wh）
     * @property screenOnDisplayEnergyWh 亮屏消耗能量（单位：瓦时 Wh）
     * @property screenOffDisplayEnergyWh 息屏消耗能量（单位：瓦时 Wh）
     * @property averagePowerWatts 总平均放电功耗（单位：瓦特 W）
     * @property screenOnPowerWatts 亮屏平均放电功耗（单位：瓦特 W）
     * @property screenOffPowerWatts 息屏平均放电功耗（单位：瓦特 W）
     * @property totalDurationMs 总放电时长（单位：毫秒）
     * @property screenOnDurationMs 亮屏放电时长（单位：毫秒）
     * @property screenOffDurationMs 息屏放电时长（单位：毫秒）
     */


    /**
     * 基于时序物理放电采样点切片微积分设备在指定时间区间内的真实消耗能量（单位：瓦时 Wh）与平均功率（单位：瓦特 W）。
     * 遵循物理数值梯形微积分模型与稳健基线外推机制
     *
     * @param samples 物理放电时序采样点列表
     * @param filterScreenOn 过滤亮灭屏条件，null 表示全部，true 仅亮屏，false 仅息屏
     * @return 包含真实积分能量（Wh）与平均功耗（W）的键值对 [Pair<Float, Float>]
     */
    fun calculatePhysicalIntegratedEnergyAndPower(
        samples: List<PowerDischargePoint>,
        filterScreenOn: Boolean? = null
    ): Pair<Float, Float> {
        val stats = computeDischargePowerStats(samples)
        if (stats == null) {
            val single = samples.firstOrNull()
            return if (single != null && (filterScreenOn == null || single.isScreenOn == filterScreenOn)) {
                Pair(0f, single.powerWatts)
            } else {
                Pair(0f, 0f)
            }
        }
        return when (filterScreenOn) {
            null -> Pair(stats.totalDisplayEnergyWh, stats.averagePowerWatts)
            true -> Pair(stats.screenOnDisplayEnergyWh, stats.screenOnPowerWatts)
            false -> Pair(stats.screenOffDisplayEnergyWh, stats.screenOffPowerWatts)
        }
    }
}

/**
 * 实时电池状态快照数据类。
 *
 * @property levelPercent 电量百分比
 * @property voltageVolts 电压
 * @property temperature 温度
 * @property energyWh 能量
 * @property isCharging 充电状态
 * @property totalEnergyWh 电池总能量（单位：Wh，若无法获取真实基准容量则为 null）
 * @property totalEnergyInfo 电池物理总能量及获取来源详情（可选，若无法获取则为 null）
 */
data class BatteryStatusSnapshot(
    val levelPercent: Int,
    val voltageVolts: Float,
    val temperature: Float,
    val energyWh: Float,
    val isCharging: Boolean,
    val totalEnergyWh: Float? = null,
    val totalEnergyInfo: com.battery.analysis.util.BatteryTotalEnergyInfo? = null
)

/**
 * 功耗指标概览数据类（支持功耗、时间、续航三大卡片的四行精准数值呈现，包含后台功耗与各阶段能量）。
 *
 * @property avgPowerWatts 综合平均放电功耗（单位：W）
 * @property screenOnPowerWatts 亮屏平均放电功耗（单位：W）
 * @property screenOffPowerWatts 息屏待机放电功耗（单位：W）
 * @property backgroundPowerWatts 后台运行平均放电功耗（单位：W）
 * @property screenOnDurationText 亮屏持续时长文本（如 "5h5m"）
 * @property screenOffDurationText 息屏待机时长文本（如 "8h39m"）
 * @property totalDurationText 放电总计耗时文本（如 "13h44m"）
 * @property backgroundDurationText 后台运行总时长文本（如 "8h39m"）
 * @property remainingScreenOnText 持续亮屏理论续航（如 "6h30m"）
 * @property remainingCompositeText 综合混合理论续航（如 "14h46m"）
 * @property remainingScreenOffText 纯息屏待机理论续航（如 "2d18h"）
 * @property remainingBackgroundText 纯后台待机理论续航（如 "3d12h"）
 * @property screenOnEnergyWh 亮屏期间消耗总能量（单位：瓦时 Wh）
 * @property totalEnergyWh 全局放电消耗总能量（单位：瓦时 Wh）
 * @property screenOffEnergyWh 息屏期间消耗总能量（单位：瓦时 Wh）
 * @property backgroundEnergyWh 后台运行期间消耗总能量（单位：瓦时 Wh）
 * @property usedDurationText 兼容保留字段
 * @property remainingLifeText 兼容保留字段
 * @property screenOnDurationMs 亮屏持续实际物理毫秒数
 * @property screenOffDurationMs 息屏持续实际物理毫秒数
 * @property totalDurationMs 放电总周期实际物理毫秒数
 * @property screenOffAwakeDurationMs 息屏期间处于唤醒活跃状态的实际物理毫秒数
 * @property screenOffDeepSleepDurationMs 息屏期间处于深度休眠挂起状态的实际物理毫秒数
 * @property screenOffAwakeDurationText 息屏唤醒时长格式化文本（如 "50 分钟"）
 * @property screenOffDeepSleepDurationText 深度睡眠时长格式化文本（如 "6 时 3 分"）
 * @property screenOffAwakeEnergyWh 息屏唤醒期间消耗能量（单位：瓦时 Wh）
 * @property screenOffDeepSleepEnergyWh 深度睡眠期间消耗能量（单位：瓦时 Wh）
 * @property screenOffAwakePowerWatts 息屏唤醒期间平均放电功耗（单位：W）
 * @property screenOffDeepSleepPowerWatts 深度睡眠期间平均放电功耗（单位：W）
 * @property screenOffAwakePercent 息屏唤醒消耗能量占整机总容量百分比
 * @property screenOffDeepSleepPercent 深度睡眠消耗能量占整机总容量百分比
 * @property screenOffPercent 息屏消耗总能量占整机总容量百分比
 * @property screenOffDrainMah 息屏消耗总电荷量（单位：毫安时 mAh）
 * @property screenOffAwakeDrainMah 息屏唤醒期间消耗电荷量（单位：毫安时 mAh）
 * @property screenOffDeepSleepDrainMah 深度睡眠期间消耗电荷量（单位：毫安时 mAh）
 * @property isScreenOffDecomposedAvailable 息屏唤醒与深度休眠细分能耗是否真实可得（若无底层依据则为 false，UI 展示未获取）
 * @property screenOnPercent 亮屏消耗能量占整机总容量百分比
 * @property screenOnDrainMah 亮屏消耗总电荷量（单位：毫安时 mAh）
 * @property screenOffAwakeCount 息屏唤醒总次数（若未获取为 null）
 * @property screenOffDeepSleepCount 进入深度睡眠总次数（若未获取为 null）
 * @property screenOnCount 屏幕点亮总次数（若未获取为 null）
 */
data class PowerOverviewStats(
    val avgPowerWatts: Float,
    val screenOnPowerWatts: Float = 0f,
    val screenOffPowerWatts: Float = 0f,
    val backgroundPowerWatts: Float = 0f,
    val screenOnDurationText: String = "",
    val screenOffDurationText: String = "",
    val totalDurationText: String = "",
    val backgroundDurationText: String = "",
    val remainingScreenOnText: String = "",
    val remainingCompositeText: String = "",
    val remainingScreenOffText: String = "",
    val remainingBackgroundText: String = "",
    val screenOnEnergyWh: Float = 0f,
    val totalEnergyWh: Float = 0f,
    val screenOffEnergyWh: Float = 0f,
    val backgroundEnergyWh: Float = 0f,
    val usedDurationText: String = "",
    val remainingLifeText: String = "",
    val screenOnDurationMs: Long = 0L,
    val screenOffDurationMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val screenOffAwakeDurationMs: Long = 0L,
    val screenOffDeepSleepDurationMs: Long = 0L,
    val screenOffAwakeDurationText: String = "",
    val screenOffDeepSleepDurationText: String = "",
    val screenOffAwakeEnergyWh: Float = 0f,
    val screenOffDeepSleepEnergyWh: Float = 0f,
    val screenOffAwakePowerWatts: Float = 0f,
    val screenOffDeepSleepPowerWatts: Float = 0f,
    val screenOffAwakePercent: Float = 0f,
    val screenOffDeepSleepPercent: Float = 0f,
    val screenOffPercent: Float = 0f,
    val screenOffDrainMah: Float = 0f,
    val screenOffAwakeDrainMah: Float = 0f,
    val screenOffDeepSleepDrainMah: Float = 0f,
    val isScreenOffDecomposedAvailable: Boolean = true,
    val screenOnPercent: Float = 0f,
    val screenOnDrainMah: Float = 0f,
    val screenOffAwakeCount: Int? = null,
    val screenOffDeepSleepCount: Int? = null,
    val screenOnCount: Int? = null
)

/**
 * 完整耗电统计数据包。
 *
 * @property batterySnapshot 电池基本参数
 * @property overviewStats 核心指标
 * @property appList 各应用耗电数据
 * @property trendPoints 放电折线图点集
 * @property isShizukuRealData 是否为 Shizuku 真实解析数据
 * @property startLevelPercent 开始记录放电时的电量百分比（默认 -1 表示未指定）
 */
data class FullPowerDataPackage(
    val batterySnapshot: BatteryStatusSnapshot,
    val overviewStats: PowerOverviewStats,
    val appList: List<AppPowerUsageItem>,
    val trendPoints: List<PowerDischargePoint>,
    val isShizukuRealData: Boolean,
    val startLevelPercent: Int = -1
)

/**
 * 放电会话亮屏做功与掉电核心特征数据类。
 *
 * @property screenOnEnergyWh 纯亮屏期间实测积分总能量（单位：Wh）
 * @property screenOnDropPercent 纯亮屏期间对应的电池百分比净掉电（如 25.2%）
 * @property screenOnDurationMs 纯亮屏累计放电物理时长（毫秒）
 * @property startSoc 亮屏期间的起始最高电量百分比
 * @property endSoc 亮屏期间的终止最低电量百分比
 * @property sampleCount 参与亮屏积分的有效采样点总数
 */
data class ScreenOnDischargeMetrics(
    val screenOnEnergyWh: Float,
    val screenOnDropPercent: Float,
    val screenOnDurationMs: Long,
    val startSoc: Float,
    val endSoc: Float,
    val sampleCount: Int
)

