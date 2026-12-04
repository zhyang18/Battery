package com.battery.analysis.domain.capacity.estimator

import com.battery.analysis.domain.capacity.integration.CoulombIntegrator
import com.battery.analysis.domain.capacity.model.CapacityChannel
import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.ChargingStatus
import com.battery.analysis.domain.capacity.model.Confidence
import com.battery.analysis.domain.capacity.model.CounterQuality
import com.battery.analysis.domain.capacity.model.DischargeEvidenceSource
import com.battery.analysis.domain.capacity.model.DischargeQuality
import com.battery.analysis.domain.capacity.model.FccCandidateSample
import com.battery.analysis.domain.capacity.model.FccChannelEstimate
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 放电容量主估计通道（DischargeCapacityEstimator）。
 *
 * 遵循纯物理双轨估计规范：
 * 1. 100% 顶部平台期（Top Plateau）解耦：平台期放电量独立累计，严禁计入有效放电 FCC 计算分子；
 * 2. 轨道 B1（全周期连续安时微积分）：无大采样断层时，直接对有效放电区间执行电流梯形微积分；
 * 3. 轨道 A（硬件库仑计 CHARGE_COUNTER 差分）：存在息屏休眠断层时，若硬件 Counter 单调非停滞且起止严格对齐，采纳纯硬件差分；
 * 4. 轨道 B2（纯亮屏连续区间安时微积分）：无可用硬件 Counter 时，仅提取无断层纯亮屏子段各自独立做分母求和，彻底剥离息屏断层；
 * 5. 彻底废除 software totalEnergyWh 估算能量回代，杜绝功率模型循环耦合与待机底噪污染。
 */
object DischargeCapacityEstimator {

    /** 两个独立采样点整数 SOC 均匀截断误差合并方差常数: 2 * (0.01^2 / 12) */
    private const val VARIANCE_DELTA_Z: Double = 1.6666666666666667e-5

    /** 传感器电流安时微积分基准相对不确定度（保守取 2.0%） */
    private const val RELATIVE_UNCERTAINTY_Q: Double = 0.02

    /** 最小物理入库 SOC 跨度门限（10%） */
    const val MIN_ELIGIBLE_SOC_SPAN: Double = 0.10

    /** 纯亮屏独立子段最小 SOC 跨度门限（8%），压低起止整数 SOC 残余量化误差 */
    private const val MIN_SUBSEGMENT_SOC_SPAN: Double = 0.08

    /**
     * 计算单次候选样本的一阶泰勒展开方差（误差传递不确定度）。
     * 公式：\sigma_{res}^2 \approx (\sigma_Q / \Delta z)^2 + (Q^2 / \Delta z^4) * \sigma_{\Delta z}^2
     *
     * @param chargeMah 有效区间测得的物理电荷量（mAh）
     * @param deltaSoc 有效区间对应的 SOC 变化比例（0.0 ~ 1.0）
     * @return 方差估计值（mAh^2）
     */
    fun calculateSampleVariance(chargeMah: Double, deltaSoc: Double): Double {
        val dz = deltaSoc.coerceIn(0.01, 1.0)
        val dq = abs(chargeMah).coerceAtLeast(1.0)

        val sigmaDq = RELATIVE_UNCERTAINTY_Q * dq
        val term1 = (sigmaDq / dz).pow(2.0)
        val term2 = (dq.pow(2.0) / dz.pow(4.0)) * VARIANCE_DELTA_Z
        return term1 + term2
    }

    /**
     * 计算无量纲相对方差，用于 WLS 公平融合各放电会话样本，避免表观低估样本在反方差加权下获得异常高权重。
     *
     * @param deltaSoc 有效 SOC 变化跨度 Δz（0.0 ~ 1.0）
     * @return 无量纲相对方差
     */
    fun calculateRelativeVariance(deltaSoc: Double): Double {
        val dz = deltaSoc.coerceIn(0.01, 1.0)
        val termQ = RELATIVE_UNCERTAINTY_Q.pow(2.0)
        val termZ = VARIANCE_DELTA_Z / dz.pow(2.0)
        return (termQ + termZ).coerceAtLeast(1e-6)
    }

