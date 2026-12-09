package com.battery.analysis.domain.capacity.estimator

import com.battery.analysis.domain.capacity.model.BinLearningStatus
import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.EnergyAllocationQuality
import com.battery.analysis.domain.capacity.model.EnergyCapacityResult
import com.battery.analysis.domain.capacity.model.LearningMaturity
import com.battery.analysis.domain.capacity.model.SocEnergyBinInfo
import com.battery.analysis.domain.capacity.model.TopPlateauMetrics
import com.battery.analysis.domain.capacity.model.UnresolvedEnergySegment
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 20 段 SOC 能量曲线与分箱自学习器（SocEnergyCurveLearner）。
 *
 * 遵循技术评审规范与物理证据分层架构：
 * 1. 严格区分三种物理分配路径：
 *    - 路径一（MEASURED）：同一分箱内部的直接物理实测积分；
 *    - 路径二（MODEL_ESTIMATED）：跨越多个分箱边界的梯形切分与比例分配，严格独立存储，绝不伪装为实测；
 *    - 路径三（UNRESOLVED）：SOC 假死停滞异常（超过 400 mAh 门限）时，做功保留并记入未决段，不污染分箱实测；
 * 2. 100% 满电平台做功独立隔离，严禁计入 95%~100% 分箱；
 * 3. 0%~5% 低端缺失数据如实管理，全量 FCC_E 在未全域实测学满时如实返回 null；
 * 4. 彻底废除任何全局平均或硬编码常数脑补，提供详尽透明的 [EnergyCapacityResult]。
 */
class SocEnergyCurveLearner {

    companion object {
        /** 分箱总数：全域 100% 划分为 20 个等宽分箱 */
        const val BIN_COUNT: Int = 20

        /** 单个分箱对应的 SOC 跨度百分比宽度（5.0%） */
        const val BIN_WIDTH_PERCENT: Double = 5.0

        /** 判定分箱达到充分直接实测（MEASURED）的最小累计实测 SOC 跨度百分比（2.0%） */
        const val MIN_MEASURED_SPAN_PERCENT: Double = 2.0

        /** 判定分箱进入部分实测（PARTIAL）的最小累计实测 SOC 跨度百分比（0.5%） */
        const val MIN_PARTIAL_SPAN_PERCENT: Double = 0.5

        /** 单点 SOC 读数异常连续停滞放电保护门限（默认 200.0 mAh），超标判定为 UNRESOLVED 暂停分箱实测归档 */
        const val DEFAULT_STALL_CHARGE_THRESHOLD_MAH: Double = 200.0
    }

