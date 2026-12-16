package com.battery.analysis.domain.capacity

import com.battery.analysis.domain.capacity.estimator.ChargeCapacityEstimator
import com.battery.analysis.domain.capacity.integration.CoulombIntegrator
import com.battery.analysis.domain.capacity.model.CapacityChannel
import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.ChargingStatus
import com.battery.analysis.domain.capacity.model.Confidence
import com.battery.analysis.domain.capacity.model.FccCandidateSample
import com.battery.analysis.domain.capacity.model.FccChannelEstimate
import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.domain.capacity.model.LearningMaturity
import com.battery.analysis.manager.BatteryCapacityManager
import com.battery.analysis.model.CapacityEstimateResult
import com.battery.analysis.model.CapacitySourceTier
import com.battery.analysis.model.EnergySourceTier
import com.battery.analysis.model.MaturityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯充电容量学习纯领域核心算法与优先级决策单元测试套件。
 */
class CapacityDomainTest {

    /**
     * 验证梯形库仑积分器在恒定电流场景下的物理电荷与能量积分精度。
     */
    @Test
    fun testCoulombIntegrator_constantCurrent_trapezoidalAccuracy() {
        val samples = mutableListOf<CapacitySample>()
        for (sec in 0..3600 step 10) {
            samples.add(
                CapacitySample(
                    timestampMs = sec * 1000L,
                    socFraction = 0.30 + (sec / 3600.0) * 0.50,
                    currentAmp = 2.0,
                    voltageVolt = 4.0,
                    temperatureC = 25.0,
                    chargingStatus = ChargingStatus.CHARGING
                )
            )
        }

        val result = CoulombIntegrator.integrate(samples)
        assertEquals(2000.0, result.chargeMah, 1.0)
        assertEquals(8.0, result.energyWh, 0.05)
        assertEquals(3600.0, result.validDurationSec, 0.1)
        assertEquals(1.0, result.coverageRatio, 0.01)
        assertEquals(4.0, result.avgVoltageVolts ?: 0.0, 0.01)
        assertTrue(CoulombIntegrator.isPhysicalConsistencyValid(result.chargeMah, result.energyWh))
    }

    /**
     * 验证梯形积分器在采样间隔超过阈值时切断积分，防止跨长时间断层线性插值放大误差。
     */
    @Test
    fun testCoulombIntegrator_gapCutoff_doesNotInterpolateOver60Seconds() {
        val samples = listOf(
            CapacitySample(timestampMs = 0L, socFraction = 0.40, currentAmp = 1.0, voltageVolt = 4.0, temperatureC = 25.0),
            CapacitySample(timestampMs = 120_000L, socFraction = 0.50, currentAmp = 1.0, voltageVolt = 4.0, temperatureC = 25.0),
            CapacitySample(timestampMs = 130_000L, socFraction = 0.51, currentAmp = 1.0, voltageVolt = 4.0, temperatureC = 25.0)
        )

        val result = CoulombIntegrator.integrate(samples, maxGapSec = 60.0)
        assertEquals(2.78, result.chargeMah, 0.05)
        assertEquals(10.0, result.validDurationSec, 0.1)
        assertEquals(120.0, result.maxGapSec, 0.1)
    }

    /**
     * 验证缺少电压或异常电压量纲时物理自洽性校验的准确行为。
     */
    @Test
    fun testCoulombIntegrator_physicalConsistencyWithMissingVoltage() {
        assertTrue(CoulombIntegrator.isPhysicalConsistencyValid(chargeMah = 2000.0, energyWh = 0.0))
        assertTrue(CoulombIntegrator.isPhysicalConsistencyValid(chargeMah = 2000.0, energyWh = 7.7))
        assertFalse(CoulombIntegrator.isPhysicalConsistencyValid(chargeMah = 2000.0, energyWh = 7700.0))
    }