    /**
     * 从一组放电采样点中评估并构建单次放电候选样本（纯物理双轨架构，彻底脱离软件估算功耗账本）。
     *
     * @param sessionId 唯一会话 ID
     * @param samples 连续或含息屏间隙的原始物理采样序列（放电电流 I_discharge > 0）
     * @param startSoc 原始起始 SOC（0.0 ~ 1.0）
     * @param endSoc 原始结束 SOC（0.0 ~ 1.0）
     * @param isDualCell 是否串联双电芯
     * @return 候选样本实体 [FccCandidateSample]
     */
    fun buildCandidate(
        sessionId: String,
        samples: List<CapacitySample>,
        startSoc: Double,
        endSoc: Double,
        isDualCell: Boolean = false
    ): FccCandidateSample {
        // 1. 执行 100% 顶部平台解耦与状态机切分
        val decoupled = DischargeSessionDecoupler.decouple(samples, startSoc, endSoc)

        // 若整段会话无有效放电区间（如全程处于 100% 满电平台，或有效采样点不足）
        if (decoupled.effectiveSamples.size < 2 || decoupled.effectiveDeltaSoc <= 0.0) {
            return FccCandidateSample(
                sessionId = sessionId,
                channel = CapacityChannel.DISCHARGE,
                startSoc = decoupled.effectiveStartSoc,
                endSoc = decoupled.effectiveEndSoc,
                deltaSoc = decoupled.effectiveDeltaSoc,
                chargeMah = 0.0,
                energyWh = 0.0,
                fccObservedMah = 0.0,
                varianceMah2 = Double.MAX_VALUE,
                avgVoltageVolts = null,
                avgTemperatureC = null,
                maxTemperatureC = samples.mapNotNull { it.temperatureC }.maxOrNull(),
                durationSec = decoupled.topPlateau.durationSeconds.toDouble(),
                coverageRatio = 1.0,
                isExcluded = true,
                exclusionReason = decoupled.anomalyReason ?: "放电会话无有效放电采样区间",
                topPlateau = decoupled.topPlateau,
                qualityLevel = DischargeQuality.REJECTED,
                isEnergyExcluded = true,
                energyExclusionReason = "无有效放电采样区间",
                fccEQuality = DischargeQuality.REJECTED,
                evidenceSource = DischargeEvidenceSource.NONE
            )
        }

        // 2. 轨道 B1：对有效放电区间执行全周期连续梯形安时积分与多维质检
        val segment = CoulombIntegrator.integrate(
            samples = decoupled.effectiveSamples,
            maxGapSec = DischargeSessionQualityEvaluator.MAX_INTEGRATION_GAP_SEC
        )
        val qualityResult = DischargeSessionQualityEvaluator.evaluate(
            allSamples = samples,
            effectiveSamples = decoupled.effectiveSamples,
            effectiveDeltaSoc = decoupled.effectiveDeltaSoc,
            plateauMetrics = decoupled.topPlateau,
            anomalyReason = decoupled.anomalyReason
        )
        val conditionProfile = DischargeConditionAnalyzer.analyze(samples)
        val maxTemp = decoupled.effectiveSamples.mapNotNull { it.temperatureC }.maxOrNull()

        val hasHardDefect = hasHardSessionDefect(samples, decoupled.effectiveSamples, decoupled.anomalyReason)
        val hasScreenOffWakePollution = hasScreenOffWakeGapPollution(decoupled.effectiveSamples)
        val isB1Valid = !hasHardDefect &&
            !hasScreenOffWakePollution &&
            qualityResult.dualAssessment.fccQRejectionReasons.isEmpty() &&
            segment.chargeMah > 0.0 &&
            decoupled.effectiveDeltaSoc >= MIN_ELIGIBLE_SOC_SPAN

        if (isB1Valid) {
            val dz = decoupled.effectiveDeltaSoc.coerceIn(0.001, 1.0)
            val qMah = segment.chargeMah
            val eWh = segment.energyWh
            val fccObserved = qMah / dz
            val variance = calculateSampleVariance(qMah, dz)
            val counterResult = DischargeCounterConsistencyChecker.check(
                effectiveSamples = decoupled.effectiveSamples,
                qIntegralMah = qMah
            )
            val isRangeDefective = fccObserved < 500.0 || fccObserved > 25000.0
            val isPhysicallyInconsistent = !CoulombIntegrator.isPhysicalConsistencyValid(qMah, eWh, isDualCell)
            val finalQRejections = mutableSetOf<String>().apply {
                if (isRangeDefective) add("推算容量超出物理合理范围")
                if (isPhysicallyInconsistent) add("电荷与能量自洽性异常")
            }
            val finalERejections = mutableSetOf<String>().apply {
                addAll(qualityResult.dualAssessment.fccERejectionReasons)
                addAll(finalQRejections)
            }
            return FccCandidateSample(
                sessionId = sessionId,
                channel = CapacityChannel.DISCHARGE,
                startSoc = decoupled.effectiveStartSoc,
                endSoc = decoupled.effectiveEndSoc,
                deltaSoc = decoupled.effectiveDeltaSoc,
                chargeMah = qMah,
                energyWh = eWh,
                fccObservedMah = fccObserved,
                varianceMah2 = variance,
                avgVoltageVolts = segment.avgVoltageVolts,
                avgTemperatureC = segment.avgTemperatureC ?: conditionProfile.averageTemperatureC,
                maxTemperatureC = maxTemp,
                durationSec = segment.validDurationSec,
                coverageRatio = qualityResult.effectiveIntervalCoverage,
                isExcluded = finalQRejections.isNotEmpty(),
                exclusionReason = finalQRejections.joinToString("; "),
                topPlateau = decoupled.topPlateau,
                qualityLevel = if (finalQRejections.isEmpty()) qualityResult.dualAssessment.fccQQuality else DischargeQuality.REJECTED,
                counterConsistency = counterResult.consistency,
                counterQuality = counterResult.counterQuality,
                effectiveIntervalCoverage = qualityResult.effectiveIntervalCoverage,
                topPlateauCoverage = qualityResult.topPlateauCoverage,
                wholeSessionCoverage = qualityResult.wholeSessionCoverage,
                isEnergyExcluded = finalERejections.isNotEmpty(),
                energyExclusionReason = finalERejections.joinToString("; "),
                fccEQuality = if (finalERejections.isEmpty()) qualityResult.dualAssessment.fccEQuality else DischargeQuality.REJECTED,
                operatingCondition = conditionProfile,
                evidenceSource = if (finalQRejections.isEmpty()) DischargeEvidenceSource.FULL_CONTINUOUS_INTEGRAL else DischargeEvidenceSource.NONE
            )
        }

        // 3. 轨道 A：存在休眠断层但无硬性物理缺陷时，优先启用硬件库仑计 CHARGE_COUNTER 全周期差分
        if (!hasHardDefect && decoupled.effectiveDeltaSoc >= MIN_ELIGIBLE_SOC_SPAN) {
            val standaloneCounter = DischargeCounterConsistencyChecker.evaluateStandalone(
                effectiveSamples = decoupled.effectiveSamples,
                effectiveDeltaSoc = decoupled.effectiveDeltaSoc
            )
            val qCounter = standaloneCounter.qCounterMah
            if (standaloneCounter.counterQuality == CounterQuality.NORMAL && qCounter != null && qCounter > 0.0) {
                val dz = decoupled.effectiveDeltaSoc.coerceIn(0.001, 1.0)
                val fccObserved = qCounter / dz
                if (fccObserved in 500.0..25000.0) {
                    val variance = calculateSampleVariance(qCounter, dz)
                    val avgVolt = decoupled.effectiveSamples.mapNotNull { it.voltageVolt?.takeIf { v -> v > 0.0 } }
                        .takeIf { it.isNotEmpty() }?.average()
                    val durationSec = ((decoupled.effectiveSamples.last().timestampMs - decoupled.effectiveSamples.first().timestampMs) / 1000.0)
                        .coerceAtLeast(0.0)
                    val qualityLevel = if (decoupled.effectiveDeltaSoc >= 0.30) DischargeQuality.HIGH else DischargeQuality.MEDIUM
                    return FccCandidateSample(
                        sessionId = sessionId,
                        channel = CapacityChannel.DISCHARGE,
                        startSoc = decoupled.effectiveStartSoc,
                        endSoc = decoupled.effectiveEndSoc,
                        deltaSoc = decoupled.effectiveDeltaSoc,
                        chargeMah = qCounter,
                        energyWh = 0.0, // 不混入未连续观测的息屏估算能量
                        fccObservedMah = fccObserved,
                        varianceMah2 = variance,
                        avgVoltageVolts = avgVolt,
                        avgTemperatureC = conditionProfile.averageTemperatureC,
                        maxTemperatureC = maxTemp,
                        durationSec = durationSec,
                        coverageRatio = 1.0, // 硬件库仑计全程连续计数，无软件采样断层损失
                        isExcluded = false,
                        exclusionReason = "",
                        topPlateau = decoupled.topPlateau,
                        qualityLevel = qualityLevel,
                        counterConsistency = standaloneCounter.consistency,
                        counterQuality = standaloneCounter.counterQuality,
                        effectiveIntervalCoverage = qualityResult.effectiveIntervalCoverage,
                        topPlateauCoverage = qualityResult.topPlateauCoverage,
                        wholeSessionCoverage = qualityResult.wholeSessionCoverage,
                        isEnergyExcluded = true,
                        energyExclusionReason = "依赖硬件库仑计全周期差分，能量学习仅采纳无断层连续放电曲线",
                        fccEQuality = DischargeQuality.REJECTED,
                        operatingCondition = conditionProfile,
                        evidenceSource = DischargeEvidenceSource.HARDWARE_COUNTER
                    )
                }
            }
        }

        // 4. 轨道 B2：硬件 Counter 不可用时，剥离息屏休眠与未知断层，仅提取连续亮屏子段各自独立对齐 SOC 跨度
        if (!hasHardDefect) {
            val screenOnCandidate = tryBuildScreenOnSubSegmentsCandidate(
                sessionId = sessionId,
                effectiveSamples = decoupled.effectiveSamples,
                topPlateau = decoupled.topPlateau,
                qualityResult = qualityResult,
                conditionProfile = conditionProfile,
                maxTemp = maxTemp,
                isDualCell = isDualCell
            )
            if (screenOnCandidate != null) {
                return screenOnCandidate
            }
        }

        // 5. 所有轨道均未通过时：如实构建被排除样本（保留裸积分数供诊断明细审计）
        val dz = decoupled.effectiveDeltaSoc.coerceIn(0.001, 1.0)
        val qMah = segment.chargeMah
        val eWh = segment.energyWh
        val fccObserved = if (decoupled.effectiveDeltaSoc > 0.0) qMah / dz else 0.0
        val counterResult = DischargeCounterConsistencyChecker.check(
            effectiveSamples = decoupled.effectiveSamples,
            qIntegralMah = qMah
        )
        val isRangeDefective = fccObserved < 500.0 || fccObserved > 25000.0
        val isPhysicallyInconsistent = !CoulombIntegrator.isPhysicalConsistencyValid(qMah, eWh, isDualCell)
        val finalQRejections = mutableSetOf<String>().apply {
            addAll(qualityResult.dualAssessment.fccQRejectionReasons)
            if (isRangeDefective) add("推算容量超出物理合理范围")
            if (isPhysicallyInconsistent) add("电荷与能量自洽性异常")
        }
        val finalERejections = mutableSetOf<String>().apply {
            addAll(qualityResult.dualAssessment.fccERejectionReasons)
            if (isRangeDefective) add("推算容量超出物理合理范围")
            if (isPhysicallyInconsistent) add("电荷与能量自洽性异常")
        }

        return FccCandidateSample(
            sessionId = sessionId,
            channel = CapacityChannel.DISCHARGE,
            startSoc = decoupled.effectiveStartSoc,
            endSoc = decoupled.effectiveEndSoc,
            deltaSoc = decoupled.effectiveDeltaSoc,
            chargeMah = qMah,
            energyWh = eWh,
            fccObservedMah = fccObserved,
            varianceMah2 = calculateSampleVariance(qMah, dz),
            avgVoltageVolts = segment.avgVoltageVolts,
            avgTemperatureC = segment.avgTemperatureC ?: conditionProfile.averageTemperatureC,
            maxTemperatureC = maxTemp,
            durationSec = segment.validDurationSec,
            coverageRatio = qualityResult.effectiveIntervalCoverage,
            isExcluded = true,
            exclusionReason = finalQRejections.joinToString("; "),
            topPlateau = decoupled.topPlateau,
            qualityLevel = DischargeQuality.REJECTED,
            counterConsistency = counterResult.consistency,
            counterQuality = counterResult.counterQuality,
            effectiveIntervalCoverage = qualityResult.effectiveIntervalCoverage,
            topPlateauCoverage = qualityResult.topPlateauCoverage,
            wholeSessionCoverage = qualityResult.wholeSessionCoverage,
            isEnergyExcluded = finalERejections.isNotEmpty(),
            energyExclusionReason = finalERejections.joinToString("; "),
            fccEQuality = if (finalERejections.isEmpty()) qualityResult.dualAssessment.fccEQuality else DischargeQuality.REJECTED,
            operatingCondition = conditionProfile,
            evidenceSource = DischargeEvidenceSource.NONE
        )
    }