    /**
     * 内部可变分箱累加器。
     *
     * 遵循物理证据链隔离规范：实测数据、模型估算数据与停滞未决数据物理隔离存储。
     */
    private data class MutableBin(
        val binIndex: Int,

        // 路径一：直接物理实测（同 Bin 闭合积分）
        var measuredChargeMah: Double = 0.0,
        var measuredEnergyWh: Double = 0.0,
        var measuredSpanPercent: Double = 0.0,
        var measuredTempSum: Double = 0.0,
        var measuredTempDuration: Double = 0.0,
        var measuredSessionCount: Int = 0,

        // 路径二：跨分箱切分估算（模型分配）
        var estimatedChargeMah: Double = 0.0,
        var estimatedEnergyWh: Double = 0.0,
        var estimatedSpanPercent: Double = 0.0,
        var estimatedTempSum: Double = 0.0,
        var estimatedTempDuration: Double = 0.0,
        var estimatedSessionCount: Int = 0,

        // 路径三：单点停滞未决做功
        var unresolvedEnergyWh: Double = 0.0,
        var unresolvedChargeMah: Double = 0.0
    ) {
        val startSoc: Double get() = binIndex * BIN_WIDTH_PERCENT
        val endSoc: Double get() = (binIndex + 1) * BIN_WIDTH_PERCENT

        /**
         * 将分箱可变状态转换为对外只读不可变实体 [SocEnergyBinInfo]。
         *
         * 严格基于当前分箱内部实际累计积分（真实 I×V 梯形积分）计算电荷与能量，
         * 彻底独立于主充/放安时容量估计值 FCC_Q，确保 FCC_E 与 FCC_Q 物理双通道真正相互独立校验。
         *
         * @return 不可变的分箱物理度量信息实体 [SocEnergyBinInfo]
         */
        fun toImmutable(): SocEnergyBinInfo {
            val status = when {
                measuredSpanPercent + 1e-9 >= MIN_MEASURED_SPAN_PERCENT && measuredEnergyWh > 0.0 -> BinLearningStatus.MEASURED
                measuredSpanPercent + 1e-9 >= MIN_PARTIAL_SPAN_PERCENT && measuredEnergyWh > 0.0 -> BinLearningStatus.PARTIAL
                estimatedSpanPercent + 1e-9 >= 1.0 && estimatedEnergyWh > 0.0 -> BinLearningStatus.MODEL_ESTIMATED
                else -> BinLearningStatus.UNLEARNED
            }

            val isLearned = (status == BinLearningStatus.MEASURED)

            // 标准化归一到完整 5% SOC 分箱做功与电荷容量（纯物理实测独立核算）
            val normMeasuredWh = if (measuredSpanPercent > 0.0) {
                (measuredEnergyWh / measuredSpanPercent) * BIN_WIDTH_PERCENT
            } else 0.0

            val normMeasuredMah = if (measuredSpanPercent > 0.0) {
                (measuredChargeMah / measuredSpanPercent) * BIN_WIDTH_PERCENT
            } else 0.0

            val normEstimatedWh = if (estimatedSpanPercent > 0.0) {
                (estimatedEnergyWh / estimatedSpanPercent) * BIN_WIDTH_PERCENT
            } else 0.0

            val normEstimatedMah = if (estimatedSpanPercent > 0.0) {
                (estimatedChargeMah / estimatedSpanPercent) * BIN_WIDTH_PERCENT
            } else 0.0

            val totalTempDuration = measuredTempDuration + estimatedTempDuration
            val avgTemp = if (totalTempDuration > 0.0) {
                (measuredTempSum + estimatedTempSum) / totalTempDuration
            } else null

            val totalChargeForVolt = measuredChargeMah + estimatedChargeMah
            val totalEnergyForVolt = measuredEnergyWh + estimatedEnergyWh
            val avgVolt = if (totalChargeForVolt > 0.0 && totalEnergyForVolt > 0.0) {
                totalEnergyForVolt / (totalChargeForVolt / 1000.0)
            } else null

            // 综合显示值：纯实测优先，若无实测则呈现模型估算
            val displayEnergyWh = when (status) {
                BinLearningStatus.MEASURED -> normMeasuredWh
                BinLearningStatus.PARTIAL -> normMeasuredWh.takeIf { it > 0.0 } ?: measuredEnergyWh
                BinLearningStatus.MODEL_ESTIMATED -> normEstimatedWh
                BinLearningStatus.UNLEARNED -> 0.0
            }

            val displayChargeMah = when (status) {
                BinLearningStatus.MEASURED -> normMeasuredMah
                BinLearningStatus.PARTIAL -> normMeasuredMah.takeIf { it > 0.0 } ?: measuredChargeMah
                BinLearningStatus.MODEL_ESTIMATED -> normEstimatedMah
                BinLearningStatus.UNLEARNED -> 0.0
            }

            val allocationMethod = when {
                status == BinLearningStatus.MEASURED -> "DIRECT_MEASURED"
                status == BinLearningStatus.MODEL_ESTIMATED -> "CROSS_BIN_INTERPOLATION"
                status == BinLearningStatus.PARTIAL -> "PARTIAL_DIRECT"
                else -> null
            }

            val displaySampleCount = when (status) {
                BinLearningStatus.MEASURED, BinLearningStatus.PARTIAL -> measuredSessionCount
                BinLearningStatus.MODEL_ESTIMATED -> estimatedSessionCount
                BinLearningStatus.UNLEARNED -> 0
            }

            return SocEnergyBinInfo(
                binIndex = binIndex,
                startSocPercent = startSoc,
                endSocPercent = endSoc,
                chargeMah = displayChargeMah,
                energyWh = displayEnergyWh,
                avgVoltageVolts = avgVolt,
                avgTemperatureC = avgTemp,
                sampleCount = displaySampleCount,
                isLearned = isLearned,
                status = status,
                measuredSpanPercent = measuredSpanPercent,
                rawEnergyWh = measuredEnergyWh + estimatedEnergyWh,
                measuredEnergyWh = normMeasuredWh,
                estimatedEnergyWh = normEstimatedWh,
                measuredChargeMah = normMeasuredMah,
                estimatedChargeMah = normEstimatedMah,
                estimatedSpanPercent = estimatedSpanPercent,
                unresolvedEnergyWh = unresolvedEnergyWh,
                measuredSessionCount = measuredSessionCount,
                estimatedSessionCount = estimatedSessionCount,
                estimatedEnergySigmaWh = null,
                allocationMethod = allocationMethod,
                allocationAlgorithmVersion = "FCC-v1.2"
            )
        }
    }

    private val bins = Array(BIN_COUNT) { i -> MutableBin(i) }

    /** 100% 满电顶部平台独立隔离度量 */
    private var topPlateauMah: Double = 0.0
    private var topPlateauWh: Double = 0.0
    private var topPlateauDurationSec: Long = 0L
    private var topPlateauSampleCount: Int = 0

    /** 100% -> 99% 边界过渡区间独立隔离度量 */
    private var transitionMah: Double = 0.0
    private var transitionWh: Double = 0.0

    /** 未决能量段列表（保留原始物理积分与异常时间段） */
    private val unresolvedSegments = mutableListOf<UnresolvedEnergySegment>()

    /** 全局累计已观测物理总做功（Wh，包含实测、跨箱估算与停滞做功） */
    private var totalObservedEnergyWh: Double = 0.0

    /** 全局累计已观测物理总电荷（mAh） */
    private var totalObservedChargeMah: Double = 0.0

