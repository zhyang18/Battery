package com.battery.analysis.model

import android.content.Context
import com.battery.analysis.R
import com.battery.analysis.domain.estimator.BatteryChargeIntegrator
import com.battery.analysis.domain.estimator.IntegrablePoint
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 充电历史快照记录实体类。
 * 用于本地 SQLite 持久化记录用户每次充电会话的完整历史账本，包括起止时间、电量增量、充入能量、均值/峰值物理参数及息屏统计指标。
 *
 * @property id 唯一自增主键或时间戳主键
 * @property recordTime 记录生成时刻的友好格式化字符串（如 "2026-09-07 11:39:20"）
 * @property startTimestamp 充电开始时间戳（毫秒）
 * @property endTimestamp 充电结束时间戳（毫秒）
 * @property durationMs 充电总持续时长（毫秒）
 * @property startLevel 接入充电时的电量百分比（0~100）
 * @property endLevel 断开充电时的电量百分比（0~100）
 * @property levelGain 本次充电充入的电量净增量百分比
 * @property chargedEnergyWh 本次充电累计充入的能量（单位：Wh）
 * @property avgPowerWatts 充电过程中的平均功率（单位：W）
 * @property maxPowerWatts 充电过程中的峰值功率（单位：W）
 * @property maxTemperature 充电过程中的最高电池温度（单位：℃）
 * @property chargeType 充电连接类型描述（如 "交流快充"、"USB充电" 等）
 * @property screenOffDurationMs 息屏充电持续时长（毫秒）
 * @property screenOffLevelGain 息屏充电充入电量百分比
 * @property screenOffEnergyWh 息屏充电充入能量（单位：Wh）
 * @property samplePointsJson 充电全过程采样物理点序列化 JSON 字符串（包含功率、电量、温度等）
 * @property chargedMah 会话期间全分辨率实时梯形安时积分累计的净充入电荷量（单位：mAh；旧历史记录为 0f）
 * @property screenOffChargedMah 息屏阶段全分辨率实时累计净充入电荷量（单位：mAh；旧历史记录为 0f）
 * @property chargeCounterDeltaMah 硬件库仑计 CHARGE_COUNTER 净变化量（单位：mAh；无硬件支持或旧记录为 0f）
 */
