package com.battery.analysis

import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.model.CapacityEstimateResult
import com.battery.analysis.model.CapacitySourceTier
import com.battery.analysis.model.EnergySourceTier
import com.battery.analysis.model.MaturityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 电池满充与剩余能量（Wh）标称平台折算及数据源校准输出单元测试。
 */
class BatteryCapacityEnergyFusionTest {

    /**
     * 测试当 fullEnergyWh 为 null 时，getFormattedFullEnergy() 应基于 (FCC * 3.85) / 1000 自动折算格式化。
     */
    @Test
    fun testNominalFallbackFormatting() {
        val fcc = 6247.0
        val result = CapacityEstimateResult(
            remainingChargeMah = 5559.0,
            remainingEnergyWh = (5559.0 * 3.85) / 1000.0,
            fullChargeCapacityMah = fcc,
            designCapacityMah = 8000.0,
            sohPercent = (fcc / 8000.0) * 100.0,
            currentSoc = 89,
            sourceTier = CapacitySourceTier.MULTI_SESSION_LEARNED,
            maturityLevel = MaturityLevel.CONVERGED,
            validSessionCount = 3,
            chargeSessionCount = 3,
            totalSocSpanCovered = 180,
            dispersionCoefficientPercent = 1.5,
            confidenceIntervalMah = 30.0,
            fullEnergyWh = null,
            energySourceTier = EnergySourceTier.NOMINAL_VOLTAGE,
            endpointQuality = FullEndpointQuality.GOOD
        )

        // 6247 * 3.85 / 1000 = 24.05095 -> 24.05 Wh
        assertEquals("6247 mAh", result.getFormattedFcc())
        assertEquals("24.05 Wh", result.getFormattedFullEnergy())
        assertEquals("21.40 Wh", result.getFormattedRemainingEnergy())
        assertEquals(EnergySourceTier.NOMINAL_VOLTAGE, result.energySourceTier)
        assertNull(result.getHardwareDeviationPercent())
    }

    /**
     * 测试显式提供基于有效 FCC 折算的满充能量与硬件交叉偏差计算。
     */
    @Test
    fun testChargeLearnedNominalEnergyAndHardwareCrossCheck() {
        val fcc = 6500.0
        val fullWh = (fcc * 3.85) / 1000.0
        val result = CapacityEstimateResult(
            remainingChargeMah = 3250.0,
            remainingEnergyWh = fullWh * 0.5,
            fullChargeCapacityMah = fcc,
            designCapacityMah = 8000.0,
            sohPercent = 81.25,
            currentSoc = 50,
            sourceTier = CapacitySourceTier.MULTI_SESSION_LEARNED,
            maturityLevel = MaturityLevel.STABLE_TRACKING,
            validSessionCount = 6,
            chargeSessionCount = 6,
            totalSocSpanCovered = 360,
            dispersionCoefficientPercent = 1.2,
            confidenceIntervalMah = 25.0,
            fullEnergyWh = fullWh,
            energySourceTier = EnergySourceTier.NOMINAL_VOLTAGE,
            endpointQuality = FullEndpointQuality.EXCELLENT,
            hardwareFccMah = 6630.0,
            learnedChargeFccMah = fcc
        )

        assertEquals("25.03 Wh", result.getFormattedFullEnergy())
        assertEquals(EnergySourceTier.NOMINAL_VOLTAGE, result.energySourceTier)
        // |6500 - 6630| / 6565 * 100 = 1.980%
        assertEquals(1.98, result.getHardwareDeviationPercent()!!, 0.05)
    }
}