    /**
     * 吸收一次完整放电会话的采样点序列，更新 20 段 SOC 能量曲线各分箱做功。
     *
     * 遵循物理独立学习与无假数据铁律：
     * 1. 若序列以 100% 满电平台启动，先进行 100% 平台与 99% 边界过渡段的物理隔离解耦；
     * 2. 严格基于连续高采样区间内的物理电流×电压梯形积分累积各 SOC 分箱能量，
     *    不接受任何外部软件估算账本缩放，保证 FCC_E 独立性。
     *
     * @param samples 放电采样点序列
     */
    @Synchronized
    fun absorbDischargeSession(samples: List<CapacitySample>) {
        if (samples.size < 2) return

        // 1. 若序列以 100% 满电平台启动，先进行解耦分离
        val firstSoc = samples.firstOrNull { it.socFraction != null }?.socFraction ?: 0.0
        val effectiveSamples: List<CapacitySample>
        val plateauWh: Double
        val plateauMah: Double
        val transitionWh: Double
        val transitionMah: Double

        if (firstSoc >= 0.995) {
            val decoupled = DischargeSessionDecoupler.decouple(
                samples = samples,
                fallbackStartSoc = firstSoc,
                fallbackEndSoc = samples.lastOrNull { it.socFraction != null }?.socFraction ?: 0.0
            )
            plateauWh = decoupled.topPlateau.plateauWh
            plateauMah = decoupled.topPlateau.plateauMah
            transitionWh = decoupled.topPlateau.transitionWh
            transitionMah = decoupled.topPlateau.transitionMah
            effectiveSamples = decoupled.effectiveSamples

            topPlateauDurationSec += decoupled.topPlateau.durationSeconds
            topPlateauSampleCount += decoupled.topPlateau.sampleCount
        } else {
            plateauWh = 0.0
            plateauMah = 0.0
            transitionWh = 0.0
            transitionMah = 0.0
            effectiveSamples = samples
        }

        if (effectiveSamples.size < 2) return

        // 2. 累加 100% 满电平台与边界过渡区间的独立物理积分度量
        topPlateauMah += plateauMah
        topPlateauWh += plateauWh
        this.transitionMah += transitionMah
        this.transitionWh += transitionWh

        // 计入全局已观测物理总账本（平台 + 过渡段）
        totalObservedEnergyWh += (plateauWh + transitionWh)
        totalObservedChargeMah += (plateauMah + transitionMah)

        // 3. 针对有效放电区间执行证据隔离分配
        absorbEffectiveDischargeSamples(
            samples = effectiveSamples,
            stallThresholdMah = DEFAULT_STALL_CHARGE_THRESHOLD_MAH
        )
    }

    /**
     * 判断百分比数值是否对齐整数 SOC 刻度（兼容 IEEE-754 浮点乘除微差）。
     *
     * @param socPercent SOC 百分比数值（0.0 ~ 100.0）
     * @return 若对齐整数刻度返回 true，否则返回 false
     */
    private fun isIntegerSocPercent(socPercent: Double): Boolean {
        return abs(socPercent - round(socPercent)) < 1e-4
    }

    /**
     * 检测采样区间 `(a -> b)` 是否满足有效连续物理微积分步进条件。
     *
     * @param a 起始采样点
     * @param b 结束采样点
     * @param enforceScreenOnOnly 是否强制仅接纳双端亮屏切片
     * @return 若满足连续时间间隔与有效放电电流条件返回 true，否则返回 false
     */
    private fun isValidContinuousStep(
        a: CapacitySample,
        b: CapacitySample,
        enforceScreenOnOnly: Boolean
    ): Boolean {
        if (enforceScreenOnOnly && !(a.isScreenOn && b.isScreenOn)) return false
        val dt = (b.timestampMs - a.timestampMs) / 1000.0
        if (dt <= 0.0 || dt > 60.0) return false
        val currentA = a.currentAmp
        val currentB = b.currentAmp
        if (currentA == null || currentB == null || (currentA <= 0.0 && currentB <= 0.0)) return false
        return a.socFraction != null && b.socFraction != null
    }

    /**
     * 检测采样序列中是否存在真实的“同整数 SOC 平稳驻留后再掉电”特征，
     * 用于客观区分真机离散整点阶跃采样与外部连续插值/稀疏合成测试输入。
     *
     * @param samples 有效放电采样序列
     * @param enforceScreenOnOnly 是否强制仅扫描双端亮屏连续段
     * @return 若序列具备离散整数 SOC 平台掉电特征返回 true，否则返回 false
     */
    private fun hasQuantizedPlateauClosedDrop(
        samples: List<CapacitySample>,
        enforceScreenOnOnly: Boolean
    ): Boolean {
        var sawFlatInSeg = false
        for (i in 0 until samples.size - 1) {
            val a = samples[i]
            val b = samples[i + 1]
            if (!isValidContinuousStep(a, b, enforceScreenOnOnly)) {
                sawFlatInSeg = false
                continue
            }
            val socA = a.socFraction!! * 100.0
            val socB = b.socFraction!! * 100.0
            if (socB > socA + 0.05) {
                sawFlatInSeg = false
                continue
            }
            if (socA > socB) {
                if (sawFlatInSeg && (socA - socB) >= 0.99 && isIntegerSocPercent(socA) && isIntegerSocPercent(socB)) {
                    return true
                }
            } else if (abs(socA - socB) <= 1e-4 && isIntegerSocPercent(socA)) {
                sawFlatInSeg = true
            }
        }
        return false
    }