data class ChargingHistoryRecord(
    val id: Long = System.currentTimeMillis(),
    val recordTime: String,
    val startTimestamp: Long,
    val endTimestamp: Long,
    val durationMs: Long,
    val startLevel: Int,
    val endLevel: Int,
    val levelGain: Int,
    val chargedEnergyWh: Float,
    val avgPowerWatts: Float,
    val maxPowerWatts: Float,
    val maxTemperature: Float,
    val chargeType: String,
    val screenOffDurationMs: Long = 0L,
    val screenOffLevelGain: Int = 0,
    val screenOffEnergyWh: Float = 0f,
    val samplePointsJson: String = "",
    val chargedMah: Float = 0f,
    val screenOffChargedMah: Float = 0f,
    val chargeCounterDeltaMah: Float = 0f
) {
    /**
     * 格式化输出本次充电总持续时长的友好文本（如 "15m20s" 或 "1h20m15s"）。
     *
     * @return 格式化后的持续时长字符串
     */
    fun getFormattedDuration(): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.getDefault(), "%02dh%02dm%02ds", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.getDefault(), "%02dm%02ds", minutes, seconds)
        }
    }

    /**
     * 计算亮屏充电持续时长（毫秒）。
     * 由总充电时长与息屏充电时长的物理差值计算得到。
     *
     * @return 亮屏充电持续时长（毫秒）
     */
    fun getScreenOnDurationMs(): Long {
        return (durationMs - screenOffDurationMs).coerceAtLeast(0L)
    }

    /**
     * 格式化输出亮屏充电时长的友好文本（如 "10m15s" 或 "01h20m15s"）。
     *
     * @return 格式化后的亮屏持续时长字符串
     */
    fun getFormattedScreenOnDuration(): String {
        val totalSec = (getScreenOnDurationMs() / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.getDefault(), "%02dh%02dm%02ds", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.getDefault(), "%02dm%02ds", minutes, seconds)
        }
    }

    /**
     * 获取经过物理守恒与真实采样点自愈校准后的真实结束电量百分比。
     * 当历史数据因进程断电异常被放电电量污染时，依据真实采样点终点值与息屏充入物理增量自愈恢复真实结束电量。
     *
     * @return 校准后的真实结束电量百分比
     */
    fun getEffectiveEndLevel(): Int {
        val points = getSamplePoints()
        val sampleLastLevel = points.lastOrNull()?.batteryLevel ?: -1
        val sampleMaxLevel = if (points.isNotEmpty()) points.maxOf { it.batteryLevel } else -1
        val candidateLevel = maxOf(endLevel, sampleLastLevel, sampleMaxLevel)
        return maxOf(candidateLevel, startLevel + screenOffLevelGain).coerceIn(0, 100)
    }

    /**
     * 获取经过校准后的总充入电量增量百分比。
     * 确保总充入电量不低于息屏充入电量，忠实反映真实充电增量。
     *
     * @return 真实充入电量增量百分比
     */
    fun getEffectiveLevelGain(): Int {
        val effectiveEnd = getEffectiveEndLevel()
        val computedGain = (effectiveEnd - startLevel).coerceAtLeast(0)
        return maxOf(levelGain, computedGain, screenOffLevelGain)
    }

    /**
     * 计算亮屏充电充入电量百分比。
     * 由总充入电量增量与息屏充入电量增量的差值计算得出，确保符合物理守恒（非负）。
     *
     * @return 亮屏充电充入电量增量百分比
     */
    fun getScreenOnLevelGain(): Int {
        val effectiveGain = getEffectiveLevelGain()
        return (effectiveGain - screenOffLevelGain).coerceAtLeast(0)
    }

    /**
     * 格式化输出息屏充电时长的友好文本（如 "10m15s" 或 "01h20m15s"）。
     *
     * @return 格式化后的息屏持续时长字符串
     */
    fun getFormattedScreenOffDuration(): String {
        val totalSec = (screenOffDurationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(java.util.Locale.getDefault(), "%02dh%02dm%02ds", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.getDefault(), "%02dm%02ds", minutes, seconds)
        }
    }

    /**
     * 本地缓存的起止时间范围文本（通过 lazy 懒加载仅计算一次，消除列表滑动复用时的重复计算与 GC 开销）。
     */
    @delegate:Transient
    private val cachedFormattedTimeRange: String by lazy { computeFormattedTimeRange() }

    /**
     * 本地缓存的时长及电量增量摘要文本（通过 lazy 懒加载仅计算一次）。
     */
    @delegate:Transient
    private val cachedFormattedDurationAndGain: String by lazy { computeFormattedDurationAndGain() }

    /**
     * 解析并获取本次充电记录的起止时间范围文本（包含开始时间与结束时间）。
     * 若起止为同一天则显示为 "yyyy/MM/dd HH:mm~HH:mm"；
     * 若起止为同年跨天则显示为 "yyyy/MM/dd HH:mm~MM/dd HH:mm"（去掉结束时间年份）；
     * 若跨年则显示为 "yyyy/MM/dd HH:mm~yyyy/MM/dd HH:mm"。
     *
     * @return 格式化后的起止时间范围字符串
     */
    fun getFormattedTimeRange(): String {
        return cachedFormattedTimeRange
    }

    /**
     * 实际计算起止时间范围文本的内部高效推导方法。
     *
     * @return 格式化后的起止时间范围字符串
     */
    private fun computeFormattedTimeRange(): String {
        val startTs = if (startTimestamp > 0L) startTimestamp else (endTimestamp - durationMs).coerceAtLeast(0L)
        val endTs = if (endTimestamp > 0L) endTimestamp else id

        val startDate = java.util.Date(startTs)
        val endDate = java.util.Date(endTs)

        val dayFmt = DATE_FORMAT_DAY_ONLY.get() ?: java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault())
        val yearFmt = DATE_FORMAT_YEAR_ONLY.get() ?: java.text.SimpleDateFormat("yyyy", java.util.Locale.getDefault())
        val fullFmt = DATE_FORMAT_FULL.get() ?: java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.getDefault())
        val timeFmt = DATE_FORMAT_TIME_ONLY.get() ?: java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val monthDayFmt = DATE_FORMAT_MONTH_DAY.get() ?: java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.getDefault())

        return if (dayFmt.format(startDate) == dayFmt.format(endDate)) {
            "${fullFmt.format(startDate)}~${timeFmt.format(endDate)}"
        } else if (yearFmt.format(startDate) == yearFmt.format(endDate)) {
            "${fullFmt.format(startDate)}~${monthDayFmt.format(endDate)}"
        } else {
            "${fullFmt.format(startDate)}~${fullFmt.format(endDate)}"
        }
    }

    /**
     * 获取按设计图样式的时长及电量增量摘要文本（如 "25m · 20%~85%(+65%)" 或 "01h20m · 20%~85%(+65%)"）。
     *
     * @return 格式化后的时长与电量变化字符串
     */
    fun getFormattedDurationAndGain(): String {
        return cachedFormattedDurationAndGain
    }

    /**
     * 实际计算时长及电量增量摘要文本的内部方法。
     *
     * @return 格式化后的时长与电量变化字符串
     */
    private fun computeFormattedDurationAndGain(): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val shortDur = if (hours > 0L) {
            String.format(java.util.Locale.getDefault(), "%02dh%02dm", hours, minutes)
        } else {
            String.format(java.util.Locale.getDefault(), "%02dm", minutes)
        }
        val effectiveEnd = getEffectiveEndLevel()
        val effectiveGain = getEffectiveLevelGain()
        val gainSign = if (effectiveGain >= 0) "+$effectiveGain%" else "$effectiveGain%"
        return "$shortDur · $startLevel%~$effectiveEnd%($gainSign)"
    }

    /**
     * 获取设计图右下角展示的功耗说明标签名称（支持国际化自适应）。
     *
     * @param context 应用程序上下文，用于读取本地化字符串
     * @return 标签文本（如 "平均充电功率" 或 "Avg Charging Power"）
     */
    fun getDisplayPowerLabel(context: Context? = null): String {
        val isZh = context?.resources?.configuration?.locales?.get(0)?.language?.startsWith("zh")
            ?: Locale.getDefault().language.startsWith("zh")
        return context?.getString(R.string.charging_avg_power_label) ?: if (isZh) "平均充电功率" else "Avg Charging Power"
    }

    /**
     * 获取充电采样的真实物理点列表。
     * 若未持久化采样点数据，则返回真实空列表，严禁伪造生成模拟曲线。
     *
     * @return 采样物理点真实集合 [List]
     */
    fun getSamplePoints(): List<ChargingSamplePoint> {
        val result = mutableListOf<ChargingSamplePoint>()
        if (samplePointsJson.isNotEmpty()) {
            try {
                val array = JSONArray(samplePointsJson)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    result.add(
                        ChargingSamplePoint(
                            timestamp = obj.optLong("ts", 0L),
                            powerWatts = obj.optDouble("pw", 0.0).toFloat(),
                            batteryLevel = obj.optInt("lv", 0),
                            temperature = obj.optDouble("tp", 0.0).toFloat(),
                            voltageVolts = obj.optDouble("vt", 0.0).toFloat(),
                            currentMa = obj.optDouble("cm", 0.0).toFloat(),
                            isScreenOn = obj.optBoolean("so", true)
                        )
                    )
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return result
    }

    /**
     * 充电物理连续性与样本完整性审计指标实体。
     *
     * @property integratedMah 经主账本或采样点梯形安时积分核算的净充入电荷量（mAh），无效时为 null
     * @property timeCoverageRatio 有效连续积分时长占总充电时长的比例（0.0 ~ 1.0）
     * @property socCoverageRatio 有效连续积分区段内电池电量（SOC）变化占比（0.0 ~ 1.0）
     * @property maxGapMs 相邻物理采样点之间的最大时间空窗间隔（毫秒）
     * @property hasAuthoritativeLedger 是否持有采样期全分辨率实时累计账本（[chargedMah] 或硬件库仑计差值）
     */
    data class ChargeContinuityStats(
        val integratedMah: Float?,
        val timeCoverageRatio: Double,
        val socCoverageRatio: Double,
        val maxGapMs: Long,
        val hasAuthoritativeLedger: Boolean
    )

    /**
     * 审计并核算本次充电记录的真实物理净充入电荷量与时间/电量连续覆盖率。
     * 优先级遵循物理真实性顺序：
     * 1. 全过程统计时若拥有采样期全分辨率实时累计的 [chargedMah] 或硬件库仑计差分 [chargeCounterDeltaMah]，优先作为电荷主账本；
     * 2. 否则降级为基于采样点序列执行带连续充电物理校验的梯形安时积分（单切片放宽至 30 分钟内的低功率连续慢充，要求电量无回退且电流为正）。
     *
     * @param screenOffOnly 是否仅统计息屏阶段，默认为 false（统计全过程）
     * @return 物理连续性审计与净电荷统计结果 [ChargeContinuityStats]
     */
    fun getChargeContinuityStats(screenOffOnly: Boolean = false): ChargeContinuityStats {
        val points = getSamplePoints().sortedBy { it.timestamp }
        var integratedFromPointsMah = 0.0
        var coveredDurationMs = 0L
        var coveredSocGain = 0.0
        var maxGapMs = 0L

        if (points.size >= 2) {
            for (i in 1 until points.size) {
                val p0 = points[i - 1]
                val p1 = points[i]
                val dt = p1.timestamp - p0.timestamp
                if (dt <= 0L) continue
                if (screenOffOnly && (p0.isScreenOn || p1.isScreenOn)) continue
                if (dt > maxGapMs) maxGapMs = dt

                val isSocMonotonic = p1.batteryLevel <= 0 || p0.batteryLevel <= 0 || p1.batteryLevel >= p0.batteryLevel - 1
                // 低功率慢充期间（如 4-5W），每 1% 广播或低频连续采样间距可长达数分钟；
                // 在未发生电量回退且前后电流均为正向有效读数的前提下，允许最大 30 分钟连续切片积分。
                if (dt in 1L..CONTINUOUS_CHARGE_MAX_GAP_MS &&
                    p0.currentMa > 0f &&
                    p1.currentMa > 0f &&
                    isSocMonotonic
                ) {
                    val avgCurrentMa = (p0.currentMa.toDouble() + p1.currentMa.toDouble()) / 2.0
                    val dtHours = dt.toDouble() / 3_600_000.0
                    integratedFromPointsMah += avgCurrentMa * dtHours
                    coveredDurationMs += dt
                    if (p0.batteryLevel in 0..100 && p1.batteryLevel in 0..100 && p1.batteryLevel > p0.batteryLevel) {
                        coveredSocGain += (p1.batteryLevel - p0.batteryLevel).toDouble()
                    }
                }
            }
        }

        val totalSpanMs = if (screenOffOnly) {
            screenOffDurationMs.coerceAtLeast(coveredDurationMs)
        } else {
            val pointSpan = if (points.size >= 2) (points.last().timestamp - points.first().timestamp).coerceAtLeast(0L) else 0L
            maxOf(durationMs, pointSpan)
        }
        val totalSocSpan = if (screenOffOnly) {
            screenOffLevelGain.coerceAtLeast(0).toDouble()
        } else {
            getEffectiveLevelGain().coerceAtLeast(0).toDouble()
        }

        val ledgerMah: Float? = if (screenOffOnly) {
            screenOffChargedMah.takeIf { it > 0f }
        } else {
            chargedMah.takeIf { it > 0f } ?: chargeCounterDeltaMah.takeIf { it > 0f }
        }
        val hasLedger = ledgerMah != null
        val pointMah = integratedFromPointsMah.takeIf { it > 0.0 }?.toFloat()
        val resolvedMah = ledgerMah ?: pointMah

        val pointTimeRatio = if (totalSpanMs > 0L && points.size >= 2) {
            (coveredDurationMs.toDouble() / totalSpanMs.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val pointSocRatio = if (totalSocSpan > 0.0 && points.size >= 2) {
            (coveredSocGain / totalSocSpan).coerceIn(0.0, 1.0)
        } else {
            pointTimeRatio
        }

        val effectiveTimeRatio = if (hasLedger) {
            // 具备全分辨率实时积分账本：若点集跨度完整则直接以连续跨度与账本交叉核验；若无点集缺口即视为完整覆盖
            if (points.size >= 2) maxOf(pointTimeRatio, 0.95) else 1.0
        } else {
            pointTimeRatio
        }
        val effectiveSocRatio = if (hasLedger) {
            if (points.size >= 2) maxOf(pointSocRatio, 0.95) else 1.0
        } else {
            pointSocRatio
        }

        return ChargeContinuityStats(
            integratedMah = resolvedMah,
            timeCoverageRatio = effectiveTimeRatio,
            socCoverageRatio = effectiveSocRatio,
            maxGapMs = maxGapMs,
            hasAuthoritativeLedger = hasLedger
        )
    }

    /**
     * 计算流入电芯的真实物理净电荷量（单位：mAh）。
     * 优先使用全分辨率实时积分主账本（[chargedMah] / [screenOffChargedMah]）与硬件库仑计差分；
     * 若历史记录未携带主账本字段，则基于采样物理点执行连续性检验与梯形安时数值积分。
     * 若均缺失且样本不足 2 个，如实返回 null，绝不捏造或伪造数据。
     *
     * @param screenOffOnly 是否仅统计息屏充电期间的净电荷量，默认为 false（统计全过程）
     * @return 真实物理净充入电荷量（单位：mAh），数据缺失或不足时返回 null
     */
    fun getNetChargeMah(screenOffOnly: Boolean = false): Float? {
        return getChargeContinuityStats(screenOffOnly).integratedMah
    }

    /**
     * 基于本次充电会话的真实净充入电荷量与校准后电量变化比例，推算单次满电电量（FCC，单位：mAh）。
     * 严格沿用容量自学习物理门限（变化跨度 ≥ 10%、无主账本时连续覆盖率 ≥ 60%、结果处于 500~25000 mAh 合理区间）；
     * 不满足条件或数据缺失时如实返回 null，绝不捏造或使用兜底假数据。
     *
     * @return 本次充电会话推算的满电电量（单位：mAh），条件不足或数据缺失时返回 null
     */
    fun getEstimatedFullChargeMah(): Float? {
        val stats = getChargeContinuityStats(screenOffOnly = false)
        val netMah = stats.integratedMah ?: return null
        if (!netMah.isFinite() || netMah <= 0f) return null
        if (!stats.hasAuthoritativeLedger && minOf(stats.timeCoverageRatio, stats.socCoverageRatio) < MIN_COVERAGE_RATIO_FOR_FCC) {
            return null
        }
        val effectiveGain = getEffectiveLevelGain()
        if (effectiveGain < MIN_SOC_SPAN_FOR_FCC) return null
        val estimatedMah = netMah.toDouble() / (effectiveGain / 100.0)
        if (!estimatedMah.isFinite() || estimatedMah !in MIN_PLAUSIBLE_FCC_MAH..MAX_PLAUSIBLE_FCC_MAH) {
            return null
        }
        return estimatedMah.toFloat()
    }

    /**
     * 获取符合当前系统或界面语言环境的充电连接类型本地化显示文本。
     *
     * @param context Android 应用程序上下文
     * @return 本地化后的充电类型展示文本（如 "AC Fast Charge"、"交流快充"）
     */
    fun getLocalizedChargeType(context: Context): String {
        return getLocalizedChargeType(context, chargeType)
    }

    companion object {
        /** 连续慢充状态下允许跨过低频广播间隔进行梯形安时积分的最大连续切片时长（30 分钟） */
        private const val CONTINUOUS_CHARGE_MAX_GAP_MS = 1_800_000L

        /** 序列化持久化的充电采样点上限（兼顾长时低功率慢充时序密度与数据库体积） */
        private const val DEFAULT_PERSISTED_POINTS_LIMIT = 360

        /** 推算满电电量所需的最小充电电量变化跨度（百分比，与容量自学习门限一致） */
        private const val MIN_SOC_SPAN_FOR_FCC = 10

        /** 无实时主账本时，推算满电电量所需的最小时间/SOC 连续采样覆盖率 */
        private const val MIN_COVERAGE_RATIO_FOR_FCC = 0.60

        /** 推算满电电量的最小物理合理下限（mAh） */
        private const val MIN_PLAUSIBLE_FCC_MAH = 500.0

        /** 推算满电电量的最大物理合理上限（mAh） */
        private const val MAX_PLAUSIBLE_FCC_MAH = 25000.0

        /**
         * 按时间跨度分层防断层抽稀算法：
         * 与传统“按数组下标等步长抽点”不同，本算法按真实时间戳维度分配采样配额，并强制锚定屏幕状态切换与稀疏间隔节点，
         * 确保短暂亮屏爆发的高频秒级点不会挤占数小时息屏慢充的抽样名额，从而杜绝慢充息屏区段被抽成数十分钟断层。
         *
         * @param points 原始采样物理点列表
         * @param maxPoints 目标保留最大点数（不少于 2）
         * @param preferredMaxGapMs 期望最大采样时间间隔（毫秒），默认值 90 秒
         * @return 保持原始时间顺序且不丢失稀疏关键锚点的抽稀结果列表
         */
        @JvmStatic
        fun downsamplePreservingGaps(
            points: List<ChargingSamplePoint>,
            maxPoints: Int = DEFAULT_PERSISTED_POINTS_LIMIT,
            preferredMaxGapMs: Long = 90_000L
        ): List<ChargingSamplePoint> {
            if (points.size <= maxPoints || maxPoints < 2) return points
            val n = points.size
            val startTs = points.first().timestamp
            val endTs = points.last().timestamp
            val totalSpanMs = (endTs - startTs).coerceAtLeast(0L)
            if (totalSpanMs <= 0L) {
                val sampled = ArrayList<ChargingSamplePoint>(maxPoints)
                val step = (n - 1).toFloat() / (maxPoints - 1).toFloat()
                for (i in 0 until maxPoints) {
                    sampled.add(points[(i * step).toInt().coerceIn(0, n - 1)])
                }
                return sampled
            }

            // 自适应步长门槛：确保在整段充电周期内稀疏区段尽量留足代表性节点
            val minTimeSlotMs = totalSpanMs / (maxPoints - 1).coerceAtLeast(1)
            val anchorGapMs = maxOf(preferredMaxGapMs.coerceAtLeast(minTimeSlotMs), minTimeSlotMs)

            val selected = BooleanArray(n)
            selected[0] = true
            selected[n - 1] = true
            var selectedCount = 2
            var lastAnchorTs = startTs

            // 第一阶段：固定所有稀疏间隔锚点与亮灭屏切换点
            for (i in 1 until n - 1) {
                val curr = points[i]
                val prev = points[i - 1]
                val next = points[i + 1]
                val gapToCurr = curr.timestamp - lastAnchorTs
                val gapSkippingCurr = next.timestamp - lastAnchorTs
                val screenChanged = curr.isScreenOn != prev.isScreenOn
                if (gapToCurr >= anchorGapMs || gapSkippingCurr > anchorGapMs || screenChanged) {
                    if (!selected[i]) {
                        selected[i] = true
                        selectedCount++
                    }
                    lastAnchorTs = curr.timestamp
                }
            }

            // 第二阶段：若锚点尚未用完名额，按等时间分桶补齐高频区细粒度走势
            if (selectedCount < maxPoints) {
                var searchIdx = 1
                val slotsNeeded = maxPoints
                for (slot in 1 until slotsNeeded - 1) {
                    if (selectedCount >= maxPoints) break
                    val targetTs = startTs + (totalSpanMs * slot.toLong()) / (slotsNeeded - 1).toLong()
                    while (searchIdx < n - 2 && points[searchIdx + 1].timestamp <= targetTs) {
                        searchIdx++
                    }
                    val pickIdx = if (searchIdx + 1 < n - 1 &&
                        kotlin.math.abs(points[searchIdx + 1].timestamp - targetTs) < kotlin.math.abs(points[searchIdx].timestamp - targetTs)
                    ) {
                        searchIdx + 1
                    } else {
                        searchIdx
                    }
                    if (!selected[pickIdx]) {
                        selected[pickIdx] = true
                        selectedCount++
                    }
                }
            }

            val candidates = ArrayList<ChargingSamplePoint>(selectedCount)
            for (i in 0 until n) {
                if (selected[i]) candidates.add(points[i])
            }
            if (candidates.size <= maxPoints) {
                return candidates
            }

            // 若极端高频切换导致锚点数仍超出预算，按最大时间间距均匀裁剪至上限，保留首尾
            val finalSampled = ArrayList<ChargingSamplePoint>(maxPoints)
            val step = (candidates.size - 1).toFloat() / (maxPoints - 1).toFloat()
            for (i in 0 until maxPoints) {
                finalSampled.add(candidates[(i * step).toInt().coerceIn(0, candidates.size - 1)])
            }
            return finalSampled
        }

        /**
         * 将原始充电连接类型描述转化为符合当前语言环境的本地化显示文本。
         *
         * @param context Android 上下文环境
         * @param rawChargeType 底层记录的原始充电类型字符串（如 "交流快充"、"USB充电" 等）
         * @return 本地化后的友好显示文本（如 "AC Fast Charge"、"USB Charging"）
         */
        fun getLocalizedChargeType(context: Context, rawChargeType: String): String {
            val trimmed = rawChargeType.trim()
            return when {
                trimmed.contains("交流") || trimmed.contains("AC", ignoreCase = true) -> context.getString(R.string.charge_type_ac_fast)
                trimmed.contains("USB", ignoreCase = true) -> context.getString(R.string.charge_type_usb)
                trimmed.contains("无线") || trimmed.contains("Wireless", ignoreCase = true) -> context.getString(R.string.charge_type_wireless)
                trimmed.contains("外部") || trimmed.contains("External", ignoreCase = true) -> context.getString(R.string.charge_type_external)
                trimmed.contains("未充电") || trimmed.contains("Discharging", ignoreCase = true) -> context.getString(R.string.charge_type_none)
                trimmed.isEmpty() -> context.getString(R.string.charge_type_external)
                else -> rawChargeType
            }
        }
        private val DATE_FORMAT_FULL = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.getDefault())
        }
        private val DATE_FORMAT_TIME_ONLY = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        }
        private val DATE_FORMAT_DAY_ONLY = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault())
        }
        private val DATE_FORMAT_YEAR_ONLY = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyy", java.util.Locale.getDefault())
        }
        private val DATE_FORMAT_MONTH_DAY = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.getDefault())
        }

        /**
         * 将内存中的充电采样物理点列表序列化压缩为 JSON 字符串以持久化存储。
         * 若采样点数量较多，将采用按时间分层保间距抽稀（最多保留 360 个代表性节点），兼顾息屏慢充连续性与存储体积。
         *
         * @param points 待序列化的采样点原始集合
         * @return 序列化生成的 JSON Array 字符串
         */
        fun pointsToJson(points: List<ChargingSamplePoint>): String {
            if (points.isEmpty()) return ""
            return try {
                val array = JSONArray()
                val targetPoints = downsamplePreservingGaps(points, maxPoints = DEFAULT_PERSISTED_POINTS_LIMIT)

                for (p in targetPoints) {
                    val obj = JSONObject().apply {
                        put("ts", p.timestamp)
                        put("pw", p.powerWatts.toDouble())
                        put("lv", p.batteryLevel)
                        put("tp", p.temperature.toDouble())
                        put("vt", p.voltageVolts.toDouble())
                        put("cm", p.currentMa.toDouble())
                        put("so", p.isScreenOn)
                    }
                    array.put(obj)
                }
                array.toString()
            } catch (e: Exception) {
                e.printStackTrace()
                ""
            }
        }
    }
}

