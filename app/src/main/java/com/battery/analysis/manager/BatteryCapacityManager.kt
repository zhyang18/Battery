package com.battery.analysis.manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.battery.analysis.db.CapacityCandidateDbHelper
import com.battery.analysis.db.ChargingHistoryDbHelper
import com.battery.analysis.db.PowerUsageDbHelper
import com.battery.analysis.domain.capacity.estimator.ChargeCapacityEstimator
import com.battery.analysis.domain.capacity.estimator.DischargeCapacityEstimator
import com.battery.analysis.domain.capacity.estimator.SocEnergyCurveLearner as FccSocEnergyCurveLearner
import com.battery.analysis.domain.capacity.fusion.ChargeDischargeFusionEngine
import com.battery.analysis.domain.capacity.model.CapacityChannel
import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.ChargingStatus
import com.battery.analysis.domain.capacity.model.DataPurityCondition
import com.battery.analysis.domain.capacity.model.DischargeEvidenceSource
import com.battery.analysis.domain.capacity.model.EnergyReferenceProtocol
import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.domain.capacity.model.FccCandidateSample
import com.battery.analysis.domain.capacity.model.FccUnifiedEstimate
import com.battery.analysis.domain.capacity.model.LearningMaturity
import com.battery.analysis.domain.capacity.model.StartDischargeCondition
import com.battery.analysis.domain.capacity.model.StartDischargePolicy
import com.battery.analysis.domain.estimator.IntegrablePoint
import com.battery.analysis.model.CandidateSessionType
import com.battery.analysis.model.CapacityCandidate
import com.battery.analysis.model.CapacityEstimateResult
import com.battery.analysis.model.CapacitySourceTier
import com.battery.analysis.model.EnergySourceTier
import com.battery.analysis.model.ChargingHistoryRecord
import com.battery.analysis.model.DischargeDataProvenance
import com.battery.analysis.model.MaturityLevel
import com.battery.analysis.model.PowerDischargePoint
import com.battery.analysis.model.PowerUsageRecord
import com.battery.analysis.util.BatteryUnitNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.abs

/**
 * 电池容量与满充自学习全生命周期业务管理中枢（BatteryCapacityManager）。
 *
 * 核心职能：
 * 1. 协调底层硬件源能力探测与历史候选样本数据库；
 * 2. 监听充电与放电会话归档，提取真实采样点序列进行严格梯形微积分，生成并持久化候选样本；
 * 3. 采用充放电双向鲁棒融合引擎 [ChargeDischargeFusionEngine] 执行加权融合，实时刷新容量与健康度状态；
 * 4. 暴露响应式 [StateFlow] 驱动 UI 呈现，全流程杜绝假数据与循环校准。
 *
 * @param context 应用程序上下文
 */