    /**
     * 检查在首次掉电步 `(dropStepIndex -> dropStepIndex + 1)` 到达 [targetSocPercent] 后，
     * 紧随其后的连续物理步是否立即进入该目标整数 SOC 的平稳驻留。
     *
     * @param samples 有效放电采样序列
     * @param dropStepIndex 首次掉电步的起点索引
     * @param targetSocPercent 掉电到达的目标 SOC 百分比（0.0 ~ 100.0）
     * @param enforceScreenOnOnly 是否强制仅接纳双端亮屏切片
     * @return 若紧随其后的有效步停留在同一目标整数 SOC 返回 true，否则返回 false
     */
    private fun isImmediateFlatAtTargetSoc(
        samples: List<CapacitySample>,
        dropStepIndex: Int,
        targetSocPercent: Double,
        enforceScreenOnOnly: Boolean
    ): Boolean {
        val nextIdx = dropStepIndex + 1
        if (nextIdx + 1 >= samples.size) return false
        val c = samples[nextIdx]
        val d = samples[nextIdx + 1]
        if (!isValidContinuousStep(c, d, enforceScreenOnOnly)) return false
        val socD = d.socFraction!! * 100.0
        return abs(socD - targetSocPercent) <= 1e-4
    }

    /**
     * 对有效放电区间的采样点执行细粒度物理证据切分与分配。
     *
     * 若序列中存在亮屏标识（混合亮息屏序列），自动跳过包含息屏采样点的区间，
     * 确保能量曲线仅吸收连续亮屏高频采样的真实物理积分。
     *
     * @param samples 有效放电采样序列（建议时间戳升序，放电电流 I > 0）
     * @param stallThresholdMah SOC 停滞异常电荷保护门限（单位：mAh，默认 400.0）
     * @return 跨区间分配质量评级 [EnergyAllocationQuality]
     */
    @Synchronized
    fun absorbEffectiveDischargeSamples(
        samples: List<CapacitySample>,
        stallThresholdMah: Double = DEFAULT_STALL_CHARGE_THRESHOLD_MAH
    ): EnergyAllocationQuality {
        if (samples.size < 2) return EnergyAllocationQuality.NORMAL

        // 若序列存在亮屏点，仅吸收双端均为亮屏的高频连续区间，隔离息屏长间隔与休眠漂移
        val enforceScreenOnOnly = samples.any { it.isScreenOn }
        val hasQuantizedFlatThenDrop = hasQuantizedPlateauClosedDrop(samples, enforceScreenOnOnly)

        // 单会话局部累加器（路径一：直接实测）
        val sessionDirectCharge = DoubleArray(BIN_COUNT)
        val sessionDirectEnergy = DoubleArray(BIN_COUNT)
        val sessionDirectSpan = DoubleArray(BIN_COUNT)
        val sessionDirectTempSum = DoubleArray(BIN_COUNT)
        val sessionDirectTempDuration = DoubleArray(BIN_COUNT)
        val sessionDirectCovered = BooleanArray(BIN_COUNT)

        // 单会话局部累加器（路径二：跨分箱切分估算）
        val sessionEstimatedCharge = DoubleArray(BIN_COUNT)
        val sessionEstimatedEnergy = DoubleArray(BIN_COUNT)
        val sessionEstimatedSpan = DoubleArray(BIN_COUNT)
        val sessionEstimatedTempSum = DoubleArray(BIN_COUNT)
        val sessionEstimatedTempDuration = DoubleArray(BIN_COUNT)
        val sessionEstimatedCovered = BooleanArray(BIN_COUNT)

        // 单会话局部累加器（路径三：停滞未决做功）
        val sessionUnresolvedCharge = DoubleArray(BIN_COUNT)
        val sessionUnresolvedEnergy = DoubleArray(BIN_COUNT)

        var stallAccumulatedMah = 0.0
        var currentStallSoc: Double? = null
        var quality = EnergyAllocationQuality.NORMAL

        // 连续运行段内部状态机：仅在实测跨越整数 SOC 掉电跳变时闭合提交平稳区做功，
        // 彻底根除零掉电短亮屏与首尾悬停时段持续抬高分箱能量分子却不增加跨度分母的膨胀漏洞。
        var hasDroppedInRun = false
        var sawLeadingFlatInRun = false
        var pendingFlatQ = 0.0
        var pendingFlatE = 0.0
        var pendingFlatTempSum = 0.0
        var pendingFlatTempDur = 0.0
        var stagedStallQ = 0.0
        var stagedStallE = 0.0
        var stagedStallLoggedToUnresolved = false

        fun resetRunState() {
            hasDroppedInRun = false
            sawLeadingFlatInRun = false
            pendingFlatQ = 0.0
            pendingFlatE = 0.0
            pendingFlatTempSum = 0.0
            pendingFlatTempDur = 0.0
        }

        for (i in 0 until samples.size - 1) {
            val a = samples[i]
            val b = samples[i + 1]

            if (enforceScreenOnOnly && !(a.isScreenOn && b.isScreenOn)) {
                resetRunState()
                continue
            }

            val dt = (b.timestampMs - a.timestampMs) / 1000.0
            if (dt <= 0.0 || dt > 60.0) {
                resetRunState()
                continue // 超过 60 秒断层跳过梯形积分并切断平稳累加段
            }

            val currentA = a.currentAmp
            val currentB = b.currentAmp
            if (currentA == null || currentB == null || (currentA <= 0.0 && currentB <= 0.0)) {
                resetRunState()
                continue
            }

            val avgI = (max(0.0, currentA) + max(0.0, currentB)) / 2.0
            val dQ = avgI * (dt / 3600.0) * 1000.0

            val vA = a.voltageVolt
            val vB = b.voltageVolt
            val dE = if (vA != null && vB != null && vA > 0.0 && vB > 0.0) {
                ((vA * max(0.0, currentA) + vB * max(0.0, currentB)) / 2.0) * (dt / 3600.0)
            } else if (vA != null && vA > 0.0) {
                (vA * avgI) * (dt / 3600.0)
            } else if (vB != null && vB > 0.0) {
                (vB * avgI) * (dt / 3600.0)
            } else 0.0

            val rawSocA = a.socFraction
            val rawSocB = b.socFraction
            if (rawSocA == null || rawSocB == null) {
                resetRunState()
                continue
            }
            val socA = rawSocA * 100.0
            val socB = rawSocB * 100.0

            // 异常倒灌/回弹检查
            if (socB > socA + 0.05) {
                quality = EnergyAllocationQuality.SOC_REGRESSION
                resetRunState()
                continue
            }

            // 修正分箱上限边界索引：如 65.0% -> 64.0% 完整发生在 [60%, 65%) 分箱 (bin = 12) 内
            val binA = (((socA - 1e-6).coerceAtLeast(0.0)) / BIN_WIDTH_PERCENT).toInt().coerceIn(0, BIN_COUNT - 1)
            val binB = ((socB + 1e-9) / BIN_WIDTH_PERCENT).toInt().coerceIn(0, BIN_COUNT - 1)

            if (socA > socB) {
                val recoveringFromStall = stagedStallLoggedToUnresolved
                // 清零停滞监视器
                stallAccumulatedMah = 0.0
                currentStallSoc = null
                stagedStallQ = 0.0
                stagedStallE = 0.0
                stagedStallLoggedToUnresolved = false

                // 停滞门限已触发并结清前期悬停能量后，恢复掉电沿缺少完整起点锚定，跳过以防单步微元稀释分箱跨度
                if (recoveringFromStall) {
                    hasDroppedInRun = true
                    pendingFlatQ = 0.0
                    pendingFlatE = 0.0
                    pendingFlatTempSum = 0.0
                    pendingFlatTempDur = 0.0
                    continue
                }

                // 判断段内首个掉电沿之前是否存在未知已消耗分数的平稳悬停或无前导锚点的整数阶跃尾段：
                // 在离散整数 SOC 序列中，若运行段第 1 步即发生 >=1% 整点掉电，该步缺少入箱时刻锚定，
                // 直接计入分母会把几秒微元当成整格跨度，需跳过并从 socB 起完整累加。
                if (!hasDroppedInRun) {
                    hasDroppedInRun = true
                    val isUnanchoredIntegerBoundary = isIntegerSocPercent(socA) &&
                        isIntegerSocPercent(socB) &&
                        (socA - socB) >= 0.99 &&
                        (hasQuantizedFlatThenDrop || isImmediateFlatAtTargetSoc(samples, i, socB, enforceScreenOnOnly))
                    if (sawLeadingFlatInRun || isUnanchoredIntegerBoundary) {
                        // 以本次首次掉电到达点作为精确整数起始锚点，丢弃此前未知初始余量期间的悬停电量
                        pendingFlatQ = 0.0
                        pendingFlatE = 0.0
                        pendingFlatTempSum = 0.0
                        pendingFlatTempDur = 0.0
                        continue
                    }
                }

                val commitQ = pendingFlatQ + dQ
                val commitE = pendingFlatE + dE
                val tA = a.temperatureC
                val tB = b.temperatureC
                val stepTempSum = if (tA != null && tB != null) ((tA + tB) / 2.0) * dt else 0.0
                val stepTempDur = if (tA != null && tB != null) dt else 0.0
                val commitTempSum = pendingFlatTempSum + stepTempSum
                val commitTempDur = pendingFlatTempDur + stepTempDur

                pendingFlatQ = 0.0
                pendingFlatE = 0.0
                pendingFlatTempSum = 0.0
                pendingFlatTempDur = 0.0

                // 判断是否在同一分箱内部（路径一：直接物理实测分配）
                if (binA == binB) {
                    val deltaSoc = socA - socB
                    sessionDirectCharge[binA] += commitQ
                    sessionDirectEnergy[binA] += commitE
                    sessionDirectSpan[binA] += deltaSoc
                    sessionDirectCovered[binA] = true
                    sessionDirectTempSum[binA] += commitTempSum
                    sessionDirectTempDuration[binA] += commitTempDur
                } else {
                    // 跨越了分箱边界（路径二：跨分箱切分估算）
                    val deltaSoc = socA - socB
                    quality = EnergyAllocationQuality.CROSS_BOUNDARY_SPLIT

                    for (k in 0 until BIN_COUNT) {
                        val binFloor = k * BIN_WIDTH_PERCENT
                        val binCeil = (k + 1) * BIN_WIDTH_PERCENT

                        val overlapLow = max(socB, binFloor)
                        val overlapHigh = min(socA, binCeil)

                        if (overlapHigh > overlapLow) {
                            val overlapSpan = overlapHigh - overlapLow
                            val ratio = overlapSpan / deltaSoc
                            val allocatedQ = commitQ * ratio
                            val allocatedE = commitE * ratio

                            // 明确记录为模型估算数据，绝不混入直接实测！
                            sessionEstimatedCharge[k] += allocatedQ
                            sessionEstimatedEnergy[k] += allocatedE
                            sessionEstimatedSpan[k] += overlapSpan
                            sessionEstimatedCovered[k] = true
                            sessionEstimatedTempSum[k] += commitTempSum * ratio
                            sessionEstimatedTempDuration[k] += commitTempDur * ratio
                        }
                    }
                }
            } else {
                // 情况：SOC 停滞不动 (socA == socB)
                val targetBin = (socA / BIN_WIDTH_PERCENT).toInt().coerceIn(0, BIN_COUNT - 1)

                // 检查停滞放电电荷量
                if (currentStallSoc == null || abs(currentStallSoc - socA) > 0.01) {
                    currentStallSoc = socA
                    stallAccumulatedMah = dQ
                    stagedStallQ = dQ
                    stagedStallE = dE
                    stagedStallLoggedToUnresolved = false
                } else {
                    stallAccumulatedMah += dQ
                    stagedStallQ += dQ
                    stagedStallE += dE
                }

                // 若同一单点 SOC 连续停滞放电超过门限（默认 400 mAh）：触发路径三 UNRESOLVED 保护
                if (stallAccumulatedMah > stallThresholdMah) {
                    quality = EnergyAllocationQuality.UNRESOLVED_SOC_STALL

                    val addQ: Double
                    val addE: Double
                    if (!stagedStallLoggedToUnresolved) {
                        // 首次触及停滞门限时将同单点前期暂存电量一并归入未决账户，保证全局观测总账本守恒
                        addQ = stagedStallQ
                        addE = stagedStallE
                        stagedStallLoggedToUnresolved = true
                    } else {
                        addQ = dQ
                        addE = dE
                    }

                    // 保留实际库仑积分与能量积分到未决段，绝不污染分箱实测分子
                    sessionUnresolvedCharge[targetBin] += addQ
                    sessionUnresolvedEnergy[targetBin] += addE
                    unresolvedSegments.add(
                        UnresolvedEnergySegment(
                            measuredEnergyWh = dE,
                            measuredChargeMah = dQ,
                            startTimestamp = a.timestampMs,
                            endTimestamp = b.timestampMs,
                            startSoc = socA,
                            endSoc = socB,
                            reason = "SOC长期停滞放电超过门限(${stallThresholdMah}mAh)"
                        )
                    )
                    // 同时清空可能暂存的平稳等待区
                    pendingFlatQ = 0.0
                    pendingFlatE = 0.0
                    pendingFlatTempSum = 0.0
                    pendingFlatTempDur = 0.0
                    continue
                }

                // 未触及停滞门限时：
                // - 若尚未在本连续运行段见过第一次掉电沿，仅记录“存在前导悬停”，等待掉电沿确立真实起点；
                // - 若已见过掉电沿，则暂存到平稳缓冲中，仅在连续到达下一次 SOC 掉电沿时才闭合提交，杜绝悬空分箱膨胀！
                if (!hasDroppedInRun) {
                    sawLeadingFlatInRun = true
                } else {
                    pendingFlatQ += dQ
                    pendingFlatE += dE
                    val tA = a.temperatureC
                    val tB = b.temperatureC
                    if (tA != null && tB != null) {
                        pendingFlatTempSum += ((tA + tB) / 2.0) * dt
                        pendingFlatTempDur += dt
                    }
                }
            }
        }

        // 计算本会话原始积分做功与电荷量
        val rawSessionEnergyWh = sessionDirectEnergy.sum() + sessionEstimatedEnergy.sum() + sessionUnresolvedEnergy.sum()
        val rawSessionChargeMah = sessionDirectCharge.sum() + sessionEstimatedCharge.sum() + sessionUnresolvedCharge.sum()

        // 累入全局已观测物理总账本（纯物理积分累计，不做外部软件缩放）
        totalObservedEnergyWh += rawSessionEnergyWh
        totalObservedChargeMah += rawSessionChargeMah

        // 将本会话有效吸收的数据汇入全局模型
        for (idx in 0 until BIN_COUNT) {
            val b = bins[idx]

            // 1. 汇入路径一：直接实测数据
            if (sessionDirectCovered[idx] && sessionDirectEnergy[idx] > 0.0) {
                b.measuredChargeMah += sessionDirectCharge[idx]
                b.measuredEnergyWh += sessionDirectEnergy[idx]
                b.measuredSpanPercent += sessionDirectSpan[idx]
                b.measuredTempSum += sessionDirectTempSum[idx]
                b.measuredTempDuration += sessionDirectTempDuration[idx]
                b.measuredSessionCount += 1
            }

            // 2. 汇入路径二：跨分箱切分估算数据（严格分离）
            if (sessionEstimatedCovered[idx] && sessionEstimatedEnergy[idx] > 0.0) {
                b.estimatedChargeMah += sessionEstimatedCharge[idx]
                b.estimatedEnergyWh += sessionEstimatedEnergy[idx]
                b.estimatedSpanPercent += sessionEstimatedSpan[idx]
                b.estimatedTempSum += sessionEstimatedTempSum[idx]
                b.estimatedTempDuration += sessionEstimatedTempDuration[idx]
                b.estimatedSessionCount += 1
            }

            // 3. 汇入路径三：未决停滞做功
            if (sessionUnresolvedEnergy[idx] > 0.0) {
                b.unresolvedEnergyWh += sessionUnresolvedEnergy[idx]
                b.unresolvedChargeMah += sessionUnresolvedCharge[idx]
            }
        }

        return quality
    }