    /**
     * 验证充电满充端点质量评级在单电芯、双电芯与非满充场景下的判定准确性。
     */
    @Test
    fun testChargeCapacityEstimator_endpointQualityEvaluation() {
        val excellent = ChargeCapacityEstimator.evaluateEndpointQuality(
            endSoc = 1.0,
            lastVoltage = 4.38,
            lastCurrentAmp = 0.15,
            lastStatus = ChargingStatus.FULL
        )
        assertEquals(FullEndpointQuality.EXCELLENT, excellent)

        val good = ChargeCapacityEstimator.evaluateEndpointQuality(
            endSoc = 0.99,
            lastVoltage = 4.25,
            lastCurrentAmp = 1.20,
            lastStatus = ChargingStatus.CHARGING
        )
        assertEquals(FullEndpointQuality.GOOD, good)

        val dualCellExcellent = ChargeCapacityEstimator.evaluateEndpointQuality(
            endSoc = 1.0,
            lastVoltage = 8.75,
            lastCurrentAmp = 0.20,
            lastStatus = ChargingStatus.FULL,
            isDualCell = true
        )
        assertEquals(FullEndpointQuality.EXCELLENT, dualCellExcellent)

        val poor = ChargeCapacityEstimator.evaluateEndpointQuality(
            endSoc = 0.88,
            lastVoltage = 4.10,
            lastCurrentAmp = 1.50,
            lastStatus = ChargingStatus.CHARGING
        )
        assertEquals(FullEndpointQuality.POOR, poor)

        val unknown = ChargeCapacityEstimator.evaluateEndpointQuality(
            endSoc = 0.70,
            lastVoltage = 3.90,
            lastCurrentAmp = 1.50,
            lastStatus = ChargingStatus.CHARGING
        )
        assertEquals(FullEndpointQuality.UNKNOWN, unknown)
    }

    /**
     * 验证充电主通道对息屏快充 180 秒采样间隔的容错积分与权威主账本电量透传构建能力。
     */
    @Test
    fun testChargeCapacityEstimator_withAuthoritativeChargeMahAnd180sGap() {
        val samples = listOf(
            CapacitySample(timestampMs = 0L, socFraction = 0.29, currentAmp = 4.0, voltageVolt = 4.4, temperatureC = 35.0, chargingStatus = ChargingStatus.CHARGING),
            CapacitySample(timestampMs = 80_000L, socFraction = 0.30, currentAmp = 4.0, voltageVolt = 4.4, temperatureC = 35.0, chargingStatus = ChargingStatus.CHARGING),
            CapacitySample(timestampMs = 160_000L, socFraction = 0.31, currentAmp = 4.0, voltageVolt = 4.4, temperatureC = 35.0, chargingStatus = ChargingStatus.CHARGING)
        )

        val segment = CoulombIntegrator.integrate(samples)
        assertTrue("80s 间隔在 180s 容差下覆盖率必须为 100%", segment.coverageRatio >= 0.99)
        assertTrue("80s 间隔必须正常累加电量", segment.chargeMah > 0.0)

        val candidate = ChargeCapacityEstimator.buildCandidate(
            sessionId = "chg_001",
            samples = samples,
            startSoc = 0.29,
            endSoc = 1.00,
            authoritativeChargeMah = 4421.0,
            authoritativeEnergyWh = 19.50
        )

        assertEquals(4421.0, candidate.chargeMah, 1e-6)
        assertEquals(19.50, candidate.energyWh, 1e-6)
        assertEquals(4421.0 / 0.71, candidate.fccObservedMah, 0.5)
        assertEquals(6226.76, candidate.fccObservedMah, 1.0)
        assertFalse("具备权威主账本电量时严禁误标记为排除", candidate.isExcluded)
    }

    /**
     * 验证低覆盖率充电样本会被准确排除，且同跨度样本采用无量纲相对方差加权时不被低估异常样本拉偏。
     */
    @Test
    fun testChargeCapacityEstimator_excludesPartialCoverageAndPreventsDqSquaredBias() {
        val partialSamples = listOf(
            CapacitySample(timestampMs = 0L, socFraction = 0.30, currentAmp = 1.05, voltageVolt = 4.2, temperatureC = 33.7, chargingStatus = ChargingStatus.CHARGING),
            CapacitySample(timestampMs = 60_000L, socFraction = 0.31, currentAmp = 1.05, voltageVolt = 4.2, temperatureC = 33.7, chargingStatus = ChargingStatus.CHARGING)
        )
        val rejected = ChargeCapacityEstimator.buildCandidate(
            sessionId = "partial_slow_charge",
            samples = partialSamples,
            startSoc = 0.30,
            endSoc = 0.91,
            authoritativeChargeMah = 1201.0,
            authoritativeEnergyWh = 4.6,
            authoritativeCoverageRatio = 0.30
        )
        assertTrue("连续采集覆盖率仅 30% 时必须被排除出模型", rejected.isExcluded)
        assertEquals(0.30, rejected.coverageRatio, 1e-6)

        val normal = FccCandidateSample(
            sessionId = "c1",
            channel = CapacityChannel.CHARGE,
            startSoc = 0.30,
            endSoc = 0.90,
            deltaSoc = 0.60,
            chargeMah = 3826.0,
            energyWh = 15.0,
            fccObservedMah = 6377.0,
            varianceMah2 = ChargeCapacityEstimator.calculateSampleVariance(3826.0, 0.60),
            coverageRatio = 1.0
        )
        val underestimated = FccCandidateSample(
            sessionId = "c2",
            channel = CapacityChannel.CHARGE,
            startSoc = 0.30,
            endSoc = 0.90,
            deltaSoc = 0.60,
            chargeMah = 1500.0,
            energyWh = 6.0,
            fccObservedMah = 2500.0,
            varianceMah2 = ChargeCapacityEstimator.calculateSampleVariance(1500.0, 0.60),
            coverageRatio = 1.0
        )
        val estimate = ChargeCapacityEstimator.estimateChannel(listOf(normal, underestimated))
        assertNotNull(estimate.fccQMah)
        // 无量纲相对精度 WLS 权重与单次表观容量绝对值平方解耦，同跨度同覆盖率均等加权约为 4438.5 mAh
        assertEquals(4438.5, estimate.fccQMah!!, 5.0)
    }