    /**
     * 检查放电采样序列是否存在不可容忍的硬性物理异常（充电混入、负电流、时间戳倒退、起点突降或 SOC 异常倒涨）。
     *
     * @param allSamples 原始全量采样序列
     * @param effectiveSamples 有效区间采样序列
     * @param anomalyReason 解耦器前置异常原因
     * @return 若存在硬性物理异常返回 true，否则返回 false
     */
    private fun hasHardSessionDefect(
        allSamples: List<CapacitySample>,
        effectiveSamples: List<CapacitySample>,
        anomalyReason: String?
    ): Boolean {
        if (anomalyReason != null) return true
        for (i in 0 until allSamples.size - 1) {
            if (allSamples[i + 1].timestampMs < allSamples[i].timestampMs) return true
        }
        for (i in effectiveSamples.indices) {
            val s = effectiveSamples[i]
            if (s.chargingStatus == ChargingStatus.CHARGING) return true
            if (s.currentAmp != null && s.currentAmp < 0.0) return true
            if (i < effectiveSamples.size - 1) {
                val socA = s.socFraction
                val socB = effectiveSamples[i + 1].socFraction
                if (socA != null && socB != null && (socB - socA) * 100.0 > 2.0) return true
            }
        }
        return false
    }

    /**
     * 检查有效放电区间在亮息屏混合场景下是否混有息屏唤醒长间隔脉冲（任一包含息屏步长 > 15s 或息屏时长 > 15%）。
     * 用于拦截 0L 智能省电息屏唤醒瞬间尖峰电流污染轨道 B1 全周期积分，将其安全移交轨道 A 或轨道 B2。
     *
     * @param effectiveSamples 已解耦顶部平台的有效放电采样序列
     * @return 若存在息屏唤醒长间隔污染返回 true，否则返回 false
     */
    private fun hasScreenOffWakeGapPollution(effectiveSamples: List<CapacitySample>): Boolean {
        val hasScreenOn = effectiveSamples.any { it.isScreenOn }
        val hasScreenOff = effectiveSamples.any { !it.isScreenOn }
        if (!hasScreenOn || !hasScreenOff) return false

        var totalDtSec = 0.0
        var screenOffDtSec = 0.0
        for (i in 0 until effectiveSamples.size - 1) {
            val a = effectiveSamples[i]
            val b = effectiveSamples[i + 1]
            val dtSec = (b.timestampMs - a.timestampMs) / 1000.0
            if (dtSec <= 0.0) continue
            totalDtSec += dtSec
            if (!a.isScreenOn || !b.isScreenOn) {
                if (dtSec > 15.0) return true
                screenOffDtSec += dtSec
            }
        }
        return totalDtSec > 0.0 && (screenOffDtSec / totalDtSec) > 0.15
    }