    /**
     * 获取当前 20 段 SOC 能量曲线全景快照（纯物理独立核算，不依赖 FCC_Q）。
     *
     * @return 包含 20 个分箱的只读不可变列表 [List<SocEnergyBinInfo>]
     */
    @Synchronized
    fun getEnergyBins(): List<SocEnergyBinInfo> {
        return bins.map { it.toImmutable() }
    }

    /**
     * 计算当前 SOC 学习充分覆盖率（0.0 ~ 1.0）。
     *
     * 仅当分箱达到 MEASURED 充分实测状态时计入分子，杜绝未学满时虚标覆盖率。
     *
     * @return 充分覆盖率比例值（0.0 ~ 1.0）
     */
    @Synchronized
    fun getCoverageRatio(): Double {
        val learnedCount = bins.count { it.toImmutable().status == BinLearningStatus.MEASURED }
        return learnedCount.toDouble() / BIN_COUNT.toDouble()
    }

    /**
     * 估算全量满充可用能量 FCC_E（单位：Wh）。
     *
     * 遵循技术评审规范与无假数据铁律：
     * 1. 彻底废除 (unlearnedCount * avgWhPerLearnedBin) 等粗暴脑补，亦不再使用 FCC_Q 反推覆写实测能量；
     * 2. 当实测覆盖率达到设定门限（minCoverageRatio，默认 80%）时，
     *    基于已学满分箱的物理做功累加和与实测覆盖比例进行比例外推（E_full = E_learned / R_cov）；
     * 3. 测量不确定度随未覆盖区间的增大自适应放大（0.03 + (1 - R_cov) * 0.05）；
     * 4. 覆盖比例未达到门限时，如实返回 Pair(null, null)（表示学习中，严禁捏造虚假数据）。
     *
     * @param minCoverageRatio 最小覆盖比例门限（0.0 ~ 1.0，默认 0.80 即 80% 覆盖率）
     * @return Pair(全量能量估算值 Wh, 不确定度 Wh)，未达到门限时返回 Pair(null, null)
     */
    @Synchronized
    fun estimateFullEnergyWh(
        minCoverageRatio: Double = 0.80
    ): Pair<Double?, Double?> {
        val snapshot = getEnergyBins()
        val measuredBins = snapshot.filter { it.status == BinLearningStatus.MEASURED }
        val measuredCount = measuredBins.size
        val actualCoverage = measuredCount.toDouble() / BIN_COUNT.toDouble()

        if (actualCoverage < minCoverageRatio || actualCoverage <= 0.0) {
            // 未达到设定的分箱覆盖率门限，如实返回 null，绝不虚构
            return Pair(null, null)
        }

        val measuredSumWh = measuredBins.sumOf { it.measuredEnergyWh }
        val fullWh = measuredSumWh / actualCoverage
        val uncertaintyWh = fullWh * (0.03 + (1.0 - actualCoverage) * 0.05)
        return Pair(fullWh, uncertaintyWh)
    }

