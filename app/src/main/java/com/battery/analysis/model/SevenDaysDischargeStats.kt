package com.battery.analysis.model

/**
 * 累积 10 天物理使用时间核心放电速度、实际统计时长与满电续航统计实体类（保留既有类名与字段名以保持兼容）。
 * 封装亮屏、息屏与全局三个独立维度的累积 10 天（240 小时）使用时间加权平均放电速率（%/h）、实际有效累积物理时长（毫秒）及满电理论可用时长（毫秒）。
 *
 * @property screenOnDischargeRatePercentPerHour 亮屏累积 10 天加权平均放电速度（单位：%/h），数据缺失时为 null
 * @property screenOffDischargeRatePercentPerHour 息屏累积 10 天加权平均放电速度（单位：%/h），数据缺失时为 null
 * @property globalDischargeRatePercentPerHour 全局累积 10 天加权平均放电速度（单位：%/h），数据缺失时为 null
 * @property screenOnDurationMs 亮屏实际累积有效统计时长（单位：毫秒，上限 10 天使用时长），无数据时为 null
 * @property screenOffDurationMs 息屏实际累积有效统计时长（单位：毫秒，上限 10 天待机时长），无数据时为 null
 * @property globalDurationMs 全局实际累积有效统计时长（单位：毫秒，上限 10 天使用时长），无数据时为 null
 * @property fullChargeScreenOnDurationMs 基于累积亮屏放电速度推算的充满电理论连续亮屏使用时长（单位：毫秒），数据缺失时为 null
 * @property fullChargeScreenOffDurationMs 基于累积息屏放电速度推算的充满电理论待机时长（单位：毫秒），数据缺失时为 null
 * @property fullChargeGlobalDurationMs 基于累积全局放电速度推算的充满电理论综合使用时长（模式1全局加权，单位：毫秒），数据缺失时为 null
 * @property sceneScreenOnRatio 统计窗口内真实日常亮屏时间占比（取值 0.0f ~ 1.0f），无数据时为 null
 * @property sceneCompositeRatePercentPerHour 模式2场景融合加权放电速率（单位：%/h），数据缺失时为 null
 * @property fullChargeSceneCompositeDurationMs 模式2基于日常亮屏与待机场景占空比融合推算的充满电理论综合续航时长（单位：毫秒），数据缺失时为 null
 * @property v2Result 阶段一升级的满电续航算法（v2.0）综合运算结果实体 [com.battery.analysis.domain.estimator.model.FullChargeRuntimeResult]，未启用或无结果时为 null
 */