class BatteryCapacityManager private constructor(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val candidateDbHelper = CapacityCandidateDbHelper.getInstance(context)
    private val estimateMutex = Mutex()

    /** 20 段 SOC 能量曲线纯领域学习器实例 */
    val socEnergyCurveLearner = FccSocEnergyCurveLearner()

    private val _unifiedCapacityState = MutableStateFlow<FccUnifiedEstimate?>(null)
    /**
     * 响应式 FCC 充放电双向容量学习与 SOH 估算全景统一输出流。
     */
    val unifiedCapacityState: StateFlow<FccUnifiedEstimate?> = _unifiedCapacityState.asStateFlow()

    private val _capacityState = MutableStateFlow<CapacityEstimateResult?>(null)
    /**
     * 响应式容量估算与自学习全景结果状态流（兼容历史 UI 观察）。
     */
    val capacityState: StateFlow<CapacityEstimateResult?> = _capacityState.asStateFlow()

    /**
     * 获取当前预测（亮屏、息屏、全局续航及放电速率推算）所基于的满电容量与能量（单位：Wh 与 mAh）。
     * 遵循底层物理优先级逻辑：
     * 1. 优先采用算法自学习的预估满电容量（Full Charge Capacity FCC 与 Full Energy Wh）；
     * 2. 若自学习模型尚未就绪（如数据不足、初始化中或未获取），如实降级返回系统底层设备物理基准容量。
     * 若均无法获取则如实返回 null，忠实反映系统真实状态。
     *
     * @param fallbackCapacityWh 降级备选总能量（单位：Wh，若不可用传入 null）
     * @param fallbackCapacityMah 降级备选总电荷量（单位：mAh，若不可用传入 null）
     * @return 包含预测物理能量与电荷量的配对实体 [Pair]，若均不可用返回 Pair(null, null)
     */
    fun getPredictedFullCapacityWithFallback(
        fallbackCapacityWh: Float? = null,
        fallbackCapacityMah: Float? = null
    ): Pair<Float?, Float?> {
        val estimate = _capacityState.value
        if (estimate != null && estimate.hasValidCapacity()) {
            val mah = estimate.fullChargeCapacityMah?.toFloat()
            val wh = (estimate.fullEnergyWh ?: mah?.let { (it * com.battery.analysis.util.BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS.toDouble()) / 1000.0 })?.toFloat()
            if (wh != null && wh > 0f) {
                return Pair(wh, mah)
            }
        }
        val safeWh = fallbackCapacityWh?.takeIf { it > 0f }
        val safeMah = fallbackCapacityMah?.takeIf { it > 0f }
            ?: safeWh?.let { (it * 1000f) / com.battery.analysis.util.BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }
        val derivedWh = safeWh ?: safeMah?.let { (it * com.battery.analysis.util.BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS) / 1000f }
        return Pair(derivedWh, safeMah)
    }

    companion object {
        const val PREFS_NAME = "capacity_prefs"
        const val PREF_KEY_EFFECTIVE_SOC_THRESHOLD = "pref_capacity_effective_soc_threshold"
        const val DEFAULT_EFFECTIVE_SOC_THRESHOLD: Int = 15

        /** 容量自学习有效历史数据条数限制持久化键（默认最新 10 条，0 为全部） */
        const val PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT = "pref_capacity_effective_sample_count"
        const val DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT: Int = 10

        /** 放电起始 SOC 政策与门限持久化键 */
        const val PREF_KEY_START_DISCHARGE_POLICY = "pref_key_start_discharge_policy"
        const val PREF_KEY_START_DISCHARGE_MIN_SOC = "pref_key_start_discharge_min_soc"

                /** 放电数据纯度（实测覆盖率）持久化键 */
        const val PREF_KEY_DATA_PURITY_MIN_COVERAGE = "pref_key_data_purity_min_coverage"
        const val PREF_KEY_DATA_PURITY_REJECT_POOR = "pref_key_data_purity_reject_poor"

        /** 20 段 SOC 能量曲线全量能量推算覆盖率门限持久化键（默认 80%） */
        const val PREF_KEY_ENERGY_CURVE_COVERAGE_THRESHOLD = "pref_key_energy_curve_coverage_threshold"
        const val DEFAULT_ENERGY_CURVE_COVERAGE_THRESHOLD: Int = 80

        /** FCC-v2.0 升级后一次性默认筛选参数迁移标记 */
        private const val PREF_KEY_FCC_V2_DEFAULTS_MIGRATED = "pref_fcc_v2_defaults_migrated"

        /** 纳入满充容量自学习样本池的最小物理入库门限（10%） */
        private const val MIN_SOC_SPAN_THRESHOLD: Int = 10

        /** 默认锂电池放电标称平台中位电压（单位：V） */
        private const val NOMINAL_VOLTAGE_VOLTS: Double = 3.85

        /** 当前容量自学习算法核心版本（FCC-v2.1：积分守恒存储抽稀、平段闭环能量对齐及历史波峰失真隔离） */
        const val CURRENT_DISCHARGE_ALGO_VERSION: String = "FCC-v2.1"

        /** 当前候选样本结构模式版本（v9：恢复严格 60s/0.40W/2% 抗污染门限，对齐能量曲线与主通道跨度口径） */
        private const val CURRENT_CANDIDATE_SCHEMA_VERSION: Int = 9

        /**
         * 基于物理能量比对客观识别放电轨迹是否曾受旧版“波峰优先”存储抽稀污染。
         * 当抽稀点集达到千点规模且保留了写入前 1Hz 实时亮屏累加能量 [recordScreenOnEnergyWh] 时，
         * 若轨迹按亮屏区间积分超出真实 1Hz 值 20% 以上，则实证该记录存在波峰偏倚失真。
         *
         * @param recordScreenOnEnergyWh 记录写入时 1Hz 实时物理累加器得到的亮屏总能耗（Wh）
         * @param pointsCount 轨迹点总数
         * @param samples 领域物理采样序列
         * @return 若实证存在波峰抽稀失真返回 true，否则返回 false
         */
        internal fun isPeakDownsampledDistorted(
            recordScreenOnEnergyWh: Float,
            pointsCount: Int,
            samples: List<CapacitySample>
        ): Boolean {
            if (pointsCount < 2 || recordScreenOnEnergyWh <= 0.3f || samples.size < 2) return false
            var screenOnWh = 0.0
            for (i in 0 until samples.size - 1) {
                val a = samples[i]
                val b = samples[i + 1]
                if (!a.isScreenOn || !b.isScreenOn) continue
                val dtSec = (b.timestampMs - a.timestampMs) / 1000.0
                if (dtSec <= 0.0 || dtSec > 60.0) continue
                val iA = a.currentAmp ?: continue
                val iB = b.currentAmp ?: continue
                if (iA <= 0.0 && iB <= 0.0) continue
                val vA = a.voltageVolt ?: 0.0
                val vB = b.voltageVolt ?: 0.0
                val avgI = (kotlin.math.max(0.0, iA) + kotlin.math.max(0.0, iB)) / 2.0
                val dE = if (vA > 0.0 && vB > 0.0) {
                    ((vA * kotlin.math.max(0.0, iA) + vB * kotlin.math.max(0.0, iB)) / 2.0) * (dtSec / 3600.0)
                } else if (vA > 0.0) {
                    (vA * avgI) * (dtSec / 3600.0)
                } else if (vB > 0.0) {
                    (vB * avgI) * (dtSec / 3600.0)
                } else 0.0
                screenOnWh += dE
            }
            return screenOnWh > recordScreenOnEnergyWh * 1.20
        }

        /**
         * 将放电原始采样轨迹点统一转换为纯物理领域样本序列 [List<CapacitySample>]。
         *
         * 严格遵循零伪造物理真值原则：
         * - 明确隔离并拒收 [DischargeDataProvenance.LEGACY_ESTIMATED_POWER] 与 [DischargeDataProvenance.STANDBY_COMPENSATED_POWER]；
         * - 严禁使用 powerWatts / voltageVolts 反推估算电流；
         * - 同步保留每个采样点真实的硬件库仑计 [chargeCounterUah]，以支持轨道 A 全周期硬件差分学习。
         *
         * @param points 放电轨迹采样点列表
         * @return 转换后的领域物理采样序列 [List<CapacitySample>]
         */
        internal fun toCapacitySamples(points: List<PowerDischargePoint>): List<CapacitySample> {
            return points.map { pt ->
                val isSyntheticOrLegacy = pt.provenance == DischargeDataProvenance.LEGACY_ESTIMATED_POWER ||
                    pt.provenance == DischargeDataProvenance.STANDBY_COMPENSATED_POWER

                val currentAmp = if (isSyntheticOrLegacy) {
                    null
                } else {
                    when {
                        pt.dischargeCurrentMa != null && pt.dischargeCurrentMa.isFinite() && pt.dischargeCurrentMa > 0.0 -> {
                            pt.dischargeCurrentMa / 1000.0
                        }
                        pt.batteryCurrentUa != null && pt.batteryCurrentUa != 0 -> {
                            val normMa = BatteryUnitNormalizer.normalizeCurrentMa(
                                pt.batteryCurrentUa.toLong(),
                                isCharging = false
                            )
                            if (normMa > 0f) (normMa / 1000.0).toDouble() else null
                        }
                        else -> null
                    }
                }

                CapacitySample(
                    timestampMs = pt.timestamp,
                    socFraction = pt.batteryLevel / 100.0,
                    currentAmp = currentAmp,
                    voltageVolt = pt.voltageVolts.toDouble().takeIf { it > 0.0 },
                    temperatureC = pt.temperature.toDouble(),
                    isScreenOn = pt.isScreenOn,
                    chargingStatus = ChargingStatus.DISCHARGING,
                    chargeCounterUah = pt.chargeCounterUah
                )
            }
        }

        /**
         * 基于历史放电记录与当前在途全分辨率采样序列重构 20 段 SOC 能量曲线学习器。
         *
         * 遵循物理独立学习、零假数据及在途闭环实时吸收原则：
         * 1. 先重置目标学习器内存状态，彻底消除重复累计；
         * 2. 吸收所有未被质检排除且已完结的历史放电记录；
         * 3. 当设备当前处于非充电放电状态且在途会话未重复入账时，优先吸收未抽稀的在途全分辨率采样
         *    （若内存采样不可用且存在未排除进行中草稿则回退草稿轨迹），由学习器自动隔离平台期、息屏区间与未闭合掉电悬停。
         *
         * @param learner 目标 20 段 SOC 能量曲线学习器实例
         * @param records 本地持久化放电记录列表
         * @param excludedIds 已被排除的异常放电候选记录 ID 集合
         * @param inFlightSamples 当前在途全分辨率物理放电采样点列表
         * @param isCurrentlyCharging 当前系统是否处于充电状态
         * @param activeSessionId 当前在途放电会话起始时间戳 ID（未记录时 <= 0L）
         */
        internal fun rebuildSocEnergyCurveFromSources(
            learner: FccSocEnergyCurveLearner,
            records: List<PowerUsageRecord>,
            excludedIds: Set<Long>,
            inFlightSamples: List<PowerDischargePoint>,
            isCurrentlyCharging: Boolean,
            activeSessionId: Long,
            minSpanPercent: Int = MIN_SOC_SPAN_THRESHOLD,
            maxHistoryRecords: Int = 0,
            minCoveragePercent: Double = 0.0,
            startCondition: StartDischargeCondition? = null,
            candidateById: Map<Long, CapacityCandidate> = emptyMap()
        ) {
            learner.reset()
            val completedIds = HashSet<Long>()
            val completedRanges = ArrayList<LongRange>()
            val sortedRecords = records.sortedByDescending { it.id }
            var absorbedHistoryCount = 0

            for (record in sortedRecords) {
                if (!record.isCompleted) continue
                completedIds.add(record.id)
                if (record.id in excludedIds) continue
                if (maxHistoryRecords > 0 && absorbedHistoryCount >= maxHistoryRecords) continue

                val startSocLvl = record.getStartBatteryLevel()
                val endSocLvl = record.levelPercent
                val span = abs(startSocLvl - endSocLvl)

                val candidate = candidateById[record.id]
                if (candidate != null) {
                    if (candidate.isExcluded) continue
                    if (candidate.socSpanPercent < minSpanPercent) continue
                    if (candidate.qualityScore * 100.0 < minCoveragePercent) continue
                    if (startCondition != null && !startCondition.isSatisfied(candidate.startSoc)) continue
                } else {
                    if (span < minSpanPercent) continue
                    if (startCondition != null && !startCondition.isSatisfied(startSocLvl)) continue
                }

                val trendPoints = record.parseTrendPointsList()
                if (trendPoints.size < 2) continue

                val samples = toCapacitySamples(trendPoints)
                val screenOnPhysicalCount = samples.count { it.isScreenOn && it.currentAmp != null && it.currentAmp > 0.0 }
                if (screenOnPhysicalCount < 2) continue
                if (isPeakDownsampledDistorted(record.screenOnEnergyWh, trendPoints.size, samples)) continue

                completedRanges.add(trendPoints.first().timestamp..trendPoints.last().timestamp)
                learner.absorbDischargeSession(samples)
                absorbedHistoryCount++
            }

            if (isCurrentlyCharging) return

            val runningDraft = records.firstOrNull { !it.isCompleted }
            val effectiveSessionId = if (activeSessionId > 0L) activeSessionId else (runningDraft?.id ?: 0L)
            if (effectiveSessionId > 0L && (effectiveSessionId in completedIds || effectiveSessionId in excludedIds)) {
                return
            }

            if (inFlightSamples.size >= 2) {
                val alignedInFlight = inFlightSamples
                    .filter { effectiveSessionId <= 0L || it.timestamp >= effectiveSessionId - 5_000L }
                    .sortedBy { it.timestamp }
                if (alignedInFlight.size >= 2) {
                    val inFlightSpan = abs(alignedInFlight.first().batteryLevel - alignedInFlight.last().batteryLevel)
                    val isAlreadyCovered = effectiveSessionId <= 0L && completedRanges.any { range ->
                        alignedInFlight.first().timestamp in range && alignedInFlight.last().timestamp in range
                    }
                    if (!isAlreadyCovered && inFlightSpan >= minSpanPercent) {
                        val samples = toCapacitySamples(alignedInFlight)
                        val screenOnPhysicalCount = samples.count { it.isScreenOn && it.currentAmp != null && it.currentAmp > 0.0 }
                        if (screenOnPhysicalCount >= 2) {
                            learner.absorbDischargeSession(samples)
                        }
                    }
                }
                return
            }

            if (runningDraft != null && runningDraft.id !in excludedIds) {
                val draftPoints = runningDraft.parseTrendPointsList()
                if (draftPoints.size >= 2) {
                    val samples = toCapacitySamples(draftPoints)
                    val screenOnPhysicalCount = samples.count { it.isScreenOn && it.currentAmp != null && it.currentAmp > 0.0 }
                    if (screenOnPhysicalCount >= 2 && !isPeakDownsampledDistorted(runningDraft.screenOnEnergyWh, draftPoints.size, samples)) {
                        learner.absorbDischargeSession(samples)
                    }
                }
            }
        }

        /**
         * 按照工业级可信度分级策略确定最终有效 FCC 基准、来源层级与成熟度等级。
         * 当放电通道暂为 0 条样本但充电通道已充分收敛（>= 3 条且累计跨度 >= 80%）时，
         * 优先采用充电通道自学习容量，不被 sysfs charge_full 静态/未标定节点反超覆盖。
         *
         * @param unifiedEstimate 双向融合统一容量评估结果 [FccUnifiedEstimate]
         * @param hardwareFccMah 底层硬件直读电量计满充容量（mAh，可空）
         * @param designCapMah 出厂设计标称容量（mAh，可空）
         * @return 三元组 (有效满充容量 mAh, 数据来源层级, 成熟度等级)
         */
        internal fun resolveEffectiveCapacityEstimate(
            unifiedEstimate: FccUnifiedEstimate,
            hardwareFccMah: Float?,
            designCapMah: Double?
        ): Triple<Double?, CapacitySourceTier, MaturityLevel> {
            val isHardwareFccPlausible = hardwareFccMah?.let { hwFcc ->
                if (hwFcc <= 0f) false
                else if (designCapMah != null && designCapMah > 0.0) {
                    // 与设计容量对比，必须处于合理物理区间（65% ~ 150%），排除单电芯上报（如 50%）或越界非法大值
                    val ratio = hwFcc / designCapMah
                    ratio in 0.65..1.50
                } else {
                    hwFcc in 1000f..15000f
                }
            } ?: false

            val isModelConverged = unifiedEstimate.maturity == LearningMaturity.CONVERGED ||
                    unifiedEstimate.maturity == LearningMaturity.STABLE
            val isChargeOnlySufficient = (unifiedEstimate.dischargeChannel?.sampleCount ?: 0) == 0 &&
                    (unifiedEstimate.chargeChannel?.sampleCount ?: 0) >= 3 &&
                    (unifiedEstimate.chargeChannel?.totalSocSpan ?: 0.0) >= 0.80

            return when {
                // 分支 1：多次充放电会话自学习达到高置信度收敛，实测微积分结果优先
                isModelConverged && unifiedEstimate.fccQMah != null && unifiedEstimate.fccQMah > 0.0 -> {
                    Triple(
                        unifiedEstimate.fccQMah,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        if (unifiedEstimate.maturity == LearningMaturity.STABLE) MaturityLevel.STABLE_TRACKING else MaturityLevel.CONVERGED
                    )
                }
                // 分支 2：充放双通道出现分歧时，按仲裁引擎回退较充分通道并标记待核查
                unifiedEstimate.maturity == LearningMaturity.DISAGREEMENT &&
                        unifiedEstimate.fccQMah != null && unifiedEstimate.fccQMah > 0.0 -> {
                    Triple(
                        unifiedEstimate.fccQMah,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        MaturityLevel.INITIAL_OBSERVATION
                    )
                }
                // 分支 3：放电通道暂无可用样本，但充电通道已积累足够样本，优先采纳充电学习容量待放电交叉校验
                isChargeOnlySufficient && unifiedEstimate.fccQMah != null && unifiedEstimate.fccQMah > 0.0 -> {
                    Triple(
                        unifiedEstimate.fccQMah,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        MaturityLevel.INITIAL_OBSERVATION
                    )
                }
                // 分支 4：硬件具备合理且经过物理区间校验的直读电量计 FCC
                isHardwareFccPlausible && hardwareFccMah != null -> {
                    Triple(
                        hardwareFccMah.toDouble(),
                        CapacitySourceTier.HARDWARE_VERIFIED,
                        MaturityLevel.CONVERGED
                    )
                }
                // 分支 5：自学习初步观察阶段（1~2 次样本）
                unifiedEstimate.fccQMah != null && unifiedEstimate.fccQMah > 0.0 -> {
                    Triple(
                        unifiedEstimate.fccQMah,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        if (unifiedEstimate.maturity == LearningMaturity.INITIAL) MaturityLevel.INITIAL_OBSERVATION else MaturityLevel.PENDING
                    )
                }
                // 分支 6：出厂设计规格底线参考
                designCapMah != null && designCapMah > 0.0 -> {
                    Triple(
                        designCapMah,
                        CapacitySourceTier.DESIGN_SPEC_PROFILE,
                        MaturityLevel.PENDING
                    )
                }
                // 均不可用时忠实返回 null
                else -> {
                    Triple(null, CapacitySourceTier.DESIGN_SPEC_PROFILE, MaturityLevel.PENDING)
                }
            }
        }

        @Volatile
        private var instance: BatteryCapacityManager? = null

        /**
         * 获取 BatteryCapacityManager 单例。
         *
         * @param context 应用程序上下文
         * @return [BatteryCapacityManager] 业务单例
         */
        fun getInstance(context: Context): BatteryCapacityManager {
            return instance ?: synchronized(this) {
                instance ?: BatteryCapacityManager(context.applicationContext).also { instance = it }
            }
        }
    }

    init {
        // 先迁移升级为 FCC-v2.0 默认推荐筛选条件，再在后台按顺序同步重算历史记录并刷新状态流（杜绝并发竞态读取未迁移样本）
        migrateV2FilterDefaultsIfNeeded()
        syncHistoricalRecordsIfNeeded()
    }

    /**
     * 仅在升级至 FCC-v2.0 后首次初始化时，一次性迁移推荐的默认筛选参数：
     * 跨度门限 > 15%、最近 10 条、数据纯度 >= 80%、起始电量任意起步（ANY_SOC）。
     */
    private fun migrateV2FilterDefaultsIfNeeded() {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(PREF_KEY_FCC_V2_DEFAULTS_MIGRATED, false)) return
        sp.edit()
            .putInt(PREF_KEY_EFFECTIVE_SOC_THRESHOLD, DEFAULT_EFFECTIVE_SOC_THRESHOLD)
            .putInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT)
            .putFloat(PREF_KEY_DATA_PURITY_MIN_COVERAGE, DataPurityCondition.DEFAULT_MIN_MEASURED_COVERAGE_PERCENT.toFloat())
            .putString(PREF_KEY_START_DISCHARGE_POLICY, StartDischargePolicy.ANY_SOC.name)
            .putBoolean(PREF_KEY_FCC_V2_DEFAULTS_MIGRATED, true)
            .apply()
    }

    /**
     * 获取当前配置的有效自学习数据电量跨度门限百分比（默认 15%）。
     */
    fun getEffectiveSocSpanThreshold(): Int {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getInt(PREF_KEY_EFFECTIVE_SOC_THRESHOLD, DEFAULT_EFFECTIVE_SOC_THRESHOLD)
    }

    /**
     * 设置有效自学习数据电量跨度门限百分比，并立即持久化触发模型重新计算。
     *
     * @param thresholdPercent 有效门限百分比（10 至 100）
     */
    fun setEffectiveSocSpanThreshold(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(10, 100)
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit().putInt(PREF_KEY_EFFECTIVE_SOC_THRESHOLD, clamped).apply()
        refreshEstimateAsync()
    }

    /**
     * 获取当前配置的容量自学习有效数据条数时效窗口（默认 10 条，0 为全部）。
     */
    fun getEffectiveSampleCountLimit(): Int {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT)
    }

    /**
     * 设置容量自学习有效数据条数时效窗口（0 为全部，其余为正整数如 3, 5, 10, 15, 20, 30），
     * 并立即持久化触发模型重新计算。
     *
     * @param limit 目标条数
     */
    fun setEffectiveSampleCountLimit(limit: Int) {
        val safeVal = if (limit <= 0) 0 else limit
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit().putInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, safeVal).apply()
        refreshEstimateAsync()
    }

    /**
     * 获取当前配置的放电样本起始 SOC 政策条件（默认任意电量起步 ANY_SOC）。
     *
     * @return 当前生效的起始电量条件 [StartDischargeCondition]
     */
    fun getStartDischargeCondition(): StartDischargeCondition {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val policyName = sp.getString(PREF_KEY_START_DISCHARGE_POLICY, StartDischargePolicy.ANY_SOC.name)
        val policy = try {
            StartDischargePolicy.valueOf(policyName ?: StartDischargePolicy.ANY_SOC.name)
        } catch (e: Exception) {
            StartDischargePolicy.ANY_SOC
        }
        val minStartSoc = sp.getInt(PREF_KEY_START_DISCHARGE_MIN_SOC, StartDischargeCondition.DEFAULT_MIN_START_SOC_PERCENT)
        return StartDischargeCondition(policy = policy, minStartSocPercent = minStartSoc)
    }

    /**
     * 设置放电样本起始 SOC 政策条件，并立即持久化触发模型重算。
     */
    fun setStartDischargeCondition(condition: StartDischargeCondition) {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit()
            .putString(PREF_KEY_START_DISCHARGE_POLICY, condition.policy.name)
            .putInt(PREF_KEY_START_DISCHARGE_MIN_SOC, condition.minStartSocPercent)
            .apply()
        refreshEstimateAsync()
    }

    /**
     * 获取当前配置的放电样本数据纯度条件（默认分箱实测覆盖率 ≥80%）。
     */
    fun getDataPurityCondition(): DataPurityCondition {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val minCoverage = sp.getFloat(PREF_KEY_DATA_PURITY_MIN_COVERAGE, DataPurityCondition.DEFAULT_MIN_MEASURED_COVERAGE_PERCENT.toFloat()).toDouble()
        val rejectPoor = sp.getBoolean(PREF_KEY_DATA_PURITY_REJECT_POOR, true)
        return DataPurityCondition(minMeasuredCoveragePercent = minCoverage, rejectPoorQuality = rejectPoor)
    }

    /**
     * 设置放电样本数据纯度条件，并立即持久化触发模型重算。
     */
    fun setDataPurityCondition(condition: DataPurityCondition) {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit()
            .putFloat(PREF_KEY_DATA_PURITY_MIN_COVERAGE, condition.minMeasuredCoveragePercent.toFloat())
            .putBoolean(PREF_KEY_DATA_PURITY_REJECT_POOR, condition.rejectPoorQuality)
            .apply()
        refreshEstimateAsync()
    }

    /**
     * 获取依据当前用户设置构建的标准参考工况实验协议实体。
     *
     * @return 当前生效的工况实验协议实体 [EnergyReferenceProtocol]
     */
    fun getEffectiveReferenceProtocol(): EnergyReferenceProtocol {
        return EnergyReferenceProtocol(
            protocolVersion = "ERP-v1.0",
            startSocCondition = getStartDischargeCondition(),
            dataPurityCondition = getDataPurityCondition()
        )
    }

    /**
     * 获取当前配置的 20 段 SOC 能量曲线全量能量推算覆盖率门限百分比（默认 80%）。
     *
     * @return 覆盖率门限百分比整数值（如 70, 80, 85, 90, 100）
     */
    fun getEnergyCurveCoverageThreshold(): Int {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getInt(PREF_KEY_ENERGY_CURVE_COVERAGE_THRESHOLD, DEFAULT_ENERGY_CURVE_COVERAGE_THRESHOLD)
    }

    /**
     * 设置 20 段 SOC 能量曲线全量能量推算覆盖率门限百分比，并持久化触发模型重算。
     *
     * @param thresholdPercent 覆盖率门限百分比（例如 80）
     */
    fun setEnergyCurveCoverageThreshold(thresholdPercent: Int) {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit().putInt(PREF_KEY_ENERGY_CURVE_COVERAGE_THRESHOLD, thresholdPercent).apply()
        refreshEstimateAsync()
    }

    /**
     * 判断放电采样序列是否至少具备一种可审计的物理数据源（连续物理电流或硬件库仑计读数）。
     *
     * @param samples 领域物理采样序列
     * @return 若具备有效物理信号返回 true，若全为空数据或纯粹旧估算数据则返回 false
     */
    private fun hasUsableDischargeTelemetry(samples: List<CapacitySample>): Boolean {
        val physicalCurrentCount = samples.count { it.currentAmp != null && it.currentAmp > 0.0 }
        val validCounterCount = samples.count { (it.chargeCounterUah ?: 0L) > 0L }
        return physicalCurrentCount >= 2 || validCounterCount >= 2
    }

    /**
     * 对单次放电记录及其原始/存储采样点执行双轨物理评估与历史波峰抽稀失真隔离审计，生成最终持久化候选实体。
     *
     * @param record 源放电记录 [PowerUsageRecord]
     * @param points 实际用于评估的采样轨迹点列表
     * @param samples 转换后的领域物理采样序列
     * @param isDualCell 是否启用串联双电芯校准
     * @return 经完整审计后的候选样本实体 [CapacityCandidate]
     */
    private fun buildAuditedDischargeCandidate(
        record: PowerUsageRecord,
        points: List<PowerDischargePoint>,
        samples: List<CapacitySample>,
        isDualCell: Boolean
    ): CapacityCandidate {
        val startSoc = record.getStartBatteryLevel() / 100.0
        val endSoc = record.levelPercent / 100.0
        val candidateSample = DischargeCapacityEstimator.buildCandidate(
            sessionId = record.id.toString(),
            samples = samples,
            startSoc = startSoc,
            endSoc = endSoc,
            isDualCell = isDualCell
        )
        val distorted = candidateSample.evidenceSource != DischargeEvidenceSource.HARDWARE_COUNTER &&
            isPeakDownsampledDistorted(record.screenOnEnergyWh, points.size, samples)

        val base = toDischargeCapacityCandidate(record, points, candidateSample)
        return if (distorted) {
            base.copy(
                isExcluded = true,
                exclusionReason = "历史轨迹经波峰抽稀失真且缺少硬件库仑计基准"
            )
        } else {
            base
        }
    }

    /**
     * 从领域评估生成的 [FccCandidateSample] 统一构造可持久化的 [CapacityCandidate] 数据库实体。
     *
     * @param record 源放电记录 [PowerUsageRecord]
     * @param points 实际用于评估的原始或历史采样轨迹点列表
     * @param candidateSample 领域估计器产出的候选样本结果 [FccCandidateSample]
     * @return 标准化数据库持久化实体 [CapacityCandidate]
     */
    private fun toDischargeCapacityCandidate(
        record: PowerUsageRecord,
        points: List<PowerDischargePoint>,
        candidateSample: FccCandidateSample
    ): CapacityCandidate {
        return CapacityCandidate(
            id = record.id,
            sessionType = CandidateSessionType.DISCHARGE,
            startSoc = Math.round(candidateSample.startSoc * 100.0).toInt(),
            endSoc = Math.round(candidateSample.endSoc * 100.0).toInt(),
            socSpanPercent = Math.round(candidateSample.deltaSoc * 100.0).toInt(),
            netBatteryChargeMah = candidateSample.chargeMah,
            fccObservedMah = candidateSample.fccObservedMah,
            startTimestamp = points.first().timestamp,
            endTimestamp = points.last().timestamp,
            durationMs = (points.last().timestamp - points.first().timestamp).coerceAtLeast(0L),
            avgTemperatureCelsius = candidateSample.avgTemperatureC?.toFloat() ?: record.temperature,
            maxTemperatureCelsius = candidateSample.maxTemperatureC?.toFloat() ?: record.temperature,
            sampleCount = points.size,
            qualityScore = candidateSample.coverageRatio,
            isExcluded = candidateSample.isExcluded,
            exclusionReason = candidateSample.exclusionReason,
            energyWh = candidateSample.energyWh,
            avgVoltageVolts = candidateSample.avgVoltageVolts?.toFloat() ?: record.voltageVolts,
            plateauMah = candidateSample.topPlateau?.plateauMah ?: 0.0,
            plateauWh = candidateSample.topPlateau?.plateauWh ?: 0.0,
            transitionMah = candidateSample.topPlateau?.transitionMah ?: 0.0,
            transitionWh = candidateSample.topPlateau?.transitionWh ?: 0.0,
            plateauDurationSec = candidateSample.topPlateau?.durationSeconds ?: 0L,
            plateauSampleCount = candidateSample.topPlateau?.sampleCount ?: 0,
            effectiveStartTimestamp = points.firstOrNull()?.timestamp ?: 0L,
            effectiveEndTimestamp = points.lastOrNull()?.timestamp ?: 0L,
            counterConsistency = candidateSample.counterConsistency.name,
            algorithmVersion = CURRENT_DISCHARGE_ALGO_VERSION,
            dataSchemaVersion = CURRENT_CANDIDATE_SCHEMA_VERSION,
            dischargeEvidenceSource = candidateSample.evidenceSource.name
        )
    }

    /**
     * 从本地历史放电记录与当前在途全分辨率放电采样中重构 20 段 SOC 能量曲线自学习器。
     *
     * 遵循物理独立学习与纯亮屏真实采样铁律：
     * 1. 先在外部收集数据库记录与在途采样快照，再对学习器加锁重置与写入，杜绝跨单例锁嵌套；
     * 2. 严格排除已标记异常或实证受老版“波峰优先”抽稀破坏的失真记录；
     * 3. 同时吸收已完结历史记录与当前进行中的全分辨率在途放电序列（未闭合掉电悬停与息屏间隔由 [SocEnergyCurveLearner] 隔离）。
     *
     * @param candidates 可选的候选样本集，用于跳过已被排除（isExcluded）的失真或缺陷记录
     */
    fun rebuildSocEnergyCurveLearner(candidates: List<CapacityCandidate>? = null) {
        val excludedIds = candidates
            ?.filter { it.sessionType == CandidateSessionType.DISCHARGE && it.isExcluded }
            ?.map { it.id }
            ?.toSet() ?: emptySet()

        val allRecords = PowerUsageDbHelper.getInstance(context).getAllRecords()
        val powerManager = PowerUsageManager.getInstance(context)
        val isCharging = powerManager.isDeviceCharging()
        val activeSessionId = powerManager.getLastUnplugTime()
        val inFlightSamples = if (!isCharging) powerManager.getDischargeRealtimeSamples() else emptyList()

        val threshold = getEffectiveSocSpanThreshold()
        val countLimit = getEffectiveSampleCountLimit()
        val startCondition = getStartDischargeCondition()
        val purityCondition = getDataPurityCondition()
        val candidateById = (candidates ?: emptyList()).associateBy { it.id }

        synchronized(socEnergyCurveLearner) {
            rebuildSocEnergyCurveFromSources(
                learner = socEnergyCurveLearner,
                records = allRecords,
                excludedIds = excludedIds,
                inFlightSamples = inFlightSamples,
                isCurrentlyCharging = isCharging,
                activeSessionId = activeSessionId,
                minSpanPercent = threshold,
                maxHistoryRecords = countLimit,
                minCoveragePercent = purityCondition.minMeasuredCoveragePercent,
                startCondition = startCondition,
                candidateById = candidateById
            )
        }
    }

    /**
     * 挂起执行全量容量融合重新计算，等待计算完成并返回最新的双向融合估计结果。
     * 供 UI 弹窗在用户切换门限或条件时挂起等待最新计算结果，杜绝竞态与未刷新问题。
     *
     * @return 最新的双向融合统一容量估计结果 [FccUnifiedEstimate]
     */
    suspend fun refreshEstimateSuspended(): FccUnifiedEstimate? {
        refreshEstimateInternal()
        return _unifiedCapacityState.value
    }

    /**
     * 异步触发容量模型重新计算与状态更新。
     */
    fun refreshEstimateAsync() {
        scope.launch {
            refreshEstimateInternal()
        }
    }

    /**
     * 执行全量容量融合计算内部逻辑。
     * 由 [estimateMutex] 互斥锁严格保护，杜绝多协程并发引发的状态时序覆写与竞态条件。
     *
     * @return 最新的容量状态结果 [CapacityEstimateResult]
     */
    private suspend fun refreshEstimateInternal(): CapacityEstimateResult = estimateMutex.withLock {
        // 1. 探测硬件能力与出厂设计容量
        val capability = BatterySourceProbe.probeCapability(context)
        val designCapMah = capability.designCapacityMah?.toDouble()

        // 2. 从本地 SQLite 查询所有候选样本
        val allCandidates = candidateDbHelper.getAllCandidates()

        // 依据用户设置的有效数据百分比门限、最新有效数据条数、起始放电政策与数据纯度进行多维加权样本动态筛选
        // 遵循新方案：充放电双向样本共同入库并独立通道建模，放电为主，充电为辅
        val threshold = getEffectiveSocSpanThreshold()
        val countLimit = getEffectiveSampleCountLimit()
        val startCondition = getStartDischargeCondition()
        val purityCondition = getDataPurityCondition()

        val eligibleCandidates = allCandidates.filter { c ->
            if (c.isExcluded || c.fccObservedMah <= 0.0) return@filter false
            if (c.socSpanPercent < threshold) return@filter false
            val coveragePercent = c.qualityScore * 100.0
            if (coveragePercent < purityCondition.minMeasuredCoveragePercent) return@filter false
            if (c.sessionType == CandidateSessionType.DISCHARGE && !startCondition.isSatisfied(c.startSoc)) {
                return@filter false
            }
            true
        }
        // 分通道独立适用最近 N 条时效窗口，避免充电记录与放电记录互相挤占名额
        val eligibleCharge = eligibleCandidates.filter { it.sessionType == CandidateSessionType.CHARGE }
        val eligibleDischarge = eligibleCandidates.filter { it.sessionType == CandidateSessionType.DISCHARGE }
        val selectedCharge = if (countLimit > 0) eligibleCharge.take(countLimit) else eligibleCharge
        val selectedDischarge = if (countLimit > 0) eligibleDischarge.take(countLimit) else eligibleDischarge
        val qualifiedCandidates = (selectedCharge + selectedDischarge).sortedByDescending { it.endTimestamp }

        // 3. 执行纯领域双向鲁棒融合估计
        val domainCandidates = qualifiedCandidates.map { c ->
            val channel = if (c.sessionType == CandidateSessionType.DISCHARGE) CapacityChannel.DISCHARGE else CapacityChannel.CHARGE
            val deltaSoc = c.socSpanPercent / 100.0
            val variance = if (channel == CapacityChannel.DISCHARGE) {
                DischargeCapacityEstimator.calculateSampleVariance(c.netBatteryChargeMah, deltaSoc)
            } else {
                ChargeCapacityEstimator.calculateSampleVariance(c.netBatteryChargeMah, deltaSoc)
            }
            val evidenceSource = if (c.dischargeEvidenceSource.isNotEmpty()) {
                try {
                    DischargeEvidenceSource.valueOf(c.dischargeEvidenceSource)
                } catch (_: Exception) {
                    DischargeEvidenceSource.NONE
                }
            } else {
                DischargeEvidenceSource.NONE
            }
            val parsedEndpointQuality = try {
                FullEndpointQuality.valueOf(c.endpointQuality)
            } catch (_: Exception) {
                FullEndpointQuality.UNKNOWN
            }
            FccCandidateSample(
                sessionId = c.id.toString(),
                channel = channel,
                startSoc = c.startSoc / 100.0,
                endSoc = c.endSoc / 100.0,
                deltaSoc = deltaSoc,
                chargeMah = c.netBatteryChargeMah,
                energyWh = c.energyWh,
                fccObservedMah = c.fccObservedMah,
                varianceMah2 = variance,
                avgVoltageVolts = c.avgVoltageVolts.toDouble().takeIf { it > 0.0 },
                avgTemperatureC = c.avgTemperatureCelsius.toDouble(),
                maxTemperatureC = c.maxTemperatureCelsius.toDouble(),
                durationSec = c.durationMs / 1000.0,
                coverageRatio = c.qualityScore.coerceIn(0.0, 1.0),
                endpointQuality = parsedEndpointQuality,
                isExcluded = c.isExcluded,
                exclusionReason = c.exclusionReason,
                evidenceSource = evidenceSource
            )
        }

        // 重建纯物理独立的 20 段 SOC 能量曲线
        rebuildSocEnergyCurveLearner(allCandidates)

        val energyCoverageThreshold = getEnergyCurveCoverageThreshold()
        val unifiedEstimate = ChargeDischargeFusionEngine.fuse(
            candidates = domainCandidates,
            energyLearner = socEnergyCurveLearner,
            designCapacityMah = designCapMah,
            designVoltageVolts = NOMINAL_VOLTAGE_VOLTS,
            currentSocPercent = null, // 将在下方获取 safeSoc 后重算剩余量
            energyCoverageThresholdPercent = energyCoverageThreshold
        )

        // 4. 读取系统底层当前的即时电量与电压（严格遵循零脏数据与真实电量比例）
        val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val batteryIntent = context.registerReceiver(null, intentFilter)
        val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val rawScale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val safeSoc: Int? = if (rawLevel >= 0 && rawScale > 0) {
            ((rawLevel.toFloat() / rawScale.toFloat()) * 100f).toInt().coerceIn(0, 100)
        } else if (rawLevel in 0..100) {
            rawLevel
        } else {
            null
        }

        // 5. 按照工业级可信度分级策略确定基准 FCC 与数据来源等级
        val (effectiveFcc, sourceTier, maturity) = resolveEffectiveCapacityEstimate(
            unifiedEstimate = unifiedEstimate,
            hardwareFccMah = capability.hardwareFccMah,
            designCapMah = designCapMah
        )

        // 6. 重新以当前即时 safeSoc 评估最终剩余能量与剩余电荷
        val finalFullWh = unifiedEstimate.fccEWh ?: effectiveFcc?.let { (it * NOMINAL_VOLTAGE_VOLTS) / 1000.0 }
        val finalRemainingWh = if (safeSoc != null) {
            socEnergyCurveLearner.estimateRemainingEnergyWh(safeSoc, finalFullWh)
                ?: (finalFullWh?.let { (it * safeSoc) / 100.0 })
        } else null

        val finalRemainingMah = if (effectiveFcc != null && safeSoc != null) {
            effectiveFcc * (safeSoc / 100.0)
        } else null

        val energyTier = if (unifiedEstimate.fccEWh != null) EnergySourceTier.MEASURED_LEARNED else EnergySourceTier.NOMINAL_VOLTAGE

        // 7. 计算容量健康度（SOH）
        val soh = if (effectiveFcc != null && designCapMah != null && designCapMah > 0.0) {
            (effectiveFcc / designCapMah) * 100.0
        } else {
            null
        }

        val finalResult = CapacityEstimateResult(
            remainingChargeMah = finalRemainingMah,
            remainingEnergyWh = finalRemainingWh,
            fullChargeCapacityMah = effectiveFcc,
            designCapacityMah = designCapMah,
            sohPercent = soh,
            currentSoc = safeSoc,
            sourceTier = sourceTier,
            maturityLevel = maturity,
            validSessionCount = qualifiedCandidates.size,
            chargeSessionCount = qualifiedCandidates.count { it.sessionType == CandidateSessionType.CHARGE },
            dischargeSessionCount = qualifiedCandidates.count { it.sessionType == CandidateSessionType.DISCHARGE },
            totalSocSpanCovered = qualifiedCandidates.sumOf { it.socSpanPercent },
            dispersionCoefficientPercent = unifiedEstimate.fccQUncertaintyMah?.let { if (effectiveFcc != null && effectiveFcc > 0.0) (it / effectiveFcc) * 100.0 else null },
            conflictRateDPercent = unifiedEstimate.channelConflictPercent,
            confidenceIntervalMah = unifiedEstimate.fccQUncertaintyMah,
            updateTimestampMs = System.currentTimeMillis(),
            isTemperatureModelCalibrated = false,
            fullEnergyWh = finalFullWh,
            energySourceTier = energyTier,
            energyCoveragePercent = (unifiedEstimate.energyCurveCoverage * 100.0).toFloat()
        )

        // 同步更新并暴露最新的双向统一容量估计状态 Flow
        val finalUnifiedEstimate = unifiedEstimate.copy(
            remainingQMah = finalRemainingMah,
            remainingEWh = finalRemainingWh,
            currentSocPercent = safeSoc,
            sohQPercent = soh,
            sohEPercent = unifiedEstimate.sohEPercent,
            updatedTimestampMs = System.currentTimeMillis()
        )
        _unifiedCapacityState.value = finalUnifiedEstimate

        _capacityState.value = finalResult
        return finalResult
    }

    /**
     * 满充总能量与剩余可用能量同源仲裁结果内部结构体。
     */
    private data class EnergyFusionResult(
        val fullEnergyWh: Double?,
        val remainingEnergyWh: Double?,
        val sourceTier: EnergySourceTier,
        val coveragePercent: Float?
    )

    /**
     * 内部适配类：将充电采样点适配为可积分点接口。
     */
    private data class IntegrableChargingPointAdapter(
        override val elapsedRealtimeMs: Long,
        override val netCurrentMa: Float
    ) : IntegrablePoint

    /**
     * 基于归档充电记录构建或重算标准充电容量候选样本 [CapacityCandidate]。
     * 统一收敛实时归档、历史回溯与异常校准三处构建路径，并透传主账本的时间与 SOC 连续性覆盖率进行真实审计。
     *
     * @param record 充电历史记录实体 [ChargingHistoryRecord]
     * @param isDualCell 是否启用串联双电芯校准
     * @return 构建完成的 [CapacityCandidate]；若跨度不足或缺少有效物理采样则返回 null
     */
    private fun buildChargeCandidateFromRecord(
        record: ChargingHistoryRecord,
        isDualCell: Boolean
    ): CapacityCandidate? {
        val startSocLvl = record.startLevel
        val endSocLvl = record.getEffectiveEndLevel()
        if (endSocLvl <= startSocLvl) return null
        val span = endSocLvl - startSocLvl
        if (span < MIN_SOC_SPAN_THRESHOLD) return null

        val points = record.getSamplePoints()
        if (points.size < 2 && record.chargedMah <= 0f) return null

        val startSoc = startSocLvl / 100.0
        val endSoc = endSocLvl / 100.0

        val samples = points.mapIndexed { idx, pt ->
            val currentA = if (pt.currentMa > 0f) {
                (pt.currentMa / 1000.0).toDouble()
            } else {
                0.0
            }
            val pointStatus = if (idx == points.lastIndex && endSocLvl >= 100) {
                ChargingStatus.FULL
            } else {
                ChargingStatus.CHARGING
            }
            CapacitySample(
                timestampMs = pt.timestamp,
                socFraction = pt.batteryLevel / 100.0,
                currentAmp = currentA,
                voltageVolt = pt.voltageVolts.toDouble(),
                temperatureC = pt.temperature.toDouble(),
                isScreenOn = pt.isScreenOn,
                chargingStatus = pointStatus
            )
        }

        val continuity = record.getChargeContinuityStats()
        val authChargeMah = continuity.integratedMah?.toDouble()
        val authEnergyWh = record.chargedEnergyWh.toDouble().takeIf { it > 0.0 }
        val authCoverage = if (continuity.integratedMah != null) {
            minOf(continuity.timeCoverageRatio, continuity.socCoverageRatio)
        } else {
            null
        }
        val candidateSample = ChargeCapacityEstimator.buildCandidate(
            sessionId = record.id.toString(),
            samples = samples,
            startSoc = startSoc,
            endSoc = endSoc,
            isDualCell = isDualCell,
            authoritativeChargeMah = authChargeMah,
            authoritativeEnergyWh = authEnergyWh,
            authoritativeCoverageRatio = authCoverage
        )

        return CapacityCandidate(
            id = record.id,
            sessionType = CandidateSessionType.CHARGE,
            startSoc = startSocLvl,
            endSoc = endSocLvl,
            socSpanPercent = span,
            netBatteryChargeMah = candidateSample.chargeMah,
            fccObservedMah = candidateSample.fccObservedMah,
            startTimestamp = record.startTimestamp,
            endTimestamp = record.endTimestamp,
            durationMs = record.durationMs,
            avgTemperatureCelsius = candidateSample.avgTemperatureC?.toFloat() ?: record.maxTemperature,
            maxTemperatureCelsius = candidateSample.maxTemperatureC?.toFloat() ?: record.maxTemperature,
            sampleCount = points.size,
            qualityScore = candidateSample.coverageRatio,
            isExcluded = candidateSample.isExcluded,
            exclusionReason = candidateSample.exclusionReason,
            energyWh = candidateSample.energyWh,
            avgVoltageVolts = candidateSample.avgVoltageVolts?.toFloat() ?: 0f,
            algorithmVersion = CURRENT_DISCHARGE_ALGO_VERSION,
            dataSchemaVersion = CURRENT_CANDIDATE_SCHEMA_VERSION,
            endpointQuality = candidateSample.endpointQuality.name
        )
    }

    /**
     * 当一次充电会话正式结束归档时调用。
     * 自动从会话持久化采样数据与主账本中核算净充入电量并生成候选样本入库。
     *
     * @param record 归档的充电历史记录实体 [ChargingHistoryRecord]
     */
    fun onChargingSessionArchived(record: ChargingHistoryRecord) {
        scope.launch {
            try {
                val isDualCell = CurrentCalibrationManager.isDualCellEnabled(context)
                val candidate = buildChargeCandidateFromRecord(record, isDualCell) ?: return@launch
                candidateDbHelper.insertCandidate(candidate)
                refreshEstimateInternal()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 当一次放电会话正式完结归档时调用。
     * 优先使用未经截断抽样的全分辨率原始采样点序列 [rawSamples]（若未提供则退回数据库轨迹点），
     * 执行双轨纯物理评估并刷新双向模型与 20 段 SOC 能量曲线。
     *
     * @param record 归档的放电耗电记录实体 [PowerUsageRecord]
     * @param rawSamples 可选的全分辨率原始采样点快照（保留最高采样频率与硬件库仑计边界值）
     */
    fun onDischargeSessionArchived(
        record: PowerUsageRecord,
        rawSamples: List<PowerDischargePoint>? = null
    ) {
        scope.launch {
            try {
                val startSocLvl = record.getStartBatteryLevel()
                val endSocLvl = record.levelPercent
                val span = abs(startSocLvl - endSocLvl)
                if (span < MIN_SOC_SPAN_THRESHOLD) return@launch

                val points = if (!rawSamples.isNullOrEmpty() && rawSamples.size >= 2) {
                    rawSamples
                } else {
                    record.parseTrendPointsList()
                }
                if (points.size < 2) return@launch

                val samples = toCapacitySamples(points)
                if (!hasUsableDischargeTelemetry(samples)) return@launch

                val isDualCell = CurrentCalibrationManager.isDualCellEnabled(context)
                val candidate = buildAuditedDischargeCandidate(record, points, samples, isDualCell)
                candidateDbHelper.insertCandidate(candidate)
                refreshEstimateInternal()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 自动回溯同步历史充电与放电记录中的合格样本至候选库（若候选库为空或需要补全）。
     */
    fun syncHistoricalRecordsIfNeeded() {
        scope.launch {
            try {
                val existingCandidates = candidateDbHelper.getAllCandidates()

                // 1. 回溯同步充电记录
                val chargingRecords = ChargingHistoryDbHelper.getInstance(context).getAllRecords()
                val isDualCell = CurrentCalibrationManager.isDualCellEnabled(context)

                for (record in chargingRecords) {
                    val continuity = record.getChargeContinuityStats()
                    val authChargeMah = continuity.integratedMah?.toDouble()
                    val existingCandidate = existingCandidates.firstOrNull { it.id == record.id }
                    val isCandidateDeviated = if (existingCandidate != null && authChargeMah != null && authChargeMah > 0.0) {
                        kotlin.math.abs(existingCandidate.netBatteryChargeMah - authChargeMah) / authChargeMah > 0.05
                    } else false
                    val isOutdatedCharge = existingCandidate != null &&
                        (existingCandidate.algorithmVersion != CURRENT_DISCHARGE_ALGO_VERSION ||
                            existingCandidate.dataSchemaVersion < CURRENT_CANDIDATE_SCHEMA_VERSION)

                    if (existingCandidate != null && !isCandidateDeviated && !isOutdatedCharge) continue
                    val candidate = buildChargeCandidateFromRecord(record, isDualCell) ?: continue
                    candidateDbHelper.insertCandidate(candidate)
                }

                // 2. 回溯同步放电记录
                val dischargeRecords = PowerUsageDbHelper.getInstance(context).getAllRecords()
                for (record in dischargeRecords) {
                    if (!record.isCompleted) continue
                    val startSocLvl = record.getStartBatteryLevel()
                    val endSocLvl = record.levelPercent
                    val span = abs(startSocLvl - endSocLvl)
                    if (span < MIN_SOC_SPAN_THRESHOLD) continue

                    val existingCandidate = existingCandidates.firstOrNull { it.id == record.id }
                    val isOutdatedAlgo = existingCandidate != null &&
                        (existingCandidate.algorithmVersion != CURRENT_DISCHARGE_ALGO_VERSION ||
                            existingCandidate.dataSchemaVersion < CURRENT_CANDIDATE_SCHEMA_VERSION ||
                            existingCandidate.dischargeEvidenceSource == DischargeEvidenceSource.HARDWARE_COUNTER.name)
                    val isCandidateZero = existingCandidate != null && !existingCandidate.isExcluded &&
                        (existingCandidate.netBatteryChargeMah <= 0.0 || existingCandidate.fccObservedMah <= 0.0)

                    if (existingCandidate != null && !isCandidateZero && !isOutdatedAlgo) continue

                    val trendPoints = record.parseTrendPointsList()
                    if (trendPoints.size < 2) continue

                    val samples = toCapacitySamples(trendPoints)
                    if (!hasUsableDischargeTelemetry(samples)) continue

                    val candidate = buildAuditedDischargeCandidate(record, trendPoints, samples, isDualCell)
                    candidateDbHelper.insertCandidate(candidate)
                }

                // 扫描并迁移校准历史版本样本
                sanitizeHistoricalCandidates()

                // 刷新双通道模型与 20 段 SOC 能量曲线
                refreshEstimateInternal()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 自动扫描并迁移校准历史入库的异常放电与充电候选样本。
     *
     * 解决技术痛点：
     * 1. 历史放电：早期未引入长待机去噪锚定，导致息屏唤醒电流尖峰被梯形积分严重放大；
     * 2. 历史充电：微元切片门限过严导致息屏快充电量被切断丢弃（如 2595mAh vs 真实 4421mAh）。
     * 自动以权威物理账本重新校准该候选样本并持久化更新，彻底清除被污染的异常推算容量。
     *
     * @return 成功校准并修复的异常历史样本数量
     */
    suspend fun sanitizeHistoricalCandidates(): Int {
        var correctedCount = 0
        try {
            val powerDbHelper = com.battery.analysis.db.PowerUsageDbHelper.getInstance(context)
            val chargingDbHelper = ChargingHistoryDbHelper.getInstance(context)
            val candidates = candidateDbHelper.getAllCandidates()
            if (candidates.isEmpty()) return 0

            val isDualCell = CurrentCalibrationManager.isDualCellEnabled(context)

            // 1. 扫描迁移放电候选样本（清理旧版本硬件库仑计轨道 A、波峰抽稀失真与息屏唤醒污染记录）
            for (c in candidates.filter { it.sessionType == CandidateSessionType.DISCHARGE }) {
                val isHardwareCounterSample = c.dischargeEvidenceSource == DischargeEvidenceSource.HARDWARE_COUNTER.name
                if (c.algorithmVersion == CURRENT_DISCHARGE_ALGO_VERSION &&
                    c.dataSchemaVersion >= CURRENT_CANDIDATE_SCHEMA_VERSION &&
                    !isHardwareCounterSample
                ) {
                    continue
                }

                val record = powerDbHelper.getRecordById(c.id)
                val trendPoints = record?.parseTrendPointsList()
                if (record != null && trendPoints != null && trendPoints.size >= 2) {
                    val samples = toCapacitySamples(trendPoints)
                    val updatedCandidate = buildAuditedDischargeCandidate(record, trendPoints, samples, isDualCell)
                    candidateDbHelper.insertCandidate(updatedCandidate)
                    correctedCount++
                } else if (isHardwareCounterSample) {
                    val invalidated = c.copy(
                        isExcluded = true,
                        exclusionReason = "已禁用硬件库仑计差分且缺少可用原始采样轨迹",
                        dischargeEvidenceSource = DischargeEvidenceSource.NONE.name,
                        algorithmVersion = CURRENT_DISCHARGE_ALGO_VERSION,
                        dataSchemaVersion = CURRENT_CANDIDATE_SCHEMA_VERSION
                    )
                    candidateDbHelper.insertCandidate(invalidated)
                    correctedCount++
                }
            }

            // 2. 扫描校准充电候选样本（回收连续慢充被低估的历史记录，并回填端点质量与数据结构版本）
            for (c in candidates.filter { it.sessionType == CandidateSessionType.CHARGE }) {
                if (c.algorithmVersion == CURRENT_DISCHARGE_ALGO_VERSION &&
                    c.dataSchemaVersion >= CURRENT_CANDIDATE_SCHEMA_VERSION &&
                    c.netBatteryChargeMah > 0.0 &&
                    c.fccObservedMah > 0.0
                ) {
                    continue
                }

                val record = chargingDbHelper.getRecordById(c.id) ?: continue
                val rebuilt = buildChargeCandidateFromRecord(record, isDualCell) ?: continue
                val authChargeMah = rebuilt.netBatteryChargeMah
                val diffRatio = if (authChargeMah > 0.0) {
                    kotlin.math.abs(c.netBatteryChargeMah - authChargeMah) / authChargeMah
                } else {
                    1.0
                }
                val needsUpdate = diffRatio > 0.05 ||
                    rebuilt.isExcluded != c.isExcluded ||
                    kotlin.math.abs(rebuilt.qualityScore - c.qualityScore) > 0.05 ||
                    rebuilt.endpointQuality != c.endpointQuality ||
                    c.algorithmVersion != CURRENT_DISCHARGE_ALGO_VERSION ||
                    c.dataSchemaVersion < CURRENT_CANDIDATE_SCHEMA_VERSION

                if (needsUpdate) {
                    val updatedCandidate = c.copy(
                        netBatteryChargeMah = rebuilt.netBatteryChargeMah,
                        fccObservedMah = rebuilt.fccObservedMah,
                        energyWh = rebuilt.energyWh,
                        isExcluded = rebuilt.isExcluded,
                        exclusionReason = rebuilt.exclusionReason,
                        qualityScore = rebuilt.qualityScore,
                        avgVoltageVolts = rebuilt.avgVoltageVolts.takeIf { it > 0f } ?: c.avgVoltageVolts,
                        algorithmVersion = CURRENT_DISCHARGE_ALGO_VERSION,
                        dataSchemaVersion = CURRENT_CANDIDATE_SCHEMA_VERSION,
                        endpointQuality = rebuilt.endpointQuality
                    )
                    candidateDbHelper.insertCandidate(updatedCandidate)
                    correctedCount++
                }
            }

            if (correctedCount > 0) {
                com.battery.analysis.domain.estimator.EnduranceRuntimeSmoother.getInstance().reset()
                refreshEstimateInternal()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return correctedCount
    }

    /**
     * 导出最近一条完整放电会话的底层原始物理采样数据审计日志（CSV 格式）。
     * 忠实反映原始硬件数据字段，未采集到的字段保留为空，杜绝人为补值或保底伪造。
     *
     * @param context 应用程序上下文
     * @return 格式化后的 CSV 字符串，若无可用记录则返回说明
     */
    fun exportLatestDischargeAuditLog(context: Context): String {
        val records = PowerUsageDbHelper.getInstance(context).getAllRecords()
        val latest = records.firstOrNull { it.isCompleted } ?: records.firstOrNull()
        if (latest == null) {
            return "timestamp_elapsed,soc,battery_status,plugged_status,current_now_uA,current_avg_uA,battery_current_sysfs_uA,voltage_uV,charge_counter_uAh,temperature\n# 暂无可用放电会话记录"
        }

        val points = latest.parseTrendPointsList()
        val sb = java.lang.StringBuilder()
        sb.append("timestamp_elapsed,soc,battery_status,plugged_status,current_now_uA,current_avg_uA,battery_current_sysfs_uA,voltage_uV,charge_counter_uAh,temperature\n")

        val startTs = points.firstOrNull()?.timestamp ?: latest.id
        for (pt in points) {
            val elapsedSec = ((pt.timestamp - startTs).coerceAtLeast(0L) / 1000.0)
            val soc = pt.batteryLevel
            val bStatus = "DISCHARGING"
            val plugged = "UNPLUGGED"
            val curNowUa = pt.batteryCurrentUa?.toString() ?: ""
            val curAvgUa = pt.currentAvgUa?.toString() ?: ""
            val sysfsUa = if (pt.currentSource == com.battery.analysis.model.CurrentSource.SYSFS_BATTERY && pt.batteryCurrentUa != null) {
                pt.batteryCurrentUa.toString()
            } else ""
            val voltUv = if (pt.voltageVolts > 0f) (pt.voltageVolts * 1_000_000L).toLong().toString() else ""
            val chargeCounterUah = pt.chargeCounterUah?.toString() ?: ""
            val temp = pt.temperature.toString()

            sb.append(String.format(java.util.Locale.US, "%.1f,%d,%s,%s,%s,%s,%s,%s,%s,%s\n",
                elapsedSec, soc, bStatus, plugged, curNowUa, curAvgUa, sysfsUa, voltUv, chargeCounterUah, temp
            ))
        }
        return sb.toString()
    }
}