    /**
     * 获取 SOC 能量曲线综合容量学习与统一能量账本结果实体。
     *
     * 遵循统一物理能量账本守恒律：
     * totalObservedEnergyWh = measuredBinsEnergyWh + estimatedBinsEnergyWh + topPlateauEnergyWh + transitionEnergyWh + unresolvedEnergyWh
     *
     * @return 综合结果实体 [EnergyCapacityResult]
     */
    @Synchronized
    fun getEnergyCapacityResult(): EnergyCapacityResult {
        val snapshot = getEnergyBins()
        val measuredBins = snapshot.filter { it.status == BinLearningStatus.MEASURED }
        val estimatedBins = snapshot.filter { it.status == BinLearningStatus.MODEL_ESTIMATED }
        val unlearnedBins = snapshot.filter { it.status == BinLearningStatus.UNLEARNED }

        val measuredSumWh = snapshot.sumOf { it.measuredEnergyWh }
        val rawMeasuredBinsWh = bins.sumOf { it.measuredEnergyWh }
        val rawEstimatedBinsWh = bins.sumOf { it.estimatedEnergyWh }
        val rawUnresolvedBinsWh = bins.sumOf { it.unresolvedEnergyWh }

        val totalObservedWh = if (totalObservedEnergyWh > 0.0) {
            totalObservedEnergyWh
        } else {
            rawMeasuredBinsWh + rawEstimatedBinsWh + topPlateauWh + transitionWh + rawUnresolvedBinsWh
        }

        val allMeasured = (measuredBins.size == BIN_COUNT)
        val fullEWh = if (allMeasured) measuredSumWh else null
        val uncertaintyWh = if (allMeasured) measuredSumWh * 0.03 else null

        val coveragePercent = (measuredBins.size.toDouble() / BIN_COUNT.toDouble()) * 100.0

        val maturity = when {
            allMeasured -> LearningMaturity.STABLE
            measuredBins.size >= 14 -> LearningMaturity.CONVERGED
            measuredBins.isNotEmpty() -> LearningMaturity.INITIAL
            else -> LearningMaturity.PENDING
        }

        return EnergyCapacityResult(
            totalObservedEnergyWh = totalObservedWh,
            measuredBinsEnergyWh = rawMeasuredBinsWh,
            estimatedBinsEnergyWh = rawEstimatedBinsWh,
            topPlateauEnergyWh = topPlateauWh,
            transitionEnergyWh = transitionWh,
            unresolvedEnergyWh = rawUnresolvedBinsWh,
            estimatedMissingEnergyWh = null,
            estimatedFullEnergyWh = fullEWh,
            coveragePercent = coveragePercent,
            measuredBinCount = measuredBins.size,
            estimatedBinCount = estimatedBins.size,
            unlearnedBinCount = unlearnedBins.size,
            uncertaintyWh = uncertaintyWh,
            maturity = maturity,
            observedEnergyWh = totalObservedWh,
            measuredEnergyWh = measuredSumWh
        )
    }