    /**
     * 从有效采样点中提取纯亮屏且时间连续无断层的有效子段，并在所有合格子段累加跨度达标时构建轨道 B2 样本。
     * 严禁将息屏断层期间掉落的 SOC 混入分母。
     *
     * @param sessionId 唯一会话 ID
     * @param effectiveSamples 已解耦 100% 平台的有效采样序列
     * @param topPlateau 顶部平台指标
     * @param qualityResult 整段评估结果
     * @param conditionProfile 工况特征剖面
     * @param maxTemp 最高温度
     * @param isDualCell 是否串联双电芯
     * @return 合格的纯亮屏子段合并候选样本，若无足够连续亮屏跨度则返回 null
     */
    private fun tryBuildScreenOnSubSegmentsCandidate(
        sessionId: String,
        effectiveSamples: List<CapacitySample>,
        topPlateau: com.battery.analysis.domain.capacity.model.TopPlateauMetrics?,
        qualityResult: SessionQualityResult,
        conditionProfile: com.battery.analysis.domain.capacity.model.DischargeOperatingCondition,
        maxTemp: Double?,
        isDualCell: Boolean
    ): FccCandidateSample? {
        val subSegments = mutableListOf<List<CapacitySample>>()
        var currentRun = mutableListOf<CapacitySample>()

        for (sample in effectiveSamples) {
            val validPoint = sample.isScreenOn &&
                sample.currentAmp != null && sample.currentAmp > 0.0 &&
                sample.socFraction != null
            if (!validPoint) {
                if (currentRun.size >= 2) subSegments.add(currentRun)
                currentRun = mutableListOf()
                continue
            }
            if (currentRun.isEmpty()) {
                currentRun.add(sample)
            } else {
                val prev = currentRun.last()
                val dtSec = (sample.timestampMs - prev.timestampMs) / 1000.0
                val socRise = (sample.socFraction!! - prev.socFraction!!) * 100.0
                if (dtSec in 0.001..DischargeSessionQualityEvaluator.MAX_INTEGRATION_GAP_SEC && socRise <= 0.5) {
                    currentRun.add(sample)
                } else {
                    if (currentRun.size >= 2) subSegments.add(currentRun)
                    currentRun = mutableListOf(sample)
                }
            }
        }
        if (currentRun.size >= 2) subSegments.add(currentRun)

        var totalChargeMah = 0.0
        var totalEnergyWh = 0.0
        var totalDeltaSoc = 0.0
        var totalDurationSec = 0.0
        var totalTempWeighted = 0.0
        var totalTempDur = 0.0
        var firstStartSoc: Double? = null
        var lastEndSoc: Double? = null

        for (rawSub in subSegments) {
            if (rawSub.size < 2) continue
            val firstRawSoc = rawSub.first().socFraction ?: continue
            val lastRawSoc = rawSub.last().socFraction ?: continue

            // 若子段首尾存在同一整数 SOC 的平稳悬停点，裁剪至精确跨入新 SOC 的首末跳变沿，消除前后悬停偏高膨胀
            val hasLeadingFlat = (rawSub[1].socFraction ?: firstRawSoc) >= firstRawSoc - 1e-6
            val hasTrailingFlat = (rawSub[rawSub.size - 2].socFraction ?: lastRawSoc) <= lastRawSoc + 1e-6

            val trimStart = if (hasLeadingFlat) {
                rawSub.indexOfFirst { (it.socFraction ?: firstRawSoc) < firstRawSoc - 1e-6 }
            } else 0
            if (trimStart < 0 || trimStart >= rawSub.size - 1) continue

            val trimEnd = if (hasTrailingFlat) {
                var idx = rawSub.size - 1
                while (idx > trimStart && (rawSub[idx - 1].socFraction ?: lastRawSoc) <= lastRawSoc + 1e-6) {
                    idx--
                }
                idx
            } else rawSub.size - 1

            if (trimEnd <= trimStart) continue
            val sub = rawSub.subList(trimStart, trimEnd + 1)

            val sSoc = sub.first().socFraction ?: continue
            val eSoc = sub.last().socFraction ?: continue
            val subDelta = sSoc - eSoc
            if (subDelta < MIN_SUBSEGMENT_SOC_SPAN) continue

            val seg = CoulombIntegrator.integrate(
                samples = sub,
                maxGapSec = DischargeSessionQualityEvaluator.MAX_INTEGRATION_GAP_SEC
            )
            if (seg.chargeMah <= 0.0 || seg.coverageRatio < DischargeSessionQualityEvaluator.MIN_EFFECTIVE_COVERAGE_RATIO) {
                continue
            }
            if (!CoulombIntegrator.isPhysicalConsistencyValid(seg.chargeMah, seg.energyWh, isDualCell)) {
                continue
            }

            if (firstStartSoc == null) firstStartSoc = sSoc
            lastEndSoc = eSoc
            totalChargeMah += seg.chargeMah
            totalEnergyWh += seg.energyWh
            totalDeltaSoc += subDelta
            totalDurationSec += seg.validDurationSec
            if (seg.avgTemperatureC != null && seg.validDurationSec > 0.0) {
                totalTempWeighted += seg.avgTemperatureC * seg.validDurationSec
                totalTempDur += seg.validDurationSec
            }
        }

        if (totalDeltaSoc < MIN_ELIGIBLE_SOC_SPAN || totalChargeMah <= 0.0) {
            return null
        }

        val fccObserved = totalChargeMah / totalDeltaSoc
        if (fccObserved < 500.0 || fccObserved > 25000.0) {
            return null
        }
        if (!CoulombIntegrator.isPhysicalConsistencyValid(totalChargeMah, totalEnergyWh, isDualCell)) {
            return null
        }

        val avgVolt = if (totalEnergyWh > 0.0 && totalChargeMah > 0.0) {
            totalEnergyWh / (totalChargeMah / 1000.0)
        } else null
        val avgTemp = if (totalTempDur > 0.0) totalTempWeighted / totalTempDur else conditionProfile.averageTemperatureC
        val qualityLevel = if (totalDeltaSoc >= 0.30) DischargeQuality.HIGH else DischargeQuality.MEDIUM
        val hasEnergy = totalEnergyWh > 0.0 && avgVolt != null

        return FccCandidateSample(
            sessionId = sessionId,
            channel = CapacityChannel.DISCHARGE,
            startSoc = firstStartSoc ?: 0.0,
            endSoc = lastEndSoc ?: 0.0,
            deltaSoc = totalDeltaSoc,
            chargeMah = totalChargeMah,
            energyWh = totalEnergyWh,
            fccObservedMah = fccObserved,
            varianceMah2 = calculateSampleVariance(totalChargeMah, totalDeltaSoc),
            avgVoltageVolts = avgVolt,
            avgTemperatureC = avgTemp,
            maxTemperatureC = maxTemp,
            durationSec = totalDurationSec,
            coverageRatio = 1.0, // 所采纳的亮屏子段内部均严格通过连续覆盖率质检
            isExcluded = false,
            exclusionReason = "",
            topPlateau = topPlateau,
            qualityLevel = qualityLevel,
            counterConsistency = qualityResult.dualAssessment.counterConsistency,
            counterQuality = qualityResult.dualAssessment.counterQuality,
            effectiveIntervalCoverage = 1.0,
            topPlateauCoverage = qualityResult.topPlateauCoverage,
            wholeSessionCoverage = qualityResult.wholeSessionCoverage,
            isEnergyExcluded = !hasEnergy,
            energyExclusionReason = if (hasEnergy) "" else "亮屏连续子段缺少有效电压积分",
            fccEQuality = if (hasEnergy) qualityLevel else DischargeQuality.REJECTED,
            operatingCondition = conditionProfile,
            evidenceSource = DischargeEvidenceSource.SCREEN_ON_SUBSEGMENTS
        )
    }