    /**
     * 验证移除放电校验限制后，纯充电通道按有效样本数与累计跨度正常进阶至 CONVERGED 与 STABLE。
     */
    @Test
    fun testChargeCapacityEstimator_maturityProgressionWithoutDischargeChannel() {
        val emptyEstimate = ChargeCapacityEstimator.estimateChannel(emptyList())
        assertEquals(LearningMaturity.PENDING, ChargeCapacityEstimator.evaluateMaturity(emptyEstimate))

        val twoSamples = (1..2).map { idx ->
            FccCandidateSample("c$idx", CapacityChannel.CHARGE, 0.30, 0.80, 0.50, 3200.0, 13.0, 6400.0, 400.0)
        }
        val initialEst = ChargeCapacityEstimator.estimateChannel(twoSamples)
        assertEquals(LearningMaturity.INITIAL, ChargeCapacityEstimator.evaluateMaturity(initialEst))

        val threeSamples = (1..3).map { idx ->
            FccCandidateSample("c$idx", CapacityChannel.CHARGE, 0.25, 0.85, 0.60, 3840.0, 15.6, 6400.0, 400.0)
        }
        val convergedEst = ChargeCapacityEstimator.estimateChannel(threeSamples)
        assertEquals(LearningMaturity.CONVERGED, ChargeCapacityEstimator.evaluateMaturity(convergedEst))
        assertEquals(Confidence.MEDIUM, convergedEst.confidence)

        val sixSamples = (1..6).map { idx ->
            FccCandidateSample(
                sessionId = "s$idx",
                channel = CapacityChannel.CHARGE,
                startSoc = 0.20,
                endSoc = 0.80,
                deltaSoc = 0.60,
                chargeMah = 3840.0,
                energyWh = 15.6,
                fccObservedMah = 6400.0,
                varianceMah2 = 400.0,
                endpointQuality = FullEndpointQuality.GOOD
            )
        }
        val stableEst = ChargeCapacityEstimator.estimateChannel(sixSamples)
        assertEquals(LearningMaturity.STABLE, ChargeCapacityEstimator.evaluateMaturity(stableEst))
        assertEquals(Confidence.HIGH, stableEst.confidence)
        assertFalse(stableEst.details.contains("未校准"))
    }

    /**
     * 验证充足的充电自学习结果（>=3条且跨度>=80%）优先于硬件直读 FCC 并进入 CONVERGED / STABLE_TRACKING。
     */
    @Test
    fun testBatteryCapacityManager_priorityOrder_convergedChargeBeatsHardwareFcc() {
        val convergedSamples = (1..4).map { idx ->
            FccCandidateSample("c$idx", CapacityChannel.CHARGE, 0.20, 0.85, 0.65, 4211.0, 17.5, 6479.0, 400.0)
        }
        val chargeEstimate = ChargeCapacityEstimator.estimateChannel(convergedSamples)

        val (effectiveFcc, sourceTier, maturity) = BatteryCapacityManager.resolveEffectiveCapacityEstimate(
            chargeEstimate = chargeEstimate,
            hardwareFccMah = 7850f,
            designCapMah = 8000.0
        )

        assertEquals(6479.0, effectiveFcc!!, 5.0)
        assertEquals(CapacitySourceTier.MULTI_SESSION_LEARNED, sourceTier)
        assertEquals(MaturityLevel.CONVERGED, maturity)
    }