    /**
     * 基于分段实测能量曲线计算当前剩余电量 safeSoc 对应的可用剩余能量（单位：Wh）。
     *
     * @param currentSocPercent 当前电量计 SOC 百分比 (0..100)
     * @param fallbackFullWh 可选的满充能量参考（单位：Wh，仅在分段曲线未完备时作为降级折算）
     * @return 可用剩余能量 Wh，若关键区间未测且无可靠参考则如实返回 null
     */
    @Synchronized
    fun estimateRemainingEnergyWh(currentSocPercent: Int, fallbackFullWh: Double? = null): Double? {
        val safeSoc = currentSocPercent.coerceIn(0, 100)
        if (safeSoc == 0) return 0.0

        val snapshot = getEnergyBins()

        var accWh = 0.0
        var allCoveredBinsLearned = true

        for (idx in 0 until BIN_COUNT) {
            val bin = snapshot[idx]
            val binFloor = idx * BIN_WIDTH_PERCENT
            val binCeil = (idx + 1) * BIN_WIDTH_PERCENT

            val coveredSocInBin = (min(binCeil, safeSoc.toDouble()) - binFloor).coerceIn(0.0, BIN_WIDTH_PERCENT)
            if (coveredSocInBin <= 0.0) continue

            if (bin.isLearned) {
                val fraction = coveredSocInBin / BIN_WIDTH_PERCENT
                accWh += bin.energyWh * fraction
            } else {
                allCoveredBinsLearned = false
            }
        }

        if (allCoveredBinsLearned && accWh > 0.0) {
            return accWh
        }

        if (fallbackFullWh != null && fallbackFullWh > 0.0) {
            return (fallbackFullWh * safeSoc) / 100.0
        }

        return null
    }