    /**
     * 针对放电候选样本集执行独立通道加权最小二乘估计。
     *
     * @param candidates 放电候选样本列表
     * @return 放电通道独立估计结果 [FccChannelEstimate]
     */
    fun estimateChannel(candidates: List<FccCandidateSample>): FccChannelEstimate {
        val valid = candidates.filter { !it.isExcluded && it.fccObservedMah > 0.0 && it.channel == CapacityChannel.DISCHARGE }
        if (valid.isEmpty()) {
            return FccChannelEstimate(
                channel = CapacityChannel.DISCHARGE,
                fccQMah = null,
                uncertaintyMah = null,
                sampleCount = 0,
                totalSocSpan = 0.0,
                confidence = Confidence.LOW,
                details = "暂无合格放电样本"
            )
        }

        var sumWeight = 0.0
        var sumWeightedFcc = 0.0
        var totalSpan = 0.0
        var tempSum = 0.0
        var tempSpanSum = 0.0

        for (c in valid) {
            val weight = (1.0 / calculateRelativeVariance(c.deltaSoc)) * c.coverageRatio.coerceIn(0.1, 1.0)
            sumWeight += weight
            sumWeightedFcc += weight * c.fccObservedMah
            totalSpan += c.deltaSoc
            if (c.avgTemperatureC != null) {
                tempSum += c.avgTemperatureC * c.deltaSoc
                tempSpanSum += c.deltaSoc
            }
        }

        val estimatedFcc = sumWeightedFcc / sumWeight

        // 估计标准误差与置信区间 (95% 置信度: 1.96 * SE)
        var weightedVarSum = 0.0
        for (c in valid) {
            val w = (1.0 / calculateRelativeVariance(c.deltaSoc)) * c.coverageRatio.coerceIn(0.1, 1.0)
            val diff = c.fccObservedMah - estimatedFcc
            weightedVarSum += w * diff * diff
        }
        val weightedStdDev = sqrt(weightedVarSum / sumWeight)
        val uncertainty = if (valid.size > 1) {
            (1.96 * weightedStdDev) / sqrt(valid.size.toDouble())
        } else {
            sqrt(valid.first().varianceMah2)
        }

        val avgTemp = if (tempSpanSum > 0.0) tempSum / tempSpanSum else null

        val confidence = when {
            valid.size >= 4 && totalSpan >= 1.5 && (uncertainty / estimatedFcc) < 0.04 -> Confidence.HIGH
            valid.size >= 2 && totalSpan >= 0.5 -> Confidence.MEDIUM
            else -> Confidence.LOW
        }

        val counterCount = valid.count { it.evidenceSource == DischargeEvidenceSource.HARDWARE_COUNTER }
        val fullIntegralCount = valid.count { it.evidenceSource == DischargeEvidenceSource.FULL_CONTINUOUS_INTEGRAL }
        val subSegmentCount = valid.count { it.evidenceSource == DischargeEvidenceSource.SCREEN_ON_SUBSEGMENTS }
        val evidenceLabel = when {
            counterCount > 0 && fullIntegralCount == 0 && subSegmentCount == 0 -> "硬件库仑计差分"
            fullIntegralCount > 0 && counterCount == 0 && subSegmentCount == 0 -> "全周期连续积分"
            subSegmentCount > 0 && counterCount == 0 && fullIntegralCount == 0 -> "纯亮屏子段积分"
            counterCount + fullIntegralCount + subSegmentCount > 0 ->
                String.format(java.util.Locale.US, "多轨协同 (%d库仑计 · %d电流积分)", counterCount, fullIntegralCount + subSegmentCount)
            else -> "物理安时微积分"
        }

        return FccChannelEstimate(
            channel = CapacityChannel.DISCHARGE,
            fccQMah = estimatedFcc,
            uncertaintyMah = uncertainty,
            sampleCount = valid.size,
            totalSocSpan = totalSpan,
            avgTemperatureC = avgTemp,
            confidence = confidence,
            details = evidenceLabel
        )
    }
}
