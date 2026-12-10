package com.battery.analysis.manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.battery.analysis.db.CapacityCandidateDbHelper
import com.battery.analysis.db.ChargingHistoryDbHelper
import com.battery.analysis.domain.capacity.estimator.ChargeCapacityEstimator
import com.battery.analysis.domain.capacity.model.CapacityChannel
import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.ChargingStatus
import com.battery.analysis.domain.capacity.model.FccCandidateSample
import com.battery.analysis.domain.capacity.model.FccChannelEstimate
import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.domain.capacity.model.LearningMaturity
import com.battery.analysis.model.CandidateSessionType
import com.battery.analysis.model.CapacityCandidate
import com.battery.analysis.model.CapacityEstimateResult
import com.battery.analysis.model.CapacitySourceTier
import com.battery.analysis.model.ChargingHistoryRecord
import com.battery.analysis.model.EnergySourceTier
import com.battery.analysis.model.MaturityLevel
import com.battery.analysis.util.BatteryEnergyCalculator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 电池容量与满充自学习全生命周期业务管理中枢（BatteryCapacityManager）。
 *
 * 核心职能：
 * 1. 协调底层硬件源能力探测与历史充电候选样本数据库；
 * 2. 监听充电会话归档，提取真实采样点序列与主账本积分数据，生成并持久化充电候选样本；
 * 3. 采用纯充电容量学习通道 [ChargeCapacityEstimator] 独立评估满充容量 FCC，结合标称电压平台折算可用能量；
 * 4. 暴露响应式 [StateFlow] 驱动 UI 呈现，全流程杜绝假数据与循环校准。
 *
 * @param context 应用程序上下文
 */