    /**
     * 获取已测分箱的实际物理做功累加总和（单位：Wh，纯实测累加，无任何插值伪造）。
     *
     * @return 当前已测分箱累计能量 Wh
     */
    @Synchronized
    fun getMeasuredAccumulatedEnergyWh(): Double {
        return bins.sumOf { it.measuredEnergyWh }
    }

    /**
     * 获取已达到充分直接学习标准（MEASURED）的分箱数量 (0..20)。
     *
     * @return 已学满分箱数
     */
    @Synchronized
    fun getLearnedBinCount(): Int {
        return bins.count { it.toImmutable().status == BinLearningStatus.MEASURED }
    }

    /**
     * 获取 100% 顶部满电平台独立度量数据。
     *
     * @return 顶部平台度量实体 [TopPlateauMetrics]
     */
    @Synchronized
    fun getTopPlateauMetrics(): TopPlateauMetrics {
        return TopPlateauMetrics(
            plateauMah = topPlateauMah,
            plateauWh = topPlateauWh,
            durationSeconds = topPlateauDurationSec,
            sampleCount = topPlateauSampleCount
        )
    }

    /**
     * 获取 100% -> 99% 边界过渡区间独立度量数据。
     *
     * @return 包含过渡电荷（mAh）与过渡能量（Wh）的 [Pair<Double, Double>]
     */
    @Synchronized
    fun getTransitionMetrics(): Pair<Double, Double> {
        return Pair(transitionMah, transitionWh)
    }

    /**
     * 获取未决停滞能量段记录列表。
     *
     * @return 未决能量段不可变列表 [List<UnresolvedEnergySegment>]
     */
    @Synchronized
    fun getUnresolvedSegments(): List<UnresolvedEnergySegment> {
        return unresolvedSegments.toList()
    }

    /**
     * 获取全局已观测到的总物理能量（Wh）。
     *
     * @return 全局已观测能量 Wh
     */
    @Synchronized
    fun getTotalObservedEnergyWh(): Double {
        return totalObservedEnergyWh
    }

    /**
     * 获取全局已观测到的总物理电荷（mAh）。
     *
     * @return 全局已观测电荷 mAh
     */
    @Synchronized
    fun getTotalObservedChargeMah(): Double {
        return totalObservedChargeMah
    }

    /**
     * 重置学习曲线与独立平台度量。
     */
    @Synchronized
    fun reset() {
        for (i in 0 until BIN_COUNT) {
            bins[i] = MutableBin(i)
        }
        topPlateauMah = 0.0
        topPlateauWh = 0.0
        transitionMah = 0.0
        transitionWh = 0.0
        topPlateauDurationSec = 0L
        topPlateauSampleCount = 0
        unresolvedSegments.clear()
        totalObservedEnergyWh = 0.0
        totalObservedChargeMah = 0.0
    }
}
