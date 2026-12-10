package com.battery.analysis.domain.capacity.model

/**
 * 充电工作状态枚举。
 */
enum class ChargingStatus {
    /** 正在充电 */
    CHARGING,
    /** 正在放电 */
    DISCHARGING,
    /** 已充满 */
    FULL,
    /** 未在充电 */
    NOT_CHARGING,
    /** 未知状态 */
    UNKNOWN
}

/**
 * 充电容量学习成熟度状态机枚举。
 */
enum class LearningMaturity {
    /** 数据积累中，无合格样本 */
    PENDING,
    /** 少量样本形成初步估计，置信度低或样本未充分覆盖 */
    INITIAL,
    /** 多个独立充电会话样本自洽收敛 */
    CONVERGED,
    /** 长期持续稳定一致，覆盖充分充电周期 */
    STABLE
}

/**
 * 估计置信度等级枚举。
 */
enum class Confidence {
    /** 低置信度 */
    LOW,
    /** 中置信度 */
    MEDIUM,
    /** 高置信度 */
    HIGH
}

/**
 * 容量学习通道枚举。
 */
enum class CapacityChannel {
    /** 充电容量主学习通道 */
    CHARGE
}

/**
 * 满充端点质量评级枚举。
 */
enum class FullEndpointQuality {
    /** 优秀：电压达标、电流进入末期锥形递减、系统状态转 FULL */
    EXCELLENT,
    /** 良好：具备明确的电量计满充标识或平稳末期 */
    GOOD,
    /** 一般：仅有系统 status=FULL，无精细电流/电压终止标志 */
    FAIR,
    /** 较差：充途中拔出，端点不稳定 */
    POOR,
    /** 未知/未满充 */
    UNKNOWN
}

/**
 * 统一标准化实时采样点数据实体。
 *
 * @property timestampMs 单调或绝对时间戳（ms）
 * @property socFraction 0.0 ~ 1.0 的 SOC 比例值
 * @property currentAmp 电池端标准化净电流（A）：充电时为正 I_charge > 0
 * @property voltageVolt 电池端标准化电压（V）
 * @property temperatureC 电芯温度（℃）
 * @property isScreenOn 是否亮屏
 * @property chargingStatus 当前充电状态 [ChargingStatus]
 * @property currentSource 电流读取源标识
 * @property socSource SOC 读取源标识
 * @property chargeCounterUah 硬件库仑计读数（uAh，可选）
 */
data class CapacitySample(
    val timestampMs: Long,
    val socFraction: Double?,
    val currentAmp: Double?,
    val voltageVolt: Double?,
    val temperatureC: Double?,
    val isScreenOn: Boolean = false,
    val chargingStatus: ChargingStatus = ChargingStatus.UNKNOWN,
    val currentSource: String = "",
    val socSource: String = "",
    val chargeCounterUah: Long? = null
)

/**
 * 梯形微积分切段聚合结果实体。
 *
 * @property chargeMah 积分净电荷量（mAh）
 * @property energyWh 积分净能量（Wh）
 * @property validDurationSec 有效积分时长（秒）
 * @property expectedDurationSec 期望总时长（秒）
 * @property maxGapSec 最大相邻采样间隔（秒）
 * @property coverageRatio 采样时间覆盖率（0.0 ~ 1.0）
 * @property avgVoltageVolts 加权平均工作电压（V）
 * @property avgTemperatureC 加权平均电芯温度（℃）
 */
data class IntegratedSegment(
    val chargeMah: Double,
    val energyWh: Double,
    val validDurationSec: Double,
    val expectedDurationSec: Double,
    val maxGapSec: Double,
    val coverageRatio: Double,
    val avgVoltageVolts: Double? = null,
    val avgTemperatureC: Double? = null
)

/**
 * 单次充电会话生成的容量候选样本实体。
 *
 * @property sessionId 唯一会话 ID
 * @property channel 容量学习通道 [CapacityChannel]
 * @property startSoc 会话有效起始 SOC（0.0 ~ 1.0）
 * @property endSoc 会话有效结束 SOC（0.0 ~ 1.0）
 * @property deltaSoc 会话有效 SOC 跨度（0.0 ~ 1.0）
 * @property chargeMah 有效区间测得的净物理电荷量（mAh）
 * @property energyWh 有效区间测得的物理能量（Wh）
 * @property fccObservedMah 本次会话推算出的满充容量单点观测值（mAh）
 * @property varianceMah2 基于一阶泰勒展开误差传递的方差评估值（mAh^2）
 * @property avgVoltageVolts 平均工作电压（V）
 * @property avgTemperatureC 加权平均温度（℃）
 * @property maxTemperatureC 最高温度（℃）
 * @property durationSec 有效积分持续秒数
 * @property coverageRatio 采样时间覆盖率（0.0 ~ 1.0）
 * @property endpointQuality 满充端点质量评级 [FullEndpointQuality]
 * @property isExcluded 是否被质检过滤器排除
 * @property exclusionReason 被排除的具体原因说明
 */
data class FccCandidateSample(
    val sessionId: String,
    val channel: CapacityChannel,
    val startSoc: Double,
    val endSoc: Double,
    val deltaSoc: Double,
    val chargeMah: Double,
    val energyWh: Double,
    val fccObservedMah: Double,
    val varianceMah2: Double,
    val avgVoltageVolts: Double? = null,
    val avgTemperatureC: Double? = null,
    val maxTemperatureC: Double? = null,
    val durationSec: Double = 0.0,
    val coverageRatio: Double = 1.0,
    val endpointQuality: FullEndpointQuality = FullEndpointQuality.UNKNOWN,
    val isExcluded: Boolean = false,
    val exclusionReason: String = ""
)

/**
 * 充电容量通道独立估计输出结果实体。
 *
 * @property channel 容量学习通道 [CapacityChannel]
 * @property fccQMah 推算的满充容量（mAh，无合格样本时为 null）
 * @property uncertaintyMah 不确定度标准差（mAh，无合格样本时为 null）
 * @property sampleCount 参与估计的有效样本数
 * @property totalSocSpan 累计覆盖的 SOC 跨度比例（如 2.40 表示 240%）
 * @property avgTemperatureC 跨度加权平均温度（℃）
 * @property confidence 估计置信度等级 [Confidence]
 * @property endpointQuality 代表性满充端点质量评级 [FullEndpointQuality]
 * @property details 可读的统计摘要信息
 */
data class FccChannelEstimate(
    val channel: CapacityChannel,
    val fccQMah: Double?,
    val uncertaintyMah: Double?,
    val sampleCount: Int,
    val totalSocSpan: Double,
    val avgTemperatureC: Double? = null,
    val confidence: Confidence = Confidence.LOW,
    val endpointQuality: FullEndpointQuality? = null,
    val details: String = ""
)