class BatteryCapacityManager private constructor(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val candidateDbHelper = CapacityCandidateDbHelper.getInstance(context)
    private val estimateMutex = Mutex()

    private val _capacityState = MutableStateFlow<CapacityEstimateResult?>(null)
    /**
     * 响应式充电容量估算与自学习全景结果状态流。
     */
    val capacityState: StateFlow<CapacityEstimateResult?> = _capacityState.asStateFlow()

    /**
     * 获取当前预测（亮屏、息屏、全局续航及放电速率推算）所基于的满电容量与能量（单位：Wh 与 mAh）。
     * 遵循底层物理优先级逻辑：
     * 1. 优先采用自学习或硬件验证得到的有效满电容量（Full Charge Capacity FCC 与折算 Full Energy Wh）；
     * 2. 若模型尚未就绪（如无样本且硬件未上报），如实降级返回调用方传入的设备物理基准容量；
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
            val wh = (estimate.fullEnergyWh ?: mah?.let {
                (it * BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS.toDouble()) / 1000.0
            })?.toFloat()
            if (wh != null && wh > 0f) {
                return Pair(wh, mah)
            }
        }
        val safeWh = fallbackCapacityWh?.takeIf { it > 0f }
        val safeMah = fallbackCapacityMah?.takeIf { it > 0f }
            ?: safeWh?.let { (it * 1000f) / BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }
        val derivedWh = safeWh ?: safeMah?.let {
            (it * BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS) / 1000f
        }
        return Pair(derivedWh, safeMah)
    }

    companion object {
        const val PREFS_NAME = "capacity_prefs"
        const val PREF_KEY_EFFECTIVE_SOC_THRESHOLD = "pref_capacity_effective_soc_threshold"
        const val DEFAULT_EFFECTIVE_SOC_THRESHOLD: Int = 15

        /** 容量自学习有效历史数据条数限制持久化键（默认最新 10 条，0 为全部） */
        const val PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT = "pref_capacity_effective_sample_count"
        const val DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT: Int = 10

        /** 默认筛选参数一次性迁移标记 */
        private const val PREF_KEY_FCC_V2_DEFAULTS_MIGRATED = "pref_fcc_v2_defaults_migrated"

        /** 纳入满充容量自学习样本池的最小物理入库门限（10%） */
        private const val MIN_SOC_SPAN_THRESHOLD: Int = 10

        /** 默认锂电池放电标称平台中位电压（单位：V） */
        private const val NOMINAL_VOLTAGE_VOLTS: Double = 3.85

        /** 当前充电容量自学习算法版本 */
        const val CURRENT_CHARGE_ALGO_VERSION: String = "FCC-CHG-v2.2"

        /** 当前候选样本结构模式版本 */
        private const val CURRENT_CANDIDATE_SCHEMA_VERSION: Int = 10

        /**
         * 校验底层硬件直读满充容量（FCC）是否处于物理合理区间，排除异常单电芯上报或越界无效值。
         *
         * @param hardwareFccMah 底层硬件直读满充容量（mAh，可空）
         * @param designCapMah 出厂设计标称容量（mAh，可空）
         * @return 若硬件 FCC 合理有效则返回数值（Double），否则返回 null
         */
        internal fun sanitizePlausibleHardwareFcc(
            hardwareFccMah: Float?,
            designCapMah: Double?
        ): Double? {
            val hwFcc = hardwareFccMah ?: return null
            if (!hwFcc.isFinite() || hwFcc <= 0f) return null
            val isPlausible = if (designCapMah != null && designCapMah > 0.0) {
                val ratio = hwFcc / designCapMah
                ratio in 0.65..1.50
            } else {
                hwFcc in 1000f..15000f
            }
            return if (isPlausible) hwFcc.toDouble() else null
        }

        /**
         * 按照充电自学习收敛状态与硬件数据源可靠性确定最终有效 FCC 基准、来源层级与成熟度等级。
         *
         * 优先级顺序：
         * 1. 充电自学习充分收敛（>= 3 条有效充电样本且累计跨度 >= 80%，即 CONVERGED / STABLE）；
         * 2. 底层硬件直读电量计 FCC（经合理物理区间校验）；
         * 3. 充电自学习初步观察阶段（1~2 条样本或累计跨度 < 80%）；
         * 4. 出厂设计规格容量参考；
         * 5. 均不可用时如实返回 null。
         *
         * @param chargeEstimate 纯充电容量通道估计结果 [FccChannelEstimate]
         * @param hardwareFccMah 底层硬件直读电量计满充容量（mAh，可空）
         * @param designCapMah 出厂设计标称容量（mAh，可空）
         * @return 三元组 (有效满充容量 mAh, 数据来源层级, 成熟度等级)
         */
        internal fun resolveEffectiveCapacityEstimate(
            chargeEstimate: FccChannelEstimate,
            hardwareFccMah: Float?,
            designCapMah: Double?
        ): Triple<Double?, CapacitySourceTier, MaturityLevel> {
            val plausibleHwFcc = sanitizePlausibleHardwareFcc(hardwareFccMah, designCapMah)
            val maturity = ChargeCapacityEstimator.evaluateMaturity(chargeEstimate)
            val chargeFcc = chargeEstimate.fccQMah?.takeIf { it.isFinite() && it > 0.0 }

            val isConvergedOrStable = maturity == LearningMaturity.CONVERGED ||
                maturity == LearningMaturity.STABLE

            return when {
                // 分支 1：充电自学习达到充分收敛或长期稳定，实测微积分结果优先
                isConvergedOrStable && chargeFcc != null -> {
                    Triple(
                        chargeFcc,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        if (maturity == LearningMaturity.STABLE) MaturityLevel.STABLE_TRACKING else MaturityLevel.CONVERGED
                    )
                }
                // 分支 2：硬件具备合理且经过物理区间校验的直读电量计 FCC
                plausibleHwFcc != null -> {
                    Triple(
                        plausibleHwFcc,
                        CapacitySourceTier.HARDWARE_VERIFIED,
                        MaturityLevel.CONVERGED
                    )
                }
                // 分支 3：充电自学习初步观察阶段（1~2 条样本或跨度尚不足 80%）
                chargeFcc != null -> {
                    Triple(
                        chargeFcc,
                        CapacitySourceTier.MULTI_SESSION_LEARNED,
                        if (maturity == LearningMaturity.INITIAL) MaturityLevel.INITIAL_OBSERVATION else MaturityLevel.PENDING
                    )
                }
                // 分支 4：出厂设计规格底线参考
                designCapMah != null && designCapMah > 0.0 -> {
                    Triple(
                        designCapMah,
                        CapacitySourceTier.DESIGN_SPEC_PROFILE,
                        MaturityLevel.PENDING
                    )
                }
                // 分支 5：均不可用时忠实返回 null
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
        migrateDefaultFiltersIfNeeded()
        syncHistoricalRecordsIfNeeded()
    }

    /**
     * 首次初始化时迁移默认推荐筛选参数：跨度门限 > 15%、最近 10 条。
     */
    private fun migrateDefaultFiltersIfNeeded() {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(PREF_KEY_FCC_V2_DEFAULTS_MIGRATED, false)) return
        sp.edit()
            .putInt(PREF_KEY_EFFECTIVE_SOC_THRESHOLD, DEFAULT_EFFECTIVE_SOC_THRESHOLD)
            .putInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT)
            .putBoolean(PREF_KEY_FCC_V2_DEFAULTS_MIGRATED, true)
            .apply()
    }

    /**
     * 获取当前配置的有效充电自学习电量跨度门限百分比（默认 15%）。
     *
     * @return 有效电量跨度门限百分比
     */
    fun getEffectiveSocSpanThreshold(): Int {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getInt(PREF_KEY_EFFECTIVE_SOC_THRESHOLD, DEFAULT_EFFECTIVE_SOC_THRESHOLD)
    }

    /**
     * 设置有效充电自学习电量跨度门限百分比，并立即持久化触发模型重新计算。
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
     * 获取当前配置的充电容量自学习有效数据条数时效窗口（默认 10 条，0 为全部）。
     *
     * @return 时效窗口样本数量上限（0 表示全部）
     */
    fun getEffectiveSampleCountLimit(): Int {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT)
    }

    /**
     * 设置充电容量自学习有效数据条数时效窗口（0 为全部，其余为正整数如 3, 5, 10, 15, 20, 30），
     * 并立即持久化触发模型重新计算。
     *
     * @param limit 目标条数上限
     */
    fun setEffectiveSampleCountLimit(limit: Int) {
        val safeVal = if (limit <= 0) 0 else limit
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit().putInt(PREF_KEY_EFFECTIVE_SAMPLE_COUNT_LIMIT, safeVal).apply()
        refreshEstimateAsync()
    }

    /**
     * 挂起执行纯充电容量融合重新计算，等待计算完成并返回最新的容量估计结果。
     *
     * @return 最新的容量估计结果 [CapacityEstimateResult]
     */
    suspend fun refreshEstimateSuspended(): CapacityEstimateResult {
        return refreshEstimateInternal()
    }

    /**
     * 异步触发充电容量模型重新计算与状态更新。
     */
    fun refreshEstimateAsync() {
        scope.launch {
            refreshEstimateInternal()
        }
    }

    /**
     * 执行纯充电容量估计内部计算逻辑。
     * 由 [estimateMutex] 互斥锁严格保护，杜绝多协程并发引发的状态时序覆写与竞态条件。
     *
     * @return 最新的容量状态结果 [CapacityEstimateResult]
     */
    private suspend fun refreshEstimateInternal(): CapacityEstimateResult = estimateMutex.withLock {
        // 1. 探测硬件能力与出厂设计容量
        val capability = BatterySourceProbe.probeCapability(context)
        val designCapMah = capability.designCapacityMah?.toDouble()
        val plausibleHardwareFccMah = sanitizePlausibleHardwareFcc(capability.hardwareFccMah, designCapMah)

        // 2. 从本地 SQLite 查询所有充电候选样本，仅应用“跨度门限”与“时效条数”两项筛选条件
        val allCandidates = candidateDbHelper.getAllCandidates()
        val threshold = getEffectiveSocSpanThreshold()
        val countLimit = getEffectiveSampleCountLimit()

        val eligibleCharge = allCandidates.filter { c ->
            c.sessionType == CandidateSessionType.CHARGE &&
                !c.isExcluded &&
                c.fccObservedMah > 0.0 &&
                c.socSpanPercent >= threshold
        }
        val qualifiedCandidates = if (countLimit > 0) eligibleCharge.take(countLimit) else eligibleCharge

        // 3. 转换为领域样本并执行纯充电容量通道独立估计
        val domainCandidates = qualifiedCandidates.map { c ->
            val deltaSoc = c.socSpanPercent / 100.0
            val variance = ChargeCapacityEstimator.calculateSampleVariance(c.netBatteryChargeMah, deltaSoc)
            val parsedEndpointQuality = try {
                FullEndpointQuality.valueOf(c.endpointQuality)
            } catch (_: Exception) {
                FullEndpointQuality.UNKNOWN
            }
            FccCandidateSample(
                sessionId = c.id.toString(),
                channel = CapacityChannel.CHARGE,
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
                exclusionReason = c.exclusionReason
            )
        }

        val chargeEstimate = ChargeCapacityEstimator.estimateChannel(domainCandidates)
        val learnedChargeFccMah = chargeEstimate.fccQMah?.takeIf { it.isFinite() && it > 0.0 }

        // 4. 读取系统底层当前的即时电量（严格遵循零脏数据与真实电量比例）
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

        // 5. 依据充电学习成熟度与硬件电量计校验结果确定基准 FCC 与数据来源等级
        val (effectiveFcc, sourceTier, maturity) = resolveEffectiveCapacityEstimate(
            chargeEstimate = chargeEstimate,
            hardwareFccMah = capability.hardwareFccMah,
            designCapMah = designCapMah
        )

        // 6. 基于有效 FCC 与标称电压平台 (3.85V) 折算满充可用能量与当前剩余能量/电荷
        val finalFullWh = effectiveFcc?.let { (it * NOMINAL_VOLTAGE_VOLTS) / 1000.0 }
        val finalRemainingWh = if (finalFullWh != null && safeSoc != null) {
            (finalFullWh * safeSoc) / 100.0
        } else null
        val finalRemainingMah = if (effectiveFcc != null && safeSoc != null) {
            effectiveFcc * (safeSoc / 100.0)
        } else null

        // 7. 计算容量健康度（SOH）与离散度统计
        val soh = if (effectiveFcc != null && designCapMah != null && designCapMah > 0.0) {
            (effectiveFcc / designCapMah) * 100.0
        } else {
            null
        }

        val dispersionPercent = chargeEstimate.uncertaintyMah?.let { unc ->
            val denom = learnedChargeFccMah ?: effectiveFcc
            if (denom != null && denom > 0.0) (unc / denom) * 100.0 else null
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
            chargeSessionCount = qualifiedCandidates.size,
            totalSocSpanCovered = qualifiedCandidates.sumOf { it.socSpanPercent },
            dispersionCoefficientPercent = dispersionPercent,
            confidenceIntervalMah = chargeEstimate.uncertaintyMah,
            updateTimestampMs = System.currentTimeMillis(),
            isTemperatureModelCalibrated = false,
            fullEnergyWh = finalFullWh,
            energySourceTier = EnergySourceTier.NOMINAL_VOLTAGE,
            endpointQuality = chargeEstimate.endpointQuality,
            hardwareFccMah = plausibleHardwareFccMah,
            learnedChargeFccMah = learnedChargeFccMah
        )

        _capacityState.value = finalResult
        return finalResult
    }

    /**
     * 基于归档充电记录构建或重算标准充电容量候选样本 [CapacityCandidate]。
     * 统一收敛实时归档、历史回溯与异常校准构建路径，并透传主账本的时间与 SOC 连续性覆盖率进行真实审计。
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
            algorithmVersion = CURRENT_CHARGE_ALGO_VERSION,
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
     * 自动清理遗留放电候选样本，并回溯同步历史充电记录中的合格样本至候选库。
     */
    fun syncHistoricalRecordsIfNeeded() {
        scope.launch {
            try {
                // 清理历史遗留的放电候选样本，确保候选库仅包含充电样本
                candidateDbHelper.deleteDischargeCandidates()

                val existingCandidates = candidateDbHelper.getAllCandidates()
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
                        (existingCandidate.algorithmVersion != CURRENT_CHARGE_ALGO_VERSION ||
                            existingCandidate.dataSchemaVersion < CURRENT_CANDIDATE_SCHEMA_VERSION)

                    if (existingCandidate != null && !isCandidateDeviated && !isOutdatedCharge) continue
                    val candidate = buildChargeCandidateFromRecord(record, isDualCell) ?: continue
                    candidateDbHelper.insertCandidate(candidate)
                }

                sanitizeHistoricalCandidates()
                refreshEstimateInternal()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 自动扫描并迁移校准历史入库的充电候选样本，回收连续慢充被低估的历史记录并回填端点质量。
     *
     * @return 成功校准并修复的历史充电样本数量
     */
    suspend fun sanitizeHistoricalCandidates(): Int {
        var correctedCount = 0
        try {
            candidateDbHelper.deleteDischargeCandidates()
            val chargingDbHelper = ChargingHistoryDbHelper.getInstance(context)
            val candidates = candidateDbHelper.getAllCandidates()
            if (candidates.isEmpty()) return 0

            val isDualCell = CurrentCalibrationManager.isDualCellEnabled(context)

            for (c in candidates.filter { it.sessionType == CandidateSessionType.CHARGE }) {
                if (c.algorithmVersion == CURRENT_CHARGE_ALGO_VERSION &&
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
                    c.algorithmVersion != CURRENT_CHARGE_ALGO_VERSION ||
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
                        algorithmVersion = CURRENT_CHARGE_ALGO_VERSION,
                        dataSchemaVersion = CURRENT_CANDIDATE_SCHEMA_VERSION,
                        endpointQuality = rebuilt.endpointQuality
                    )
                    candidateDbHelper.insertCandidate(updatedCandidate)
                    correctedCount++
                }
            }

            if (correctedCount > 0) {
                refreshEstimateInternal()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return correctedCount
    }
}
