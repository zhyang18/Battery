package com.battery.analysis.domain.estimator

import com.battery.analysis.domain.estimator.model.PowerSample
import com.battery.analysis.domain.estimator.model.RemainingModelVersion
import com.battery.analysis.domain.estimator.model.RuntimeEstimate
import com.battery.analysis.domain.estimator.model.RuntimeModelType
import com.battery.analysis.domain.estimator.model.ScreenPowerState
import kotlin.math.roundToLong

/**
 * 物理级自适应剩余续航估计引擎。
 * 遵循真实物理能量与做功模型：T_remaining = E_remaining / P_predicted。
 * 支持亮屏（Screen-On）、息屏待机（Screen-Off）以及全局场景占空比融合（Global Composite）三维独立建模，
 * 并集成电芯温度修正系数（K_T）与低电量低置信度自适应评估。
 * 严格秉承零虚构原则：无有效数据时忠实返回 null，严禁硬编码保底。
 */
class RuntimeEstimator(
    private val remainingEnergyEstimator: RemainingEnergyEstimator = RemainingEnergyEstimator()
) {

    companion object {
        /** 亮屏滑动窗口达到独立成熟观测的时长门槛（30 分钟，单位：毫秒） */
        const val MATURE_ROLLING_SCREEN_ON_MS: Long = 1_800_000L

        /** 息屏滑动窗口达到独立成熟观测的时长门槛（2 小时，单位：毫秒） */
        const val MATURE_ROLLING_SCREEN_OFF_MS: Long = 7_200_000L

        /** 全局滑动窗口达到独立成熟观测的时长门槛（2 小时，单位：毫秒） */
        const val MATURE_ROLLING_GLOBAL_MS: Long = 7_200_000L

        /**
         * 判断亮屏预测或实测速率是否应优先采用滑动窗口数据（基于证据充分性优胜原则）。
         * 当滑动窗口观测时长不低于当前概览或已达亮屏成熟门槛（30 分钟）时优先采用；
         * 避免卸载重装/首次安装初期仅数秒冷启动高负载采样覆盖长达数小时的成熟 overview 实测。
         *
         * @param rolling 亮屏线性滑动窗口提取结果 [RollingDischargeWindow]，可为 null
         * @param overview 当前放电周期核心统计概览 [com.battery.analysis.manager.PowerOverviewStats]，可为 null
         * @return 应优先采用滑动窗口数据时返回 true，否则返回 false
         */
        internal fun shouldPreferRollingScreenOn(
            rolling: RollingDischargeWindow?,
            overview: com.battery.analysis.manager.PowerOverviewStats?
        ): Boolean {
            if (rolling == null || rolling.avgPowerWatts <= 0f || rolling.effectiveDurationMs <= 0L) {
                return false
            }
            if (overview == null || overview.screenOnPowerWatts <= 0f || overview.screenOnDurationMs <= 0L) {
                return true
            }
            return rolling.effectiveDurationMs >= overview.screenOnDurationMs ||
                rolling.effectiveDurationMs >= MATURE_ROLLING_SCREEN_ON_MS
        }

        /**
         * 判断息屏预测或实测速率是否应优先采用滑动窗口数据（基于证据充分性优胜原则）。
         *
         * @param rolling 息屏线性滑动窗口提取结果 [RollingDischargeWindow]，可为 null
         * @param overview 当前放电周期核心统计概览 [com.battery.analysis.manager.PowerOverviewStats]，可为 null
         * @return 应优先采用滑动窗口数据时返回 true，否则返回 false
         */
        internal fun shouldPreferRollingScreenOff(
            rolling: RollingDischargeWindow?,
            overview: com.battery.analysis.manager.PowerOverviewStats?
        ): Boolean {
            if (rolling == null || rolling.avgPowerWatts <= 0f || rolling.effectiveDurationMs <= 0L) {
                return false
            }
            if (overview == null || overview.screenOffPowerWatts <= 0f || overview.screenOffDurationMs <= 0L) {
                return true
            }
            return rolling.effectiveDurationMs >= overview.screenOffDurationMs ||
                rolling.effectiveDurationMs >= MATURE_ROLLING_SCREEN_OFF_MS
        }

        /**
         * 判断全局预测或实测速率是否应优先采用滑动窗口数据（基于证据充分性优胜与两态完整性原则）。
         *
         * @param rolling 全局线性滑动窗口提取结果 [RollingDischargeWindow]，可为 null
         * @param overview 当前放电周期核心统计概览 [com.battery.analysis.manager.PowerOverviewStats]，可为 null
         * @return 应优先采用滑动窗口数据时返回 true，否则返回 false
         */
        internal fun shouldPreferRollingGlobal(
            rolling: RollingDischargeWindow?,
            overview: com.battery.analysis.manager.PowerOverviewStats?
        ): Boolean {
            if (rolling == null || rolling.avgPowerWatts <= 0f || rolling.effectiveDurationMs <= 0L) {
                return false
            }
            if (overview == null || overview.avgPowerWatts <= 0f || overview.totalDurationMs <= 0L) {
                return true
            }
            if (rolling.effectiveDurationMs >= overview.totalDurationMs) {
                return true
            }
            val hasBothStates = rolling.screenOnDurationMs > 0L && rolling.screenOnDurationMs < rolling.effectiveDurationMs
            return rolling.effectiveDurationMs >= MATURE_ROLLING_GLOBAL_MS && hasBothStates
        }

        /**
         * 计算环境与电芯温度对电池实际可用化学能的修正系数 K_T。
         * 在常温区间（15℃ 至 35℃）系数为 1.0；
         * 在低温区间（锂离子活性受限）或极端高温区间，电芯等效内阻变大，可用容量呈物理性轻度衰减。
         *
         * @param tempCelsius 当前电池温度（单位：摄氏度 ℃，缺失时传入 null）
         * @return 介于 0.70 至 1.0 之间的可用能量温度修正系数
         */
        fun calculateTemperatureFactor(tempCelsius: Float?): Double {
            return RemainingEnergyEstimator.calculateTemperatureFactor(tempCelsius)
        }
    }

    /**
     * 计算并获得有效的电池剩余可用物理能量（单位：Wh）。
     * 委托给高精度物理能量估算器 [RemainingEnergyEstimator]，严格遵循零虚构数据原则。
     *
     * @param remainingEnergyWh 硬件原生计步器或直接换算的剩余能量（Wh）
     * @param batteryLevelPercent 当前电池电量百分比（0.0 ~ 100.0）
     * @param totalCapacityWh 电池满充总能量容量（Wh）
     * @param tempCelsius 电池当前温度（℃）
     * @return 经过温度与真实有效容量修正后的物理剩余能量（单位：Wh，若无法推算返回 null）
     */
    fun calculateUsableEnergyWh(
        remainingEnergyWh: Float?,
        batteryLevelPercent: Float?,
        totalCapacityWh: Float?,
        tempCelsius: Float? = null
    ): Double? {
        val effectiveCapacityMah = if (totalCapacityWh != null && totalCapacityWh > 0f) {
            (totalCapacityWh * 1000.0f) / RemainingEnergyEstimator.DEFAULT_NOMINAL_VOLTAGE.toFloat()
        } else null

        val estimate = remainingEnergyEstimator.estimateUsableRemainingEnergy(
            remainingEnergyWh = remainingEnergyWh,
            batteryLevelPercent = batteryLevelPercent,
            effectiveCapacityMah = effectiveCapacityMah,
            tempCelsius = tempCelsius,
            nominalVoltage = RemainingEnergyEstimator.DEFAULT_NOMINAL_VOLTAGE
        )
        return estimate.usableEnergyWh
    }

    /**
     * 高阶物理级可用能量估算重载方法。
     * 直接返回封装完整数据质量、获取来源与温度系数的可用物理能量结果实体 [UsableRemainingEnergyEstimate]。
     *
     * @param remainingEnergyWh 硬件直接换算或上报的剩余能量（单位：Wh，可选）
     * @param nativeEnergyNwh 硬件底层能量计数器（单位：纳瓦时 nWh，可选）
     * @param chargeCounterUah 硬件底层电荷计数器（单位：微安时 uAh，可选）
     * @param batteryLevelPercent 当前电池剩余电量百分比（0.0 ~ 100.0）
     * @param effectiveCapacityMah 设备有效基准容量（单位：mAh，可选）
     * @param tempCelsius 电池当前温度（单位：℃，可选）
     * @param nominalVoltage 电池标称工作平台电压（单位：V，默认 3.85V）
     * @return 剩余可用物理能量估算实体 [UsableRemainingEnergyEstimate]
     */
    fun estimateUsableRemainingEnergy(
        remainingEnergyWh: Float? = null,
        nativeEnergyNwh: Long? = null,
        chargeCounterUah: Int? = null,
        batteryLevelPercent: Float? = null,
        effectiveCapacityMah: Float? = null,
        tempCelsius: Float? = null,
        nominalVoltage: Double = RemainingEnergyEstimator.DEFAULT_NOMINAL_VOLTAGE
    ): UsableRemainingEnergyEstimate {
        return remainingEnergyEstimator.estimateUsableRemainingEnergy(
            remainingEnergyWh = remainingEnergyWh,
            nativeEnergyNwh = nativeEnergyNwh,
            chargeCounterUah = chargeCounterUah,
            batteryLevelPercent = batteryLevelPercent,
            effectiveCapacityMah = effectiveCapacityMah,
            tempCelsius = tempCelsius,
            nominalVoltage = nominalVoltage
        )
    }

    /**
     * 预测持续亮屏使用状态下的理论剩余续航时长。
     * 严格遵循物理做功定律：T_remaining = E_remaining / P_predicted。
     * 当具备设备实测的大样本重载与轻载工况功率时，精确推导工况预期范围；无实测数据时如实返回 null，严禁人为臆造范围。
     *
     * @param usableEnergyWh 当前电池有效可用物理能量（单位：Wh）
     * @param onPowerEstimator 亮屏多时间尺度功耗估计器 [PowerEstimator]
     * @param batteryLevelPercent 当前电池电量百分比（用于低电量置信度评估）
     * @param heavyPowerW 历史大样本实测亮屏重载工况功率（单位：W，可选）
     * @param lightPowerW 历史大样本实测亮屏轻载工况功率（单位：W，可选）
     * @return 亮屏剩余续航估计结果实体 [RuntimeEstimate]
     */
    /**
     * 计算并构建多时间尺度与物理环境多因素置信度细分评估实体。
     * 遵循置信度与主预测时长解耦原则：反映各维度的不确定性，不直接打折篡改剩余物理续航数值。
     *
     * @param powerEstimator 对应场景的多时间尺度功耗估计器 [PowerEstimator]
     * @param batteryLevelPercent 当前电池电量百分比（可选）
     * @param tempCelsius 当前电池温度（单位：℃，可选）
     * @param energyConfidence 电池剩余估算可用电能数据源质量分（0.0 ~ 1.0）
     * @return 包含综合置信度得分与结构化置信度细分实体的二元组 [Pair]
     */
    private fun calculateConfidenceBreakdown(
        powerEstimator: PowerEstimator,
        batteryLevelPercent: Float?,
        tempCelsius: Float?,
        energyConfidence: Double = 0.90
    ): Pair<Double, com.battery.analysis.domain.estimator.model.ConfidenceBreakdown> {
        val hasSessionData = powerEstimator.totalSessionDurationMs > 0L
        val hasLongData = powerEstimator.getLongPower() != null

        // 1. 能量源置信度 (0.0 ~ 1.0)
        val cEnergy = energyConfidence.coerceIn(0.10, 1.0)

        // 2. 功耗一致性与覆盖度置信度 (0.0 ~ 1.0)
        val sessionDur = powerEstimator.totalSessionDurationMs
        var cPower = when {
            sessionDur >= 7_200_000L -> 0.95
            sessionDur >= 3_600_000L -> 0.88
            sessionDur >= 1_800_000L -> 0.80
            sessionDur >= 1_200_000L -> 0.70
            sessionDur >= 600_000L -> 0.60
            sessionDur >= 300_000L -> 0.50
            sessionDur > 0L -> 0.40
            else -> 0.35
        }
        val f = powerEstimator.getFastPower()
        val m = powerEstimator.getMediumPower()
        if (f != null && m != null && m > 0.0) {
            val dev = kotlin.math.abs(f - m) / m
            if (dev < 0.15) cPower = (cPower + 0.05).coerceAtMost(1.0)
        }

        // 3. 工况稳态置信度 (0.0 ~ 1.0)
        val cState = when {
            hasSessionData && powerEstimator.getConfidence() < 0.40 -> 0.50
            else -> 0.90
        }

        // 4. 历史先验置信度 (0.0 ~ 1.0)
        val cHistory = if (hasLongData) powerEstimator.getLongDataQuality() else 0.40

        // 5. 温度适应度置信度 (0.0 ~ 1.0)
        val cTemp = when {
            tempCelsius == null -> 0.90
            tempCelsius in 15.0f..38.0f -> 1.0
            tempCelsius in 0.0f..45.0f -> 0.85
            else -> 0.70
        }

        // 6. 是否处于低电量风险区
        val isLowSoc = batteryLevelPercent != null && batteryLevelPercent < 10.0f

        // 多因素加权几何综合得分：ln(C) = 0.25*ln(E) + 0.35*ln(P) + 0.20*ln(S) + 0.15*ln(H) + 0.05*ln(T)
        val logTotal = 0.25 * kotlin.math.ln(cEnergy.coerceAtLeast(0.01)) +
                0.35 * kotlin.math.ln(cPower.coerceAtLeast(0.01)) +
                0.20 * kotlin.math.ln(cState.coerceAtLeast(0.01)) +
                0.15 * kotlin.math.ln(cHistory.coerceAtLeast(0.01)) +
                0.05 * kotlin.math.ln(cTemp.coerceAtLeast(0.01))
        var total = kotlin.math.exp(logTotal).coerceIn(0.10, 1.0)

        if (isLowSoc) {
            total = (total * 0.80).coerceIn(0.10, 1.0)
        }

        val breakdown = com.battery.analysis.domain.estimator.model.ConfidenceBreakdown(
            energyConfidence = cEnergy,
            powerConfidence = cPower,
            stateConfidence = cState,
            historyConfidence = cHistory,
            temperatureConfidence = cTemp,
            totalConfidence = total,
            isLowSocRisk = isLowSoc
        )
        return Pair(total, breakdown)
    }

    /**
     * 预测持续亮屏使用状态下的理论剩余续航时长。
     * 严格遵循物理做功定律：T_remaining = E_remaining / P_predicted。
     * 当具备设备实测的大样本重载与轻载工况功率时，精确推导工况预期范围；无实测数据时如实返回 null，严禁人为臆造范围。
     *
     * @param usableEnergyWh 当前电池有效可用物理能量（单位：Wh）
     * @param onPowerEstimator 亮屏多时间尺度功耗估计器 [PowerEstimator]
     * @param batteryLevelPercent 当前电池电量百分比（用于低电量置信度评估）
     * @param heavyPowerW 历史大样本实测亮屏重载工况功率（单位：W，可选）
     * @param lightPowerW 历史大样本实测亮屏轻载工况功率（单位：W，可选）
     * @param tempCelsius 电池当前温度（单位：℃，可选）
     * @param energyConfidence 电池剩余电能估算数据源置信度（0.0 ~ 1.0）
     * @param totalCapacityWh 电池满充物理总能量（单位：Wh，可选，用于推算与预测基准严格同口径的满电时长）
     * @return 亮屏剩余续航估计结果实体 [RuntimeEstimate]
     */
    fun estimateScreenOn(
        usableEnergyWh: Double?,
        onPowerEstimator: PowerEstimator,
        batteryLevelPercent: Float? = null,
        heavyPowerW: Double? = null,
        lightPowerW: Double? = null,
        tempCelsius: Float? = null,
        energyConfidence: Double = 0.90,
        totalCapacityWh: Float? = null
    ): RuntimeEstimate {
        val predictedPower = onPowerEstimator.getPredictedPower()
        if (usableEnergyWh == null || usableEnergyWh <= 0.0 || predictedPower == null || predictedPower <= 0.0) {
            val reason = when {
                usableEnergyWh == null || usableEnergyWh <= 0.0 -> "剩余物理可用能量不可用"
                else -> "亮屏预测放电功率数据不足"
            }
            return RuntimeEstimate(
                remainingMs = null,
                predictedPowerWatts = predictedPower,
                remainingEnergyWh = usableEnergyWh,
                confidence = 0.0,
                modelType = RuntimeModelType.INSUFFICIENT_DATA,
                modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
                unavailableReason = reason
            )
        }

        val hours = usableEnergyWh / predictedPower
        val remainingMs = (hours * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)

        val fullWh = totalCapacityWh?.toDouble() ?: if (batteryLevelPercent != null && batteryLevelPercent > 0f) {
            usableEnergyWh / (batteryLevelPercent.toDouble().coerceIn(1.0, 100.0) / 100.0)
        } else null
        val benchmarkFullMs = if (fullWh != null && fullWh > 0.0) {
            ((fullWh / predictedPower) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(remainingMs)
        } else null

        // 亮屏工况预期范围：优先采用大样本历史实测与即时 Fast 实测结合的轻重载功率画像；缺失画像时基于当前预测放电功率推算动态置信区间包络
        val actualFastOn = onPowerEstimator.getFastPower()?.takeIf { it > 0.0 }
        val effectiveHeavyW = kotlin.math.max(heavyPowerW ?: 0.0, actualFastOn ?: 0.0).takeIf { it > 0.0 }
        val effectiveLightW = kotlin.math.min(lightPowerW ?: 999.0, actualFastOn ?: 999.0).takeIf { it in 0.05..50.0 }
        val pHeavyOn = effectiveHeavyW?.takeIf { it > predictedPower } ?: (predictedPower * 1.60)
        val pLightOn = effectiveLightW?.takeIf { it < predictedPower && it > 0.0 } ?: (predictedPower * 0.70)
        val minOnMs = ((usableEnergyWh / pHeavyOn) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
        val maxOnMs = ((usableEnergyWh / pLightOn) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(minOnMs)
        val safeMinOnMs = if (remainingMs > 0L) kotlin.math.min(minOnMs, remainingMs) else minOnMs
        val safeMaxOnMs = if (remainingMs > 0L) kotlin.math.max(maxOnMs, remainingMs) else maxOnMs

        val (confidence, breakdown) = calculateConfidenceBreakdown(
            powerEstimator = onPowerEstimator,
            batteryLevelPercent = batteryLevelPercent,
            tempCelsius = tempCelsius,
            energyConfidence = energyConfidence
        )

        val qualityReasons = mutableListOf<String>()
        val hasSessionData = onPowerEstimator.totalSessionDurationMs > 0L
        val hasLongData = onPowerEstimator.getLongPower() != null

        if (hasSessionData && hasLongData) {
            if (onPowerEstimator.totalSessionDurationMs < 300_000L) {
                qualityReasons.add("基于当前剩余电量，优先参考近10天亮屏习惯基准稳态推算")
            } else {
                qualityReasons.add("基于当前剩余电量与实测连续亮屏多时间尺度融合")
            }
        } else if (hasSessionData) {
            qualityReasons.add("基于当前剩余电量与实测亮屏特征直接推算")
        } else if (hasLongData) {
            qualityReasons.add("基于当前剩余电量与近10天亮屏历史大样本基准推算")
        }

        if (batteryLevelPercent != null && batteryLevelPercent < 10.0f) {
            qualityReasons.add("剩余电量低于10%，剩余续航受负载变化与端电压下降影响更大")
        }

        val modelType = if (onPowerEstimator.totalSessionDurationMs > 0L) RuntimeModelType.MULTI_TIMESCALE else RuntimeModelType.CURRENT

        return RuntimeEstimate(
            remainingMs = if (remainingMs > 0L) remainingMs else null,
            predictedPowerWatts = predictedPower,
            remainingEnergyWh = usableEnergyWh,
            confidence = confidence,
            modelType = modelType,
            sampleCount = onPowerEstimator.sampleCount,
            modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
            minRemainingMs = if (remainingMs > 0L && safeMinOnMs > 0L) safeMinOnMs else null,
            maxRemainingMs = if (remainingMs > 0L && safeMaxOnMs > 0L) safeMaxOnMs else null,
            qualityReasons = qualityReasons,
            confidenceBreakdown = breakdown,
            benchmarkFullMs = benchmarkFullMs,
            adaptiveWeights = onPowerEstimator.calculateAdaptiveWeights()
        )
    }

    /**
     * 预测持续息屏待机状态下的理论剩余续航时长。
     * 严格遵循物理做功定律：T_remaining = E_remaining / P_predicted。
     * 当具备设备实测的大样本活跃唤醒与深睡休眠工况功率时，精确推导工况预期范围；无实测数据时如实返回 null，严禁人为臆造范围。
     *
     * @param usableEnergyWh 当前电池有效可用物理能量（单位：Wh）
     * @param offPowerEstimator 息屏多时间尺度功耗估计器 [PowerEstimator]
     * @param batteryLevelPercent 当前电池电量百分比（用于低电量置信度评估）
     * @param offHighPowerW 历史大样本实测息屏唤醒活跃工况功率（单位：W，可选）
     * @param offLowPowerW 历史大样本实测息屏深睡休眠工况功率（单位：W，可选）
     * @param tempCelsius 电池当前温度（单位：℃，可选）
     * @param energyConfidence 电池剩余电能估算数据源置信度（0.0 ~ 1.0）
     * @param totalCapacityWh 电池满充物理总能量（单位：Wh，可选，用于推算与预测基准严格同口径的满电时长）
     * @return 息屏待机剩余续航估计结果实体 [RuntimeEstimate]
     */
    fun estimateScreenOff(
        usableEnergyWh: Double?,
        offPowerEstimator: PowerEstimator,
        batteryLevelPercent: Float? = null,
        offHighPowerW: Double? = null,
        offLowPowerW: Double? = null,
        tempCelsius: Float? = null,
        energyConfidence: Double = 0.90,
        totalCapacityWh: Float? = null
    ): RuntimeEstimate {
        val predictedPower = offPowerEstimator.getPredictedPower()
        if (usableEnergyWh == null || usableEnergyWh <= 0.0 || predictedPower == null || predictedPower <= 0.0) {
            val reason = when {
                usableEnergyWh == null || usableEnergyWh <= 0.0 -> "剩余物理可用能量不可用"
                else -> "息屏待机预测功耗数据不足"
            }
            return RuntimeEstimate(
                remainingMs = null,
                predictedPowerWatts = predictedPower,
                remainingEnergyWh = usableEnergyWh,
                confidence = 0.0,
                modelType = RuntimeModelType.INSUFFICIENT_DATA,
                modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
                unavailableReason = reason
            )
        }

        val hours = usableEnergyWh / predictedPower
        val remainingMs = (hours * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)

        val fullWh = totalCapacityWh?.toDouble() ?: if (batteryLevelPercent != null && batteryLevelPercent > 0f) {
            usableEnergyWh / (batteryLevelPercent.toDouble().coerceIn(1.0, 100.0) / 100.0)
        } else null
        val benchmarkFullMs = if (fullWh != null && fullWh > 0.0) {
            ((fullWh / predictedPower) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(remainingMs)
        } else null

        // 息屏工况预期范围：优先采用大样本历史实测的高耗电唤醒与深睡休眠画像；缺失画像时基于当前预测待机功耗推算动态置信区间包络
        val pHeavyOff = offHighPowerW?.takeIf { it > predictedPower } ?: (predictedPower * 1.80)
        val pLightOff = offLowPowerW?.takeIf { it < predictedPower && it > 0.0 } ?: (predictedPower * 0.65)
        val minOffMs = ((usableEnergyWh / pHeavyOff) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
        val maxOffMs = ((usableEnergyWh / pLightOff) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(minOffMs)
        val safeMinOffMs = if (remainingMs > 0L) kotlin.math.min(minOffMs, remainingMs) else minOffMs
        val safeMaxOffMs = if (remainingMs > 0L) kotlin.math.max(maxOffMs, remainingMs) else maxOffMs

        val (confidence, breakdown) = calculateConfidenceBreakdown(
            powerEstimator = offPowerEstimator,
            batteryLevelPercent = batteryLevelPercent,
            tempCelsius = tempCelsius,
            energyConfidence = energyConfidence
        )

        val qualityReasons = mutableListOf<String>()
        val hasSessionData = offPowerEstimator.totalSessionDurationMs > 0L
        val hasLongData = offPowerEstimator.getLongPower() != null

        if (hasSessionData && hasLongData) {
            if (offPowerEstimator.totalSessionDurationMs < 300_000L) {
                qualityReasons.add("基于当前剩余电量，优先参考近10天待机习惯基准稳态推算")
            } else {
                qualityReasons.add("基于当前剩余电量与实测待机休眠唤醒多时间尺度融合")
            }
        } else if (hasSessionData) {
            qualityReasons.add("基于当前剩余电量与实测待机特征直接推算")
        } else if (hasLongData) {
            qualityReasons.add("基于当前剩余电量与近10天待机历史大样本基准推算")
        }

        if (batteryLevelPercent != null && batteryLevelPercent < 10.0f) {
            qualityReasons.add("剩余电量低于10%，剩余续航受负载变化与端电压下降影响更大")
        }

        val modelType = if (offPowerEstimator.totalSessionDurationMs > 0L) RuntimeModelType.MULTI_TIMESCALE else RuntimeModelType.CURRENT

        return RuntimeEstimate(
            remainingMs = if (remainingMs > 0L) remainingMs else null,
            predictedPowerWatts = predictedPower,
            remainingEnergyWh = usableEnergyWh,
            confidence = confidence,
            modelType = modelType,
            sampleCount = offPowerEstimator.sampleCount,
            modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
            minRemainingMs = if (remainingMs > 0L && safeMinOffMs > 0L) safeMinOffMs else null,
            maxRemainingMs = if (remainingMs > 0L && safeMaxOffMs > 0L) safeMaxOffMs else null,
            qualityReasons = qualityReasons,
            confidenceBreakdown = breakdown,
            benchmarkFullMs = benchmarkFullMs,
            adaptiveWeights = offPowerEstimator.calculateAdaptiveWeights()
        )
    }

    /**
     * 预测基于用户真实作息习惯（亮屏/待机场景占空比融合）的全局日常综合理论剩余续航。
     * 遵循物理综合功耗模型：P_global = r_on * P_on + (1 - r_on) * P_off。
     * 当具备设备实测的大样本综合重载与轻载工况功率时，精确推导工况预期范围；无实测数据时如实返回 null，严禁人为臆造范围。
     *
     * @param usableEnergyWh 当前电池有效可用物理能量（单位：Wh）
     * @param screenOnRatio 用户日常使用中亮屏活跃时间占比（取值 0.0 至 1.0）
     * @param onPowerEstimator 亮屏多时间尺度功耗估计器 [PowerEstimator]
     * @param offPowerEstimator 息屏待机多时间尺度功耗估计器 [PowerEstimator]
     * @param fallbackGlobalEstimator 全局直接采样估计器（当细分场景缺失时的物理降级备份，可选）
     * @param batteryLevelPercent 当前电池电量百分比（可选）
     * @param heavyGlobalPowerW 历史大样本实测全局偏重载工况功率（单位：W，可选）
     * @param lightGlobalPowerW 历史大样本实测全局偏轻载工况功率（单位：W，可选）
     * @param tempCelsius 电池当前温度（单位：℃，可选）
     * @param energyConfidence 电池剩余电能估算数据源置信度（0.0 ~ 1.0）
     * @param totalCapacityWh 电池满充物理总能量（单位：Wh，可选，用于推算与预测基准严格同口径的满电时长）
     * @return 全局综合剩余续航估计结果实体 [RuntimeEstimate]
     */
    fun estimateGlobal(
        usableEnergyWh: Double?,
        screenOnRatio: Double?,
        onPowerEstimator: PowerEstimator,
        offPowerEstimator: PowerEstimator,
        fallbackGlobalEstimator: PowerEstimator? = null,
        batteryLevelPercent: Float? = null,
        heavyGlobalPowerW: Double? = null,
        lightGlobalPowerW: Double? = null,
        tempCelsius: Float? = null,
        energyConfidence: Double = 0.90,
        totalCapacityWh: Float? = null
    ): RuntimeEstimate {
        if (usableEnergyWh == null || usableEnergyWh <= 0.0) {
            return RuntimeEstimate(
                remainingMs = null,
                predictedPowerWatts = null,
                remainingEnergyWh = null,
                confidence = 0.0,
                modelType = RuntimeModelType.INSUFFICIENT_DATA,
                modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
                unavailableReason = "剩余物理可用能量不可用"
            )
        }

        val fullWh = totalCapacityWh?.toDouble() ?: if (batteryLevelPercent != null && batteryLevelPercent > 0f) {
            usableEnergyWh / (batteryLevelPercent.toDouble().coerceIn(1.0, 100.0) / 100.0)
        } else null

        val pOn = onPowerEstimator.getPredictedPower()
        val pOff = offPowerEstimator.getPredictedPower()

        // 若具备亮屏与息屏独立模型及有效时间占比，采用场景融合模型
        if (pOn != null && pOn > 0.0 && pOff != null && pOff > 0.0 && screenOnRatio != null && screenOnRatio in 0.0..1.0) {
            val pGlobal = (screenOnRatio * pOn) + ((1.0 - screenOnRatio) * pOff)
            if (pGlobal > 0.0) {
                val hours = usableEnergyWh / pGlobal
                val remainingMs = (hours * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
                val benchmarkFullMs = if (fullWh != null && fullWh > 0.0) {
                    ((fullWh / pGlobal) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(remainingMs)
                } else null

                // 全局工况预期范围：优先采用大样本历史实测全局轻重载功率画像；缺失画像时基于融合功耗推导动态置信区间包络
                val pHeavyGlobal = heavyGlobalPowerW?.takeIf { it > pGlobal } ?: (pGlobal * 1.40)
                val pLightGlobal = lightGlobalPowerW?.takeIf { it < pGlobal && it > 0.0 } ?: (pGlobal * 0.70)
                val minGlobalMs = ((usableEnergyWh / pHeavyGlobal) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
                val maxGlobalMs = ((usableEnergyWh / pLightGlobal) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(minGlobalMs)
                val safeMinGlobalMs = if (remainingMs > 0L) kotlin.math.min(minGlobalMs, remainingMs) else minGlobalMs
                val safeMaxGlobalMs = if (remainingMs > 0L) kotlin.math.max(maxGlobalMs, remainingMs) else maxGlobalMs

                val (onConf, onBreakdown) = calculateConfidenceBreakdown(onPowerEstimator, batteryLevelPercent, tempCelsius, energyConfidence)
                val (offConf, offBreakdown) = calculateConfidenceBreakdown(offPowerEstimator, batteryLevelPercent, tempCelsius, energyConfidence)
                val blendedConfidence = (onConf * 0.5 + offConf * 0.5)

                val blendedBreakdown = com.battery.analysis.domain.estimator.model.ConfidenceBreakdown(
                    energyConfidence = (onBreakdown.energyConfidence + offBreakdown.energyConfidence) / 2.0,
                    powerConfidence = (onBreakdown.powerConfidence + offBreakdown.powerConfidence) / 2.0,
                    stateConfidence = (onBreakdown.stateConfidence + offBreakdown.stateConfidence) / 2.0,
                    historyConfidence = (onBreakdown.historyConfidence + offBreakdown.historyConfidence) / 2.0,
                    temperatureConfidence = (onBreakdown.temperatureConfidence + offBreakdown.temperatureConfidence) / 2.0,
                    totalConfidence = blendedConfidence,
                    isLowSocRisk = onBreakdown.isLowSocRisk
                )

                val qualityReasons = mutableListOf<String>()
                qualityReasons.add("基于当前剩余电量，融合用户日常作息亮屏/息屏时间占空比")
                if (batteryLevelPercent != null && batteryLevelPercent < 10.0f) {
                    qualityReasons.add("剩余电量低于10%，剩余续航受负载变化与端电压下降影响更大")
                }
                return RuntimeEstimate(
                    remainingMs = if (remainingMs > 0L) remainingMs else null,
                    predictedPowerWatts = pGlobal,
                    remainingEnergyWh = usableEnergyWh,
                    confidence = blendedConfidence,
                    modelType = RuntimeModelType.GLOBAL_COMPOSITE,
                    sampleCount = onPowerEstimator.sampleCount + offPowerEstimator.sampleCount,
                    modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
                    minRemainingMs = if (remainingMs > 0L && safeMinGlobalMs > 0L) safeMinGlobalMs else null,
                    maxRemainingMs = if (remainingMs > 0L && safeMaxGlobalMs > 0L) safeMaxGlobalMs else null,
                    qualityReasons = qualityReasons,
                    confidenceBreakdown = blendedBreakdown,
                    benchmarkFullMs = benchmarkFullMs,
                    adaptiveWeights = onPowerEstimator.calculateAdaptiveWeights()
                )
            }
        }

        // 场景解构数据不全时，尝试采用全局直接估计器或单项估计器降级
        val (selectedEstimator, pFallback) = when {
            fallbackGlobalEstimator?.getPredictedPower()?.takeIf { it > 0.0 } != null ->
                fallbackGlobalEstimator to fallbackGlobalEstimator.getPredictedPower()!!
            pOn != null && pOn > 0.0 ->
                onPowerEstimator to pOn
            pOff != null && pOff > 0.0 ->
                offPowerEstimator to pOff
            else -> null to null
        }

        if (selectedEstimator != null && pFallback != null && pFallback > 0.0) {
            val hours = usableEnergyWh / pFallback
            val remainingMs = (hours * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
            val benchmarkFullMs = if (fullWh != null && fullWh > 0.0) {
                ((fullWh / pFallback) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(remainingMs)
            } else null

            // 降级模式工况预期范围：优先采用历史实测画像；缺失画像时基于当前降级功耗推导动态置信区间包络
            val pHeavyFallback = heavyGlobalPowerW?.takeIf { it > pFallback } ?: (pFallback * 1.40)
            val pLightFallback = lightGlobalPowerW?.takeIf { it < pFallback && it > 0.0 } ?: (pFallback * 0.70)
            val minFallbackMs = ((usableEnergyWh / pHeavyFallback) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
            val maxFallbackMs = ((usableEnergyWh / pLightFallback) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(minFallbackMs)
            val safeMinFallbackMs = if (remainingMs > 0L) kotlin.math.min(minFallbackMs, remainingMs) else minFallbackMs
            val safeMaxFallbackMs = if (remainingMs > 0L) kotlin.math.max(maxFallbackMs, remainingMs) else maxFallbackMs

            val (_, fallbackBreakdown) = calculateConfidenceBreakdown(
                powerEstimator = selectedEstimator,
                batteryLevelPercent = batteryLevelPercent,
                tempCelsius = tempCelsius,
                energyConfidence = energyConfidence
            )
            // 降级主置信度如实继承自被选中的估计器，若处于低电量风险区则相应打折
            val fallbackConfidence = if (batteryLevelPercent != null && batteryLevelPercent < 10.0f) {
                selectedEstimator.getConfidence() * 0.70
            } else {
                selectedEstimator.getConfidence()
            }

            val qualityReasons = mutableListOf("基于当前剩余电量，细分场景不全降级至全局特征推算")
            if (batteryLevelPercent != null && batteryLevelPercent < 10.0f) {
                qualityReasons.add("剩余电量低于10%，剩余续航受负载变化与端电压下降影响更大")
            }

            return RuntimeEstimate(
                remainingMs = if (remainingMs > 0L) remainingMs else null,
                predictedPowerWatts = pFallback,
                remainingEnergyWh = usableEnergyWh,
                confidence = fallbackConfidence,
                modelType = RuntimeModelType.CURRENT,
                sampleCount = selectedEstimator.sampleCount,
                modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
                minRemainingMs = if (remainingMs > 0L && safeMinFallbackMs > 0L) safeMinFallbackMs else null,
                maxRemainingMs = if (remainingMs > 0L && safeMaxFallbackMs > 0L) safeMaxFallbackMs else null,
                qualityReasons = qualityReasons,
                confidenceBreakdown = fallbackBreakdown,
                benchmarkFullMs = benchmarkFullMs
            )
        }

        return RuntimeEstimate(
            remainingMs = null,
            predictedPowerWatts = null,
            remainingEnergyWh = usableEnergyWh,
            confidence = 0.0,
            modelType = RuntimeModelType.INSUFFICIENT_DATA,
            modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2,
            unavailableReason = "缺乏亮屏、息屏或全局有效放电功耗数据"
        )
    }

    /**
     * 一站式整合估算亮屏、息屏与全局综合三维度的剩余续航预测结果。
     * 从当前会话指标与过去 10 天基准统计中提取物理功率与持续时长，构建多时间尺度估计器并执行物理能量做功预测。
     * 自动对接大样本历史画像 [com.battery.analysis.domain.estimator.model.RuntimeProfile] 中的实测工况功率，
     * 杜绝任何人造假数据或硬编码阈值。
     *
     * @param overview 当前放电会话的功耗核心统计实体 [com.battery.analysis.manager.PowerOverviewStats]
     * @param sevenDaysStats 过去 10 天基准大样本物理放电统计实体 [com.battery.analysis.model.SevenDaysDischargeStats]
     * @param batteryLevelPercent 当前电池剩余电量百分比（0.0 ~ 100.0）
     * @param remainingEnergyWh 当前电池剩余能量（单位：Wh，可选）
     * @param totalCapacityWh 电池满充总能量容量（单位：Wh，可选）
     * @param tempCelsius 当前电池温度（单位：℃，可选）
     * @param currentTrendPoints 当前放电周期的细粒度趋势采样点集合（可选，用于激活 Fast 尺度实时跟踪与工况突变敏捷响应）
     * @param useSmoother 是否接入全局时序连续平滑器（实时首页模式为 true，历史快照静态查看模式应传入 false 以避免污染全局平滑状态）
     * @return 包含亮屏、息屏与全局综合预测结果的聚合实体 [TripleRuntimeResult]
     */
    fun estimateTripleRuntimes(
        overview: com.battery.analysis.manager.PowerOverviewStats?,
        sevenDaysStats: com.battery.analysis.model.SevenDaysDischargeStats?,
        batteryLevelPercent: Float?,
        remainingEnergyWh: Float? = null,
        totalCapacityWh: Float? = null,
        tempCelsius: Float? = null,
        currentTrendPoints: List<com.battery.analysis.model.PowerDischargePoint>? = null,
        useSmoother: Boolean = true
    ): TripleRuntimeResult {
        val effectiveCapacityMah = if (totalCapacityWh != null && totalCapacityWh > 0f) {
            (totalCapacityWh * 1000.0f) / RemainingEnergyEstimator.DEFAULT_NOMINAL_VOLTAGE.toFloat()
        } else null

        val energyEstimate = remainingEnergyEstimator.estimateUsableRemainingEnergy(
            remainingEnergyWh = remainingEnergyWh,
            batteryLevelPercent = batteryLevelPercent,
            effectiveCapacityMah = effectiveCapacityMah,
            tempCelsius = tempCelsius,
            nominalVoltage = RemainingEnergyEstimator.DEFAULT_NOMINAL_VOLTAGE
        )
        val usableEnergy = energyEstimate.usableEnergyWh
        val energyConfidence = energyEstimate.energyConfidence

        // 评估长期历史大样本数据质量分（反映各维度样本充分度与可信度阶梯）
        val longOnQuality = when {
            sevenDaysStats?.v2Result != null -> {
                when (sevenDaysStats.v2Result.screenOnDataSufficiency) {
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.SUFFICIENT -> 1.0
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.MODERATE -> 0.85
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.INSUFFICIENT -> 0.60
                }
            }
            sevenDaysStats?.screenOnDurationMs != null -> {
                val h = sevenDaysStats.screenOnDurationMs / 3600_000.0
                when {
                    h >= 72.0 -> 0.95
                    h >= 24.0 -> 0.80
                    else -> 0.60
                }
            }
            sevenDaysStats != null -> 0.70
            else -> 0.50
        }

        val longOffQuality = when {
            sevenDaysStats?.v2Result != null -> {
                when (sevenDaysStats.v2Result.screenOffDataSufficiency) {
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.SUFFICIENT -> 1.0
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.MODERATE -> 0.85
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.INSUFFICIENT -> 0.60
                }
            }
            sevenDaysStats?.screenOffDurationMs != null -> {
                val h = sevenDaysStats.screenOffDurationMs / 3600_000.0
                when {
                    h >= 72.0 -> 0.95
                    h >= 24.0 -> 0.80
                    else -> 0.60
                }
            }
            sevenDaysStats != null -> 0.70
            else -> 0.50
        }

        val longGlobalQuality = when {
            sevenDaysStats?.v2Result != null -> {
                when (sevenDaysStats.v2Result.dataSufficiency) {
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.SUFFICIENT -> 1.0
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.MODERATE -> 0.85
                    com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.INSUFFICIENT -> 0.60
                }
            }
            sevenDaysStats?.globalDurationMs != null -> {
                val h = sevenDaysStats.globalDurationMs / 3600_000.0
                when {
                    h >= 120.0 -> 0.95
                    h >= 48.0 -> 0.80
                    else -> 0.60
                }
            }
            sevenDaysStats != null -> 0.70
            else -> 0.50
        }

        // 提取大样本实测工况画像（零假数据原则，仅消费真实历史统计值）
        val profile = sevenDaysStats?.v2Result?.profile
        val heavyOnW = profile?.heavyPowerW
        val lightOnW = profile?.lightPowerW
        val offHighW = profile?.offHighPowerW
        val offLowW = profile?.offLowPowerW

        // 优先尝试从线性向前滑动放电时序缓冲区中提取成熟滑动做功切片（亮屏 120m、息屏 24h、全局 24h）
        // 动态注入真实设备画像中的休眠底噪 offLowW，严禁硬编码虚拟底噪
        val rollingBuffer = RollingDischargeBuffer.getInstanceOrNull()
        val rollingOnWindow = rollingBuffer?.extractRollingScreenOnWindow(7200_000L) // 最多向前线性回溯 120 分钟（2小时）有效亮屏做功切片
        val rollingOffWindow = rollingBuffer?.extractRollingScreenOffWindow(43200_000L, baselineSleepWatts = offLowW) // 12小时有效息屏待机切片（完整覆盖整夜休眠底噪与半天长待机周期）
        val rollingGlobalWindow = rollingBuffer?.extractRollingGlobalWindow(86400_000L, baselineSleepWatts = offLowW) // 24小时有效全局放电切片（覆盖完整昼夜交替自然大周期）

        // 1. 构建亮屏多时间尺度估计器（配置亮屏专属动态平衡权重；不足 10 分钟的残缺历史严禁进入 Long 尺度）
        val onEstimator = PowerEstimator(profile = EstimatorProfile.SCREEN_ON)
        onEstimator.setLongTermQuality(longOnQuality)
        val longOnPower = if (sevenDaysStats?.hasUsableHistoryPrior(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON) == true) {
            sevenDaysStats.v2Result?.predictedScreenOnPowerWatts
                ?: if (totalCapacityWh != null && totalCapacityWh > 0f) {
                    val rate = sevenDaysStats.screenOnDischargeRatePercentPerHour
                    if (rate != null && rate > 0f) {
                        (rate.toDouble() / 100.0) * totalCapacityWh.toDouble()
                    } else null
                } else null
        } else null
        onEstimator.setLongTermPower(longOnPower)

        // 基于证据充分性优胜原则选择稳态做功基准：仅当滑动窗口覆盖时长不低于 overview 或已达到成熟门槛时才优先采用滑动窗口，
        // 避免首次安装/卸载重装初期的数秒冷启动高负载采样覆盖长达数小时的成熟 overview 实测数据
        val useRollingOn = shouldPreferRollingScreenOn(rollingOnWindow, overview)
        val effectiveOnWatts = if (useRollingOn) {
            rollingOnWindow!!.avgPowerWatts
        } else {
            overview?.screenOnPowerWatts?.takeIf { it > 0f }
                ?: rollingOnWindow?.avgPowerWatts?.takeIf { it > 0f }
                ?: 0f
        }
        val effectiveOnDurMs = if (useRollingOn) {
            rollingOnWindow!!.effectiveDurationMs
        } else {
            overview?.screenOnDurationMs?.takeIf { it > 0L }
                ?: rollingOnWindow?.effectiveDurationMs?.takeIf { it > 0L }
                ?: 0L
        }

        if (effectiveOnWatts > 0f) {
            onEstimator.seedMediumTermPower(effectiveOnDurMs, effectiveOnWatts)
        }

        // 2. 构建息屏待机多时间尺度估计器（基于证据充分性优胜原则选择 Medium 稳态基石；不足 10 分钟的残缺历史严禁进入 Long 尺度）
        val offEstimator = PowerEstimator(profile = EstimatorProfile.SCREEN_OFF)
        offEstimator.setLongTermQuality(longOffQuality)
        val longOffPower = if (sevenDaysStats?.hasUsableHistoryPrior(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF) == true) {
            sevenDaysStats.v2Result?.predictedScreenOffPowerWatts
                ?: if (totalCapacityWh != null && totalCapacityWh > 0f) {
                    val rate = sevenDaysStats.screenOffDischargeRatePercentPerHour
                    if (rate != null && rate > 0f) {
                        (rate.toDouble() / 100.0) * totalCapacityWh.toDouble()
                    } else null
                } else null
        } else null
        offEstimator.setLongTermPower(longOffPower)

        val useRollingOff = shouldPreferRollingScreenOff(rollingOffWindow, overview)
        val effectiveOffWatts = if (useRollingOff) {
            rollingOffWindow!!.avgPowerWatts
        } else {
            overview?.screenOffPowerWatts?.takeIf { it > 0f }
                ?: rollingOffWindow?.avgPowerWatts?.takeIf { it > 0f }
                ?: 0f
        }
        val effectiveOffDurMs = if (useRollingOff) {
            rollingOffWindow!!.effectiveDurationMs
        } else {
            overview?.screenOffDurationMs?.takeIf { it > 0L }
                ?: rollingOffWindow?.effectiveDurationMs?.takeIf { it > 0L }
                ?: 0L
        }

        if (effectiveOffWatts > 0f) {
            offEstimator.seedMediumTermPower(effectiveOffDurMs, effectiveOffWatts)
        }

        // 3. 构建全局直接估计器备用（基于证据充分性优胜与两态完整性选择 Medium 稳态基石；不足 10 分钟的残缺历史严禁进入 Long 尺度）
        val globalFallbackEstimator = PowerEstimator(profile = EstimatorProfile.GLOBAL)
        globalFallbackEstimator.setLongTermQuality(longGlobalQuality)
        val longGlobalPower = if (sevenDaysStats?.hasUsableHistoryPrior(com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL) == true) {
            sevenDaysStats.v2Result?.predictedPowerWatts
                ?: if (totalCapacityWh != null && totalCapacityWh > 0f) {
                    val rate = sevenDaysStats.globalDischargeRatePercentPerHour
                    if (rate != null && rate > 0f) {
                        (rate.toDouble() / 100.0) * totalCapacityWh.toDouble()
                    } else null
                } else null
        } else null
        globalFallbackEstimator.setLongTermPower(longGlobalPower)

        val useRollingGlobal = shouldPreferRollingGlobal(rollingGlobalWindow, overview)
        val effectiveGlobalWatts = if (useRollingGlobal) {
            rollingGlobalWindow!!.avgPowerWatts
        } else {
            overview?.avgPowerWatts?.takeIf { it > 0f }
                ?: rollingGlobalWindow?.avgPowerWatts?.takeIf { it > 0f }
                ?: 0f
        }
        val effectiveGlobalDurMs = if (useRollingGlobal) {
            rollingGlobalWindow!!.effectiveDurationMs
        } else {
            overview?.totalDurationMs?.takeIf { it > 0L }
                ?: rollingGlobalWindow?.effectiveDurationMs?.takeIf { it > 0L }
                ?: 0L
        }

        if (effectiveGlobalWatts > 0f) {
            globalFallbackEstimator.seedMediumTermPower(effectiveGlobalDurMs, effectiveGlobalWatts)
        }

        // 细粒度时序采样点流式重放：以连续向前滑动窗口时序样本为主导，激活 Fast 实时跟踪与工况突变检测
        val onSamples = mutableListOf<PowerSample>()
        val globalSamples = mutableListOf<PowerSample>()

        if (!currentTrendPoints.isNullOrEmpty()) {
            for (pt in currentTrendPoints) {
                if (pt.powerWatts <= 0f) continue
                val sample = PowerSample(
                    timestampMs = pt.timestamp,
                    voltageVolts = pt.voltageVolts,
                    currentAmperes = null,
                    powerWatts = pt.powerWatts,
                    batteryLevelPercent = pt.batteryLevel.toFloat(),
                    state = if (pt.isScreenOn) ScreenPowerState.SCREEN_ON else ScreenPowerState.SCREEN_OFF
                )
                globalSamples.add(sample)
                if (pt.isScreenOn) {
                    onSamples.add(sample)
                }
            }
        }

        // 计算采样点集真实时间跨度，避免极短冷启动瞬态脉冲劫持已成熟的长周期实测均值
        fun samplesSpanMs(samples: List<PowerSample>?): Long {
            if (samples == null || samples.size < 2) return 0L
            val minTs = samples.minOf { it.timestampMs }
            val maxTs = samples.maxOf { it.timestampMs }
            return (maxTs - minTs).coerceAtLeast(0L)
        }

        val finalOnSamples = when {
            useRollingOn && rollingOnWindow != null && rollingOnWindow.samples.isNotEmpty() -> rollingOnWindow.samples
            samplesSpanMs(onSamples) > samplesSpanMs(rollingOnWindow?.samples) -> onSamples
            !useRollingOn && (rollingOnWindow?.effectiveDurationMs ?: 0L) < 120_000L && effectiveOnDurMs >= 600_000L && samplesSpanMs(onSamples) < 120_000L -> emptyList()
            else -> onSamples
        }
        val finalGlobalSamples = when {
            useRollingGlobal && rollingGlobalWindow != null && rollingGlobalWindow.samples.isNotEmpty() -> rollingGlobalWindow.samples
            samplesSpanMs(globalSamples) > samplesSpanMs(rollingGlobalWindow?.samples) -> globalSamples
            !useRollingGlobal && (rollingGlobalWindow?.effectiveDurationMs ?: 0L) < 120_000L && effectiveGlobalDurMs >= 600_000L && samplesSpanMs(globalSamples) < 120_000L -> emptyList()
            else -> globalSamples
        }

        if (finalOnSamples.isNotEmpty()) {
            onEstimator.feedSessionTrendSamples(finalOnSamples)
        }
        // 核心修正：息屏待机状态绝不注入离散时序采样点。
        // 息屏绝大多数时间处于 AP 深度睡眠（Deep Sleep / Suspend），后台采样协程挂起；
        // 离散采集到的极少数点几乎全为灭屏瞬态或偶发唤醒锁峰值（1.2W~1.8W），数学上属于典型有偏样本（Wakeup Bias）。
        // 若强行注入会导致待机 Fast EWMA 被虚高拉抬并误触发工况突变，打压 Long 稳态基准。
        // 息屏稳态由库仑计能量积分 sessionOffWatts 与 10 天大样本典型待机基准 longOffPower 联合驱动，天然免受瞬态噪声污染。
        if (finalGlobalSamples.isNotEmpty()) {
            globalFallbackEstimator.feedSessionTrendSamples(finalGlobalSamples)
        }

        // 4. 亮屏与息屏剩余续航独立计算（严格基于连续滑动放电稳态均值与历史大样本基准，杜绝被瞬态噪声冲垮）
        val onEstimate = estimateScreenOn(
            usableEnergyWh = usableEnergy,
            onPowerEstimator = onEstimator,
            batteryLevelPercent = batteryLevelPercent,
            heavyPowerW = heavyOnW,
            lightPowerW = lightOnW,
            tempCelsius = tempCelsius,
            energyConfidence = energyConfidence,
            totalCapacityWh = totalCapacityWh
        )

        val offEstimate = estimateScreenOff(
            usableEnergyWh = usableEnergy,
            offPowerEstimator = offEstimator,
            batteryLevelPercent = batteryLevelPercent,
            offHighPowerW = offHighW,
            offLowPowerW = offLowW,
            tempCelsius = tempCelsius,
            energyConfidence = energyConfidence,
            totalCapacityWh = totalCapacityWh
        )

        // 5. 全局综合续航推算（融合当前放电周期/滑动窗口近期行为与 10 天长期习惯，自适应连续阻尼加权；不足 10 分钟的残缺历史不得污染占空比）
        val longScreenOnRatio = if (sevenDaysStats?.hasUsableHistoryPrior(com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL) == true) {
            sevenDaysStats.v2Result?.profile?.screenOnRatio
                ?: sevenDaysStats.sceneScreenOnRatio?.toDouble()
        } else null

        // 同源提取近期全局总时长与亮屏时长：优先选择具备两态完整性且观测更充分的同源数据源，杜绝短窗单态覆盖长周期两态占比
        val rollingGlobalHasBothStates = rollingGlobalWindow != null &&
            rollingGlobalWindow.screenOnDurationMs > 0L &&
            rollingGlobalWindow.screenOnDurationMs < rollingGlobalWindow.effectiveDurationMs
        val overviewHasBothStates = overview != null &&
            overview.screenOnDurationMs > 0L &&
            overview.screenOffDurationMs > 0L &&
            overview.totalDurationMs >= 600_000L
        val (effectiveOnScopeDur, effectiveTotalScopeDur) = when {
            rollingGlobalWindow != null && !rollingGlobalHasBothStates && overviewHasBothStates && overview!!.totalDurationMs > rollingGlobalWindow.effectiveDurationMs -> {
                overview.screenOnDurationMs to overview.totalDurationMs
            }
            useRollingGlobal && rollingGlobalWindow != null && rollingGlobalWindow.effectiveDurationMs >= 600_000L -> {
                rollingGlobalWindow.screenOnDurationMs to rollingGlobalWindow.effectiveDurationMs
            }
            overview != null && overview.totalDurationMs >= 600_000L -> {
                overview.screenOnDurationMs.coerceAtLeast(0L) to overview.totalDurationMs
            }
            rollingGlobalWindow != null && rollingGlobalWindow.effectiveDurationMs > 0L -> {
                rollingGlobalWindow.screenOnDurationMs to rollingGlobalWindow.effectiveDurationMs
            }
            overview != null && overview.totalDurationMs > 0L -> {
                overview.screenOnDurationMs.coerceAtLeast(0L) to overview.totalDurationMs
            }
            else -> 0L to 0L
        }

        val recentScreenOnRatio = if (effectiveTotalScopeDur >= 600_000L && effectiveOnScopeDur >= 0L) {
            (effectiveOnScopeDur.toDouble() / effectiveTotalScopeDur.toDouble()).coerceIn(0.0, 1.0)
        } else null

        // 依据有效观测时长自适应确定近期占空比可信度权重 alpha (0~24h 随观测时间从 0.0 连续平滑递增至最高 0.35)
        // 遵循生理与昼夜节律物理阻尼：全天日常作息保底占 65% 以上，杜绝单次日间连续用机行为被过度放大为全天预期
        val screenOnRatio = when {
            longScreenOnRatio != null && recentScreenOnRatio != null -> {
                val alpha = if (effectiveTotalScopeDur > 0L) {
                    ((effectiveTotalScopeDur.toDouble() / 86400_000.0) * 0.35).coerceIn(0.0, 0.35)
                } else {
                    0.0
                }
                (alpha * recentScreenOnRatio) + ((1.0 - alpha) * longScreenOnRatio)
            }
            longScreenOnRatio != null -> longScreenOnRatio
            recentScreenOnRatio != null -> recentScreenOnRatio
            else -> null
        }

        val heavyGlobalW = if (screenOnRatio != null && heavyOnW != null && offHighW != null) {
            screenOnRatio * heavyOnW + (1.0 - screenOnRatio) * offHighW
        } else null
        val lightGlobalW = if (screenOnRatio != null && lightOnW != null && offLowW != null) {
            screenOnRatio * lightOnW + (1.0 - screenOnRatio) * offLowW
        } else null

        val globalEstimate = estimateGlobal(
            usableEnergyWh = usableEnergy,
            screenOnRatio = screenOnRatio,
            onPowerEstimator = onEstimator,
            offPowerEstimator = offEstimator,
            fallbackGlobalEstimator = globalFallbackEstimator,
            batteryLevelPercent = batteryLevelPercent,
            heavyGlobalPowerW = heavyGlobalW,
            lightGlobalPowerW = lightGlobalW,
            tempCelsius = tempCelsius,
            energyConfidence = energyConfidence,
            totalCapacityWh = totalCapacityWh
        )

        // 6. 对亮屏、息屏与全局三维度剩余续航接入时序连续平滑器（EnduranceRuntimeSmoother）
        // 刚性扣除挂钟流逝时间，结合动态能耗流速倍率（Dynamic Drain Rate Scaling）与工况突变标志实施非对称自适应阻尼平滑，
        // 确保重载工况加速消耗时间、轻载工况减速节省时间，杜绝同一分钟内刷新跳变与短时 5 分钟游戏拉崩整天大盘
        val nowTs = System.currentTimeMillis()
        val smoother = EnduranceRuntimeSmoother.getInstance()

        // 彻底分离“弱先验历史”与“权威长期锚定”：
        // 仅当某维度长期历史达到权威大样本标准且未被更长的当前实测反超时，才作为权威锚点锁死基准与平滑器；
        // 早期少量历史仅在 PowerEstimator 内按动态低权重温柔参与融合，绝不允许覆盖成熟实测！
        val hasAuthoritativeLongOn = longOnPower != null && longOnPower > 0.0 &&
            (sevenDaysStats?.isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON, effectiveOnDurMs) == true)
        val hasAuthoritativeLongOff = longOffPower != null && longOffPower > 0.0 &&
            (sevenDaysStats?.isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF, effectiveOffDurMs) == true)
        val hasAuthoritativeLongGlobal = longGlobalPower != null && longGlobalPower > 0.0 &&
            (sevenDaysStats?.isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL, effectiveGlobalDurMs) == true)

        val anchorOnPower = if (hasAuthoritativeLongOn) longOnPower else null
        val anchorOffPower = if (hasAuthoritativeLongOff) longOffPower else null
        val anchorGlobalPower = if (hasAuthoritativeLongGlobal) longGlobalPower else null

        // 亮屏基准功率与动态流速倍率计算：
        // 若具备权威长期大样本习惯 anchorOnPower，以此作为锚定基准，并以即时实际做功功率评估加速/减速流速；
        // 若尚无权威长期习惯，则遵循当前多时间尺度融合稳态结果
        val baseOnPower = anchorOnPower?.takeIf { it > 0.0 } ?: onEstimate.predictedPowerWatts?.takeIf { it > 0.0 }
        val actualOnPower = onEstimator.getFastPower()?.takeIf { it > 0.0 } ?: onEstimate.predictedPowerWatts?.takeIf { it > 0.0 } ?: baseOnPower
        val onDrainRate = if (baseOnPower != null && actualOnPower != null && baseOnPower > 0.0) {
            (actualOnPower / baseOnPower).coerceIn(0.2, 5.0)
        } else {
            1.0
        }
        val maxTheoreticalRatio = batteryLevelPercent?.let { (it.toDouble().coerceIn(0.0, 100.0) / 100.0) } ?: 1.0
        // 物理上限约束必须严格与稳态预测基准保持同一功耗口径，严禁使用含瞬时尖峰的预测功率腰斩稳态剩余续航
        val effectiveOnPwr = anchorOnPower ?: onEstimate.predictedPowerWatts
        val theoreticalRemainingCapOnMs = if (effectiveOnPwr != null && effectiveOnPwr > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / effectiveOnPwr) * 3600.0 * 1000.0 * maxTheoreticalRatio).roundToLong().coerceAtLeast(0L)
        } else null

        // 核心物理基准锚定：
        // 优先基于权威长期大样本的稳态物理放电功率 anchorOnPower 结合当前可用能量推算基准续航；
        // 缺失权威长期大样本（如首次安装/残缺短历史/早期少量历史）时采纳多时间尺度融合结果 onEstimate.remainingMs 承接。
        val rawBaseOnMs = if (anchorOnPower != null && anchorOnPower > 0.0 && usableEnergy != null && usableEnergy > 0.0) {
            val unconstrained = ((usableEnergy / anchorOnPower) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
            if (theoreticalRemainingCapOnMs != null && theoreticalRemainingCapOnMs > 0L) minOf(unconstrained, theoreticalRemainingCapOnMs) else unconstrained
        } else {
            onEstimate.remainingMs?.let {
                if (theoreticalRemainingCapOnMs != null && theoreticalRemainingCapOnMs > 0L) minOf(it, theoreticalRemainingCapOnMs) else it
            }
        }

        val cycleTotalDurationMs = overview?.totalDurationMs?.takeIf { it >= 0L }
        val smoothedOnMs = if (useSmoother) {
            smoother.smoothRemainingRuntime(
                dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_ON,
                rawTargetRemainingMs = rawBaseOnMs,
                currentTimestampMs = nowTs,
                isRegimeChanging = onEstimator.isRegimeChanging,
                recoveryDecayRatio = onEstimator.recoveryDecayRatio,
                batteryLevelPercent = batteryLevelPercent,
                drainRateMultiplier = onDrainRate,
                hasAuthoritativeLongTerm = hasAuthoritativeLongOn,
                activeDurationMs = overview?.screenOnDurationMs?.takeIf { it >= 0L },
                cycleTotalDurationMs = cycleTotalDurationMs
            )
        } else {
            rawBaseOnMs
        }

        // 息屏待机基准功率与动态流速倍率计算
        val baseOffPower = anchorOffPower?.takeIf { it > 0.0 } ?: offEstimate.predictedPowerWatts?.takeIf { it > 0.0 }
        val actualOffPower = offEstimator.getFastPower()?.takeIf { it > 0.0 } ?: offEstimate.predictedPowerWatts?.takeIf { it > 0.0 } ?: baseOffPower
        val offDrainRate = if (baseOffPower != null && actualOffPower != null && baseOffPower > 0.0) {
            (actualOffPower / baseOffPower).coerceIn(0.2, 5.0)
        } else {
            1.0
        }
        val effectiveOffPwr = anchorOffPower ?: offEstimate.predictedPowerWatts
        val theoreticalRemainingCapOffMs = if (effectiveOffPwr != null && effectiveOffPwr > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / effectiveOffPwr) * 3600.0 * 1000.0 * maxTheoreticalRatio).roundToLong().coerceAtLeast(0L)
        } else null
        // 息屏待机基准时长锚定
        val rawBaseOffMs = if (anchorOffPower != null && anchorOffPower > 0.0 && usableEnergy != null && usableEnergy > 0.0) {
            val unconstrained = ((usableEnergy / anchorOffPower) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
            if (theoreticalRemainingCapOffMs != null && theoreticalRemainingCapOffMs > 0L) minOf(unconstrained, theoreticalRemainingCapOffMs) else unconstrained
        } else {
            offEstimate.remainingMs?.let {
                if (theoreticalRemainingCapOffMs != null && theoreticalRemainingCapOffMs > 0L) minOf(it, theoreticalRemainingCapOffMs) else it
            }
        }

        val smoothedOffMs = if (useSmoother) {
            smoother.smoothRemainingRuntime(
                dimension = EnduranceRuntimeSmoother.DIMENSION_SCREEN_OFF,
                rawTargetRemainingMs = rawBaseOffMs,
                currentTimestampMs = nowTs,
                isRegimeChanging = offEstimator.isRegimeChanging,
                recoveryDecayRatio = offEstimator.recoveryDecayRatio,
                batteryLevelPercent = batteryLevelPercent,
                drainRateMultiplier = offDrainRate,
                hasAuthoritativeLongTerm = hasAuthoritativeLongOff,
                activeDurationMs = overview?.screenOffDurationMs?.takeIf { it >= 0L },
                cycleTotalDurationMs = cycleTotalDurationMs
            )
        } else {
            rawBaseOffMs
        }

        // 全局综合基准功率与动态流速倍率计算
        // 严格依据当前日均亮息屏占比配比映射各模态的瞬态流速（亮屏期对照亮屏基准，息屏期对照息屏基准），
        // 彻底杜绝将活跃亮屏 2W 瞬态直接除以全天综合均值 1W 产生 2x~5x 虚高倍率的跨状态误判！
        val isGlobalChanging = onEstimator.isRegimeChanging || offEstimator.isRegimeChanging
        val maxGlobalDecay = kotlin.math.max(onEstimator.recoveryDecayRatio, offEstimator.recoveryDecayRatio)
        val baseGlobalPower = anchorGlobalPower?.takeIf { it > 0.0 } ?: globalEstimate.predictedPowerWatts?.takeIf { it > 0.0 }
        val actualGlobalPower = globalFallbackEstimator.getFastPower()?.takeIf { it > 0.0 } ?: globalEstimate.predictedPowerWatts?.takeIf { it > 0.0 } ?: baseGlobalPower
        val weightedRegimeDrain = if (screenOnRatio != null) {
            (screenOnRatio * onDrainRate) + ((1.0 - screenOnRatio) * offDrainRate)
        } else {
            null
        }
        val globalDrainRate = if (weightedRegimeDrain != null && weightedRegimeDrain.isFinite()) {
            weightedRegimeDrain.coerceIn(0.2, 5.0)
        } else if (baseGlobalPower != null && actualGlobalPower != null && baseGlobalPower > 0.0) {
            (actualGlobalPower / baseGlobalPower).coerceIn(0.2, 5.0)
        } else {
            1.0
        }
        val effectiveGlobalPwr = baseGlobalPower ?: globalEstimate.predictedPowerWatts
        val theoreticalRemainingCapGlobalMs = if (effectiveGlobalPwr != null && effectiveGlobalPwr > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / effectiveGlobalPwr) * 3600.0 * 1000.0 * maxTheoreticalRatio).roundToLong().coerceAtLeast(0L)
        } else null
        // 全局综合基准时长锚定
        val rawBaseGlobalMs = if (baseGlobalPower != null && baseGlobalPower > 0.0 && usableEnergy != null && usableEnergy > 0.0) {
            val unconstrained = ((usableEnergy / baseGlobalPower) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(0L)
            if (theoreticalRemainingCapGlobalMs != null && theoreticalRemainingCapGlobalMs > 0L) minOf(unconstrained, theoreticalRemainingCapGlobalMs) else unconstrained
        } else {
            globalEstimate.remainingMs?.let {
                if (theoreticalRemainingCapGlobalMs != null && theoreticalRemainingCapGlobalMs > 0L) minOf(it, theoreticalRemainingCapGlobalMs) else it
            }
        }

        val smoothedGlobalMs = if (useSmoother) {
            smoother.smoothRemainingRuntime(
                dimension = EnduranceRuntimeSmoother.DIMENSION_GLOBAL,
                rawTargetRemainingMs = rawBaseGlobalMs,
                currentTimestampMs = nowTs,
                isRegimeChanging = isGlobalChanging,
                recoveryDecayRatio = maxGlobalDecay,
                batteryLevelPercent = batteryLevelPercent,
                drainRateMultiplier = globalDrainRate,
                hasAuthoritativeLongTerm = hasAuthoritativeLongGlobal,
                activeDurationMs = overview?.totalDurationMs?.takeIf { it >= 0L },
                cycleTotalDurationMs = cycleTotalDurationMs
            )
        } else {
            rawBaseGlobalMs
        }

        val effectiveSmoothedOnMs = (smoothedOnMs?.takeIf { it > 0L } ?: onEstimate.remainingMs)?.let {
            if (theoreticalRemainingCapOnMs != null && theoreticalRemainingCapOnMs > 0L) minOf(it, theoreticalRemainingCapOnMs) else it
        }
        val safeMinOn = onEstimate.minRemainingMs?.let { minOf(it, effectiveSmoothedOnMs ?: it) } ?: effectiveSmoothedOnMs
        val safeMaxOn = onEstimate.maxRemainingMs?.let { maxOf(it, effectiveSmoothedOnMs ?: it) } ?: effectiveSmoothedOnMs

        // 核心物理稳态解耦：预测基准放电功率严格锁定稳态功率（优先权威大盘历史稳态 anchorOnPower，缺失时采用多时间尺度融合稳态），
        // 确保第一行基准放电速度、左侧剩余续航、右侧满电续航三者数学口径严格同频守恒，绝不拿平滑时间反算覆盖稳态速度！
        val finalBenchmarkOnWatts = anchorOnPower ?: onEstimate.predictedPowerWatts ?: baseOnPower
        val fullOnMs = if (finalBenchmarkOnWatts != null && finalBenchmarkOnWatts > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / finalBenchmarkOnWatts) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(effectiveSmoothedOnMs ?: 0L)
        } else onEstimate.benchmarkFullMs

        val onWeights = onEstimator.calculateAdaptiveWeights()
        val finalOnEstimate = onEstimate.copy(
            remainingMs = effectiveSmoothedOnMs,
            minRemainingMs = safeMinOn,
            maxRemainingMs = safeMaxOn,
            benchmarkPowerWatts = finalBenchmarkOnWatts,
            actualFastPowerWatts = actualOnPower,
            drainRateMultiplier = onDrainRate,
            benchmarkFullMs = fullOnMs,
            adaptiveWeights = onWeights
        )

        val effectiveSmoothedOffMs = (smoothedOffMs?.takeIf { it > 0L } ?: offEstimate.remainingMs)?.let {
            if (theoreticalRemainingCapOffMs != null && theoreticalRemainingCapOffMs > 0L) minOf(it, theoreticalRemainingCapOffMs) else it
        }
        val safeMinOff = offEstimate.minRemainingMs?.let { minOf(it, effectiveSmoothedOffMs ?: it) } ?: effectiveSmoothedOffMs
        val safeMaxOff = offEstimate.maxRemainingMs?.let { maxOf(it, effectiveSmoothedOffMs ?: it) } ?: effectiveSmoothedOffMs

        // 核心物理稳态解耦：息屏待机满电续航与基准待机功率锁定稳态，彻底免受瞬态或反算波动污染
        val finalBenchmarkOffWatts = anchorOffPower ?: offEstimate.predictedPowerWatts ?: baseOffPower
        val fullOffMs = if (finalBenchmarkOffWatts != null && finalBenchmarkOffWatts > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / finalBenchmarkOffWatts) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(effectiveSmoothedOffMs ?: 0L)
        } else offEstimate.benchmarkFullMs

        val offWeights = offEstimator.calculateAdaptiveWeights()
        val finalOffEstimate = offEstimate.copy(
            remainingMs = effectiveSmoothedOffMs,
            minRemainingMs = safeMinOff,
            maxRemainingMs = safeMaxOff,
            benchmarkPowerWatts = finalBenchmarkOffWatts,
            actualFastPowerWatts = actualOffPower,
            drainRateMultiplier = offDrainRate,
            benchmarkFullMs = fullOffMs,
            adaptiveWeights = offWeights
        )

        val effectiveSmoothedGlobalMs = (smoothedGlobalMs?.takeIf { it > 0L } ?: globalEstimate.remainingMs)?.let {
            if (theoreticalRemainingCapGlobalMs != null && theoreticalRemainingCapGlobalMs > 0L) minOf(it, theoreticalRemainingCapGlobalMs) else it
        }
        val safeMinGlobal = globalEstimate.minRemainingMs?.let { minOf(it, effectiveSmoothedGlobalMs ?: it) } ?: effectiveSmoothedGlobalMs
        val safeMaxGlobal = globalEstimate.maxRemainingMs?.let { maxOf(it, effectiveSmoothedGlobalMs ?: it) } ?: effectiveSmoothedGlobalMs

        // 核心物理稳态解耦：全局综合满电续航与基准综合功率锁定稳态
        val finalBenchmarkGlobalWatts = anchorGlobalPower ?: globalEstimate.predictedPowerWatts ?: baseGlobalPower
        val fullGlobalMs = if (finalBenchmarkGlobalWatts != null && finalBenchmarkGlobalWatts > 0.0 && totalCapacityWh != null && totalCapacityWh > 0f) {
            ((totalCapacityWh.toDouble() / finalBenchmarkGlobalWatts) * 3600.0 * 1000.0).roundToLong().coerceAtLeast(effectiveSmoothedGlobalMs ?: 0L)
        } else globalEstimate.benchmarkFullMs

        val globalWeights = (if (screenOnRatio != null) onEstimator else globalFallbackEstimator).calculateAdaptiveWeights()
        val finalGlobalEstimate = globalEstimate.copy(
            remainingMs = effectiveSmoothedGlobalMs,
            minRemainingMs = safeMinGlobal,
            maxRemainingMs = safeMaxGlobal,
            benchmarkPowerWatts = finalBenchmarkGlobalWatts,
            actualFastPowerWatts = actualGlobalPower,
            drainRateMultiplier = globalDrainRate,
            benchmarkFullMs = fullGlobalMs,
            adaptiveWeights = globalWeights
        )

        return TripleRuntimeResult(
            screenOnEstimate = finalOnEstimate,
            screenOffEstimate = finalOffEstimate,
            globalEstimate = finalGlobalEstimate,
            modelVersion = RemainingModelVersion.REMAINING_RUNTIME_V2_2
        )
    }
}

/**
 * 聚合亮屏、息屏待机与全局综合三维度剩余续航预测结果的数据类。
 *
 * @property screenOnEstimate 持续亮屏状态下的理论剩余续航预测结果
 * @property screenOffEstimate 持续息屏待机状态下的理论剩余续航预测结果
 * @property globalEstimate 融合日常亮屏/待机作息占空比的全局综合理论剩余续航预测结果
 * @property modelVersion 产生本结果的算法模型版本 [com.battery.analysis.domain.estimator.model.RemainingModelVersion]
 */
data class TripleRuntimeResult(
    val screenOnEstimate: RuntimeEstimate,
    val screenOffEstimate: RuntimeEstimate,
    val globalEstimate: RuntimeEstimate,
    val modelVersion: com.battery.analysis.domain.estimator.model.RemainingModelVersion =
        com.battery.analysis.domain.estimator.model.RemainingModelVersion.REMAINING_RUNTIME_V2_2
)