    /**
     * 验证充电自学习处于初步观察阶段（1~2条）时，合理的硬件电量计直读 FCC 优先作为主容量基准。
     */
    @Test
    fun testBatteryCapacityManager_priorityOrder_hardwareFccBeatsPreliminaryCharge() {
        val preliminarySamples = listOf(
            FccCandidateSample("c1", CapacityChannel.CHARGE, 0.30, 0.80, 0.50, 3250.0, 13.0, 6500.0, 400.0)
        )
        val chargeEstimate = ChargeCapacityEstimator.estimateChannel(preliminarySamples)

        val (effectiveFcc, sourceTier, maturity) = BatteryCapacityManager.resolveEffectiveCapacityEstimate(
            chargeEstimate = chargeEstimate,
            hardwareFccMah = 7400f,
            designCapMah = 8000.0
        )

        assertEquals(7400.0, effectiveFcc!!, 0.1)
        assertEquals(CapacitySourceTier.HARDWARE_VERIFIED, sourceTier)
        assertEquals(MaturityLevel.CONVERGED, maturity)
    }

    /**
     * 验证无硬件直读数据时，初步观察充电自学习、设计容量降级与全缺失返回 null 的基准优先级链路。
     */
    @Test
    fun testBatteryCapacityManager_priorityOrder_preliminaryChargeAndDesignFallbackAndNull() {
        val preliminaryEst = ChargeCapacityEstimator.estimateChannel(
            listOf(FccCandidateSample("c1", CapacityChannel.CHARGE, 0.30, 0.80, 0.50, 3250.0, 13.0, 6500.0, 400.0))
        )
        val (prelimFcc, prelimTier, prelimMat) = BatteryCapacityManager.resolveEffectiveCapacityEstimate(
            chargeEstimate = preliminaryEst,
            hardwareFccMah = null,
            designCapMah = 8000.0
        )
        assertEquals(6500.0, prelimFcc!!, 0.1)
        assertEquals(CapacitySourceTier.MULTI_SESSION_LEARNED, prelimTier)
        assertEquals(MaturityLevel.INITIAL_OBSERVATION, prelimMat)

        val emptyEst = ChargeCapacityEstimator.estimateChannel(emptyList())
        val (designFcc, designTier, designMat) = BatteryCapacityManager.resolveEffectiveCapacityEstimate(
            chargeEstimate = emptyEst,
            hardwareFccMah = null,
            designCapMah = 8000.0
        )
        assertEquals(8000.0, designFcc!!, 0.1)
        assertEquals(CapacitySourceTier.DESIGN_SPEC_PROFILE, designTier)
        assertEquals(MaturityLevel.PENDING, designMat)

        val (missingFcc, _, missingMat) = BatteryCapacityManager.resolveEffectiveCapacityEstimate(
            chargeEstimate = emptyEst,
            hardwareFccMah = null,
            designCapMah = null
        )
        assertNull(missingFcc)
        assertEquals(MaturityLevel.PENDING, missingMat)
    }

    /**
     * 验证硬件直读 FCC 合理性范围拦截（排除单电芯上报半值或越界无效值）及交叉偏差率计算。
     */
    @Test
    fun testBatteryCapacityManager_hardwareFccPlausibilityAndDeviation() {
        // 8000 mAh 双电芯机型若硬件仅上报 3800 mAh (0.475 < 0.65)，应判为无效
        assertNull(BatteryCapacityManager.sanitizePlausibleHardwareFcc(3800f, 8000.0))
        assertEquals(7400.0, BatteryCapacityManager.sanitizePlausibleHardwareFcc(7400f, 8000.0)!!, 0.1)

        val result = CapacityEstimateResult(
            remainingChargeMah = 3200.0,
            remainingEnergyWh = 12.32,
            fullChargeCapacityMah = 6400.0,
            designCapacityMah = 8000.0,
            sohPercent = 80.0,
            currentSoc = 50,
            sourceTier = CapacitySourceTier.MULTI_SESSION_LEARNED,
            maturityLevel = MaturityLevel.CONVERGED,
            validSessionCount = 4,
            chargeSessionCount = 4,
            totalSocSpanCovered = 220,
            dispersionCoefficientPercent = 1.5,
            confidenceIntervalMah = 40.0,
            fullEnergyWh = 24.64,
            energySourceTier = EnergySourceTier.NOMINAL_VOLTAGE,
            endpointQuality = FullEndpointQuality.EXCELLENT,
            hardwareFccMah = 7400.0,
            learnedChargeFccMah = 6400.0
        )
        val devPercent = result.getHardwareDeviationPercent()
        assertNotNull(devPercent)
        // |6400 - 7400| / 6900 * 100 = 14.4927%
        assertEquals(14.49, devPercent!!, 0.05)
    }

    /**
     * 验证容量自学习默认筛选参数常量已设定为门限 > 60% 且最近 5 条有效数据。
     */
    @Test
    fun testBatteryCapacityManager_defaultFilterConstants() {
        assertEquals(60, BatteryCapacityManager.DEFAULT_EFFECTIVE_SOC_THRESHOLD)
        assertEquals(5, BatteryCapacityManager.DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT)
    }
}