data class SevenDaysDischargeStats(
    val screenOnDischargeRatePercentPerHour: Float? = null,
    val screenOffDischargeRatePercentPerHour: Float? = null,
    val globalDischargeRatePercentPerHour: Float? = null,
    val screenOnDurationMs: Long? = null,
    val screenOffDurationMs: Long? = null,
    val globalDurationMs: Long? = null,
    val fullChargeScreenOnDurationMs: Long? = null,
    val fullChargeScreenOffDurationMs: Long? = null,
    val fullChargeGlobalDurationMs: Long? = null,
    val sceneScreenOnRatio: Float? = null,
    val sceneCompositeRatePercentPerHour: Float? = null,
    val fullChargeSceneCompositeDurationMs: Long? = null,
    val v2Result: com.battery.analysis.domain.estimator.model.FullChargeRuntimeResult? = null
) {
    companion object {
        /** 历史数据可作为弱先验进入多时间尺度融合的最小有效时长门槛（10 分钟，单位：毫秒） */
        const val MIN_HISTORY_PRIOR_DURATION_MS: Long = 600_000L

        /** 亮屏历史数据升级为权威锚定大样本所需的最小有效时长门槛（1 小时，单位：毫秒） */
        const val AUTHORITATIVE_SCREEN_ON_DURATION_MS: Long = 3_600_000L

        /** 息屏历史数据升级为权威锚定大样本所需的最小有效时长门槛（2 小时，单位：毫秒） */
        const val AUTHORITATIVE_SCREEN_OFF_DURATION_MS: Long = 7_200_000L

        /** 全局历史数据升级为权威锚定大样本所需的最小有效时长门槛（4 小时，单位：毫秒） */
        const val AUTHORITATIVE_GLOBAL_DURATION_MS: Long = 14_400_000L

        /** 亮屏历史数据达到成熟大样本、不再受本次会话时长反超约束的门槛（3 小时，单位：毫秒） */
        const val MATURE_SCREEN_ON_DURATION_MS: Long = 3L * 3_600_000L

        /** 息屏历史数据达到成熟大样本、不再受本次会话时长反超约束的门槛（6 小时，单位：毫秒） */
        const val MATURE_SCREEN_OFF_DURATION_MS: Long = 6L * 3_600_000L

        /** 全局历史数据达到成熟大样本、不再受本次会话时长反超约束的门槛（12 小时，单位：毫秒） */
        const val MATURE_GLOBAL_DURATION_MS: Long = 12L * 3_600_000L
    }

    /**
     * 获取指定维度（亮屏/息屏/全局）用于长期统计的有效历史物理时长。
     * 若分项时长缺失但 v2 模型因总历史不足 10 分钟而熔断，则返回熔断记录的真实总时长以防漏判残缺历史。
     *
     * @param rowType 维度分类标识（[com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON] 等）
     * @return 该维度有效的长期历史累积时长（单位：毫秒），未知时返回 null
     */
    fun getEffectiveLongDurationMs(rowType: Int): Long? {
        val rawDur = when (rowType) {
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON ->
                v2Result?.screenOnEffectiveMs
                    ?: screenOnDurationMs
                    ?: v2Result?.profile?.screenOnMs?.takeIf { it > 0L }
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF ->
                v2Result?.screenOffEffectiveMs
                    ?: screenOffDurationMs
                    ?: v2Result?.profile?.screenOffMs?.takeIf { it > 0L }
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL ->
                v2Result?.effectiveDischargeDurationMs?.takeIf { it > 0L }
                    ?: v2Result?.effectiveHistoryMs?.takeIf { it > 0L }
                    ?: globalDurationMs
            else -> null
        }
        if (rawDur != null) {
            return rawDur
        }
        val v2HistoryMs = v2Result?.effectiveHistoryMs
        return if (v2HistoryMs != null && v2HistoryMs in 1L until MIN_HISTORY_PRIOR_DURATION_MS) {
            v2HistoryMs
        } else {
            null
        }
    }

    /**
     * 判断指定维度是否存在可作为多时间尺度弱先验的历史数据。
     * 严格拦截不足 10 分钟的残缺历史记录（如重装或插拔调试留下的 01m 记录），严禁其污染预测模型。
     *
     * @param rowType 维度分类标识（[com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON] 等）
     * @return 若存在有效有限正数的历史功耗或速率且满足最小时长门槛则返回 true，否则返回 false
     */
    fun hasUsableHistoryPrior(rowType: Int): Boolean {
        val hasValue = when (rowType) {
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON ->
                (v2Result?.predictedScreenOnPowerWatts?.let { it.isFinite() && it > 0.0 } == true) ||
                    (screenOnDischargeRatePercentPerHour?.let { it.isFinite() && it > 0f } == true)
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF ->
                (v2Result?.predictedScreenOffPowerWatts?.let { it.isFinite() && it > 0.0 } == true) ||
                    (screenOffDischargeRatePercentPerHour?.let { it.isFinite() && it > 0f } == true)
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL ->
                (v2Result?.predictedPowerWatts?.let { it.isFinite() && it > 0.0 } == true) ||
                    (globalDischargeRatePercentPerHour?.let { it.isFinite() && it > 0f } == true)
            else -> false
        }
        if (!hasValue) return false
        val v2HistoryMs = v2Result?.effectiveHistoryMs
        if (v2HistoryMs != null && v2HistoryMs in 1L until MIN_HISTORY_PRIOR_DURATION_MS) {
            return false
        }
        val durMs = getEffectiveLongDurationMs(rowType)
        if (durMs != null && durMs < MIN_HISTORY_PRIOR_DURATION_MS) {
            return false
        }
        return true
    }

    /**
     * 判断指定维度的长期历史数据是否足以作为权威锚定基准（锁定基准功率与平滑器记忆）。
     * 早期少量历史（如 10m~59m）或尚未成熟且短于当前本次实测时长的历史，仅可作为弱先验按权重融合，绝不允许锁死覆盖成熟实测。
     *
     * @param rowType 维度分类标识（[com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON] 等）
     * @param currentSessionDurationMs 当前正在进行或本次滑动窗口的有效观测时长（单位：毫秒，默认 0L）
     * @return 若该维度历史数据达到权威锚定标准则返回 true，否则返回 false
     */
    fun isLongTermDimensionAuthoritative(
        rowType: Int,
        currentSessionDurationMs: Long = 0L
    ): Boolean {
        if (!hasUsableHistoryPrior(rowType)) return false
        val durMs = getEffectiveLongDurationMs(rowType)
        if (durMs == null) {
            val v2 = v2Result ?: return true
            if (v2.effectiveHistoryMs in 1L until MIN_HISTORY_PRIOR_DURATION_MS) return false
            return v2.dataSufficiency != com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.INSUFFICIENT
        }
        // 兼容显式标记为 SUFFICIENT 且 >= 1h 的全局历史结果桩
        if (rowType == com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL &&
            durMs == v2Result?.effectiveHistoryMs &&
            v2Result?.dataSufficiency == com.battery.analysis.domain.estimator.model.DataSufficiencyLevel.SUFFICIENT &&
            durMs >= 3_600_000L &&
            currentSessionDurationMs <= durMs
        ) {
            return true
        }
        val (authThresholdMs, matureThresholdMs) = when (rowType) {
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON ->
                AUTHORITATIVE_SCREEN_ON_DURATION_MS to MATURE_SCREEN_ON_DURATION_MS
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF ->
                AUTHORITATIVE_SCREEN_OFF_DURATION_MS to MATURE_SCREEN_OFF_DURATION_MS
            com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL ->
                AUTHORITATIVE_GLOBAL_DURATION_MS to MATURE_GLOBAL_DURATION_MS
            else -> AUTHORITATIVE_SCREEN_ON_DURATION_MS to MATURE_SCREEN_ON_DURATION_MS
        }
        if (durMs < authThresholdMs) return false
        if (durMs < matureThresholdMs && currentSessionDurationMs > durMs) return false
        return true
    }

    /**
     * 判断当前统计实体是否包含真实有效的长期权威放电历史数据（任意核心维度达到权威门槛）。
     *
     * @return 若亮屏、息屏或全局任一维度达到权威锚定标准则返回 true，否则返回 false
     */
    fun hasAuthoritativeLongTermData(): Boolean {
        return isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_ON) ||
            isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_SCREEN_OFF) ||
            isLongTermDimensionAuthoritative(com.battery.analysis.util.BatteryEnergyCalculator.ROW_GLOBAL)
    }
}
