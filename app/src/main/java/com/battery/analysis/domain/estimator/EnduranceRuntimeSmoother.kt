package com.battery.analysis.domain.estimator

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 电池剩余续航时间时序连续平滑器（Endurance Runtime Smoother）。
 * 针对亮屏（Screen-On）、息屏（Screen-Off）与全局（Global）放电维度独立维护时序状态，
 * 基于真实物理挂钟时间的自然流逝实施单向递减衰减，并结合 [PowerStateDetector] 的工况突变识别
 * 与非对称自适应阻尼滤波（Asymmetric Adaptive Damping），彻底消除同一分钟内刷新跳变与续航倒涨缺陷，
 * 保障剩余续航在真实物理做功下的平滑单调与线性下降。
 *
 * 核心物理准则与控制工程设计：
 * 1. 真实挂钟时间单向扣除：在无新工况突变与能量未注入时，系统真实流逝的时间 Δt 刚性从剩余续航中线性扣除；
 * 2. 刚性单向非递增准则（Monotonic Non-Increasing）：在未充能（无外源物理电量注入）的前提下，剩余续航在物理上
 *    只能单向减少，绝不倒涨；轻载工况仅通过动态能耗流速减缓消耗，坚决禁止表显时间逆向倒流或升高；
 * 3. 重载工况敏捷阻尼收敛：当设备确立进入重载（isRegimeChanging == true）时，缩短收敛时间常数，平滑但敏捷地跟进高功耗；
 * 4. 纯物理能量注入自适应重基准（去拔电会话化）：通过感知物理电量 SOC 的增加自动识别外源充能，以全新物理能量确立基线，无需任何外部充电状态入侵；
 * 5. 零假数据原则：数据缺失或瞬时推算不可用时如实返回 null，绝不伪造硬编码占位数据。
 */
class EnduranceRuntimeSmoother {

    companion object {
        /** 亮屏放电维度标识 */
        const val DIMENSION_SCREEN_ON = 1

        /** 息屏待机放电维度标识 */
        const val DIMENSION_SCREEN_OFF = 2

        /** 全局综合放电维度标识 */
        const val DIMENSION_GLOBAL = 3

        /** 稳态放电时间常数（秒）：300 秒（5 分钟），用于稳态微小噪声滤波 */
        private const val TAU_STEADY_SEC = 300.0

        /** 重载突变响应时间常数（秒）：45 秒，用于重载确认后敏捷平滑跟进 */
        private const val TAU_HEAVY_SEC = 45.0

        /** 确认物理充能注入的最小电量增量容限（百分比）：0.5%，彻底消除电芯开路电压回弹与浮点精度噪声 */
        private const val MIN_INFLUX_BATTERY_PERCENT_DIFF = 0.5f

        /** 异常挂钟时间跳变上限（毫秒）：24 小时，用于识别修改系统时间或长期休眠唤醒 */
        private const val MAX_VALID_ELAPSED_MS = 24 * 3600_000L

        @Volatile
        private var instance: EnduranceRuntimeSmoother? = null

        /**
         * 获取时序连续平滑器的全局单例实例。
         *
         * @return 单例实体 [EnduranceRuntimeSmoother]
         */
        fun getInstance(): EnduranceRuntimeSmoother {
            return instance ?: synchronized(this) {
                instance ?: EnduranceRuntimeSmoother().also { instance = it }
            }
        }
    }

    /**
     * 单维度内部平滑时序状态数据包。
     *
     * @property lastSmoothedRemainingMs 上次输出的平滑后剩余续航毫秒数
     * @property lastTimestampMs 上次计算时的系统物理挂钟时间戳（毫秒）
     * @property lastBatteryLevel 上次记录的电池剩余百分比
     * @property hasAuthoritativeLongTerm 上次基准是否由完整权威的 7 天历史大样本驱动
     * @property lastActiveDurationMs 上次记录的本维度累计物理活跃做功时长（毫秒，用于隔离跨状态时间流逝）
     */
    private data class DimensionState(
        val lastSmoothedRemainingMs: Long,
        val lastTimestampMs: Long,
        val lastBatteryLevel: Float?,
        val hasAuthoritativeLongTerm: Boolean = false,
        val lastActiveDurationMs: Long? = null
    )

    /** 独立维度的时序平滑状态缓存字典 */
    private val dimensionStates = mutableMapOf<Int, DimensionState>()

    /**
     * 重置所有维度的平滑状态与时序记忆。
     * 通常在系统插入充电器、拔电进入新会话、或手动清理缓存时调用。
     */
    @Synchronized
    fun reset() {
        dimensionStates.clear()
    }

    /**
     * 单独重置指定维度的平滑状态。
     *
     * @param dimension 维度标识（[DIMENSION_SCREEN_ON], [DIMENSION_SCREEN_OFF], [DIMENSION_GLOBAL]）
     */
    @Synchronized
    fun resetDimension(dimension: Int) {
        dimensionStates.remove(dimension)
    }

    /**
     * 对瞬时物理模型推算的剩余续航毫秒数执行时序连续与非对称阻尼平滑。
     * 支持动态能耗流速缩放（Dynamic Drain Rate Scaling）：
     * 依据即时做功功率与稳态习惯基准功率的比值 [drainRateMultiplier]，按比例缩放时间流逝衰减速度。
     * 重载工况（如 3D 游戏）以加速流速（如 3x）消耗剩余时间，轻载工况（如看电子书）以减速流速（如 0.6x）节省时间消耗，
     * 既忠实反映电池真实能量消耗，又杜绝 5 分钟短时游戏将整天剩余续航断崖式拉崩的短视外推缺陷。
     *
     * @param dimension 放电维度标识（如 [DIMENSION_SCREEN_ON] 等）
     * @param rawTargetRemainingMs 瞬时物理推算的原始目标剩余续航（单位：毫秒，若无数据传入 null）
     * @param currentTimestampMs 当前物理挂钟时间戳（单位：毫秒）
     * @param isRegimeChanging 当前是否确立处于持续工况突变跃迁状态（来自 [PowerStateDetector]）
     * @param recoveryDecayRatio 当前是否处于退出突变后的连续衰减过渡期（来自 [PowerStateDetector]）
     * @param batteryLevelPercent 当前电池剩余电量百分比（0.0 ~ 100.0，可选，用于感知外源物理充能注入）
     * @param drainRateMultiplier 动态能耗流速倍率（即时做功功率 / 基准稳态功率，默认 1.0）
     * @param hasAuthoritativeLongTerm 本次预测是否基于完整权威的 7 天历史大样本习惯支撑
     * @param activeDurationMs 本维度当前统计周期内真实累计的物理活跃时长（毫秒，可选，用于严格隔离亮屏与息屏各自流逝，杜绝跨态误扣）
     * @return 经过动态流速递减与工况阻尼平滑后的最终剩余续航毫秒数，数据不可用时如实返回 null
     */
    @Synchronized
    fun smoothRemainingRuntime(
        dimension: Int,
        rawTargetRemainingMs: Long?,
        currentTimestampMs: Long,
        isRegimeChanging: Boolean = false,
        recoveryDecayRatio: Double = 0.0,
        batteryLevelPercent: Float? = null,
        drainRateMultiplier: Double = 1.0,
        hasAuthoritativeLongTerm: Boolean = false,
        activeDurationMs: Long? = null
    ): Long? {
        // 原始推算值无效时，如实返回 null
        if (rawTargetRemainingMs == null || rawTargetRemainingMs <= 0L) {
            return null
        }

        val prevState = dimensionStates[dimension]

        // 首次进入或历史状态不存在时，以物理实测值为初态确立基线
        if (prevState == null) {
            dimensionStates[dimension] = DimensionState(
                lastSmoothedRemainingMs = rawTargetRemainingMs,
                lastTimestampMs = currentTimestampMs,
                lastBatteryLevel = batteryLevelPercent,
                hasAuthoritativeLongTerm = hasAuthoritativeLongTerm,
                lastActiveDurationMs = activeDurationMs
            )
            return rawTargetRemainingMs
        }

        // 核心物理第一性原理：检测能量外源注入（电池被充入电量，电量百分比显著增加）或新周期重置（活跃时长回退）
        // 增加 0.5% 物理迟滞门限，彻底消除电芯开路电压自然回弹与浮点精度噪声
        val isEnergyInjected = batteryLevelPercent != null &&
                prevState.lastBatteryLevel != null &&
                (batteryLevelPercent - prevState.lastBatteryLevel) >= MIN_INFLUX_BATTERY_PERCENT_DIFF
        val isNewDischargeCycle = activeDurationMs != null &&
                prevState.lastActiveDurationMs != null &&
                activeDurationMs < prevState.lastActiveDurationMs

        if (isEnergyInjected || isNewDischargeCycle) {
            dimensionStates[dimension] = DimensionState(
                lastSmoothedRemainingMs = rawTargetRemainingMs,
                lastTimestampMs = currentTimestampMs,
                lastBatteryLevel = batteryLevelPercent,
                hasAuthoritativeLongTerm = hasAuthoritativeLongTerm || prevState.hasAuthoritativeLongTerm,
                lastActiveDurationMs = activeDurationMs
            )
            return rawTargetRemainingMs
        }

        // 核心控制工程准则：检测算法模型权威基线升级（Authoritative Baseline Upgrade）
        // 若上次平滑基准是在缺失 7 天历史大样本（无长期习惯）的退化状态下确立的（如冷启动首次粗暴推算），
        // 而本次计算迎来了权威 7 天大样本（具备长期习惯支撑），此跃迁属于测量模型精度的质变升级。
        // 为保障单向非递增准则：若权威模型计算出剩余续航更短（纠正了早期的虚高乐观预测），允许立即平滑重基准对齐；
        // 若权威模型计算值反而更高，则严禁表显逆向跳涨，保持以已输出值单向自然衰减，同时更新权威标记 hasAuthoritativeLongTerm = true。
        val isAuthoritativeUpgrade = !prevState.hasAuthoritativeLongTerm && hasAuthoritativeLongTerm
        if (isAuthoritativeUpgrade) {
            val upgradedRemainingMs = if (rawTargetRemainingMs < prevState.lastSmoothedRemainingMs) {
                rawTargetRemainingMs
            } else {
                prevState.lastSmoothedRemainingMs
            }
            dimensionStates[dimension] = DimensionState(
                lastSmoothedRemainingMs = upgradedRemainingMs,
                lastTimestampMs = currentTimestampMs,
                lastBatteryLevel = batteryLevelPercent,
                hasAuthoritativeLongTerm = true,
                lastActiveDurationMs = activeDurationMs ?: prevState.lastActiveDurationMs
            )
            return upgradedRemainingMs
        }

        val elapsedMs = currentTimestampMs - prevState.lastTimestampMs

        // 挂钟时间异常判定（时间倒流或跨越超过 24 小时）：重新确立基线
        if (elapsedMs < 0L || elapsedMs > MAX_VALID_ELAPSED_MS) {
            dimensionStates[dimension] = DimensionState(
                lastSmoothedRemainingMs = rawTargetRemainingMs,
                lastTimestampMs = currentTimestampMs,
                lastBatteryLevel = batteryLevelPercent,
                hasAuthoritativeLongTerm = hasAuthoritativeLongTerm || prevState.hasAuthoritativeLongTerm,
                lastActiveDurationMs = activeDurationMs
            )
            return rawTargetRemainingMs
        }

        // 1. 分维度独立时间衰减驱动：
        // 若具备本维度真实的累计物理活跃时长（如亮屏统计时长、息屏统计时长），
        // 严格只使用本维度的真实增量时长 activeDeltaMs 作为衰减驱动，彻底终结“息屏时狂扣亮屏、亮屏时狂扣息屏”的跨状态错位扣减；
        // 若未提供（如独立单测调用），兼容使用挂钟流逝 elapsedMs。
        val activeDeltaMs = if (activeDurationMs != null && prevState.lastActiveDurationMs != null) {
            max(0L, activeDurationMs - prevState.lastActiveDurationMs).coerceAtMost(elapsedMs)
        } else {
            elapsedMs
        }

        val effectiveRate = if (drainRateMultiplier.isFinite() && drainRateMultiplier > 0.0) {
            drainRateMultiplier.coerceIn(0.1, 10.0)
        } else {
            1.0
        }
        val naturalElapsedMs = (activeDeltaMs * effectiveRate).toLong()
        // 欠幅收拢阻尼保护：仅在具备真实分状态活跃时长连续轨迹、先前的残余寿命尚未自然耗尽，
        // 且平滑输出显著低于物理真值目标（如阶段性重载结束后恢复正常浏览）时，按 (prev / rawTarget)^2 减缓表显往下扣除速率，
        // 在保持严格单调非递增的同时阻止续航越扣越离谱（如跌穿至 01h43m）；若自然消耗已耗尽此前基线则直接进入归零破锁。
        val dampedElapsedMs = if (prevState.lastSmoothedRemainingMs <= naturalElapsedMs) {
            naturalElapsedMs
        } else if (!isRegimeChanging &&
            activeDurationMs != null &&
            prevState.lastActiveDurationMs != null &&
            rawTargetRemainingMs > 0L &&
            prevState.lastSmoothedRemainingMs < rawTargetRemainingMs - 120_000L &&
            effectiveRate <= 1.25
        ) {
            val deficitRatio = (prevState.lastSmoothedRemainingMs.toDouble() / rawTargetRemainingMs.toDouble()).coerceIn(0.05, 1.0)
            val dampedRate = (effectiveRate * deficitRatio * deficitRatio).coerceAtLeast(0.05)
            (activeDeltaMs * dampedRate).toLong()
        } else {
            naturalElapsedMs
        }
        val rawDecayedMs = max(0L, prevState.lastSmoothedRemainingMs - dampedElapsedMs)

        // 稳态物理锚定护栏：在具备分状态物理活跃时长轨迹、非重载突变且物理目标不超过当前表显输出时，
        // 绝不允许时间步长乘以估算倍率把衰减值扣减到跌破最新物理真实目标 rawTargetRemainingMs 以下，
        // 彻底消灭“先过度透支扣虚低 -> 后续触底归零突变暴涨反弹”的过山车现象！
        val decayedRemainingMs = if (!isRegimeChanging &&
            activeDurationMs != null &&
            prevState.lastActiveDurationMs != null &&
            rawTargetRemainingMs <= prevState.lastSmoothedRemainingMs
        ) {
            max(rawDecayedMs, rawTargetRemainingMs)
        } else {
            rawDecayedMs
        }
        val elapsedSec = elapsedMs / 1000.0

        // 核心物理真实性守卫：检测并彻底打破归零死锁陷阱（Zero Lockout Trap Guard）
        // 若先前时序记忆中的剩余时长经过自然流逝或长时间熄屏休眠后已归零或小于等于 0（decayedRemainingMs <= 0L），
        // 但底层客观硬件测量显示电池当前依然拥有物理可用电量与能量（rawTargetRemainingMs > 0L），
        // 说明先前的倒计时已自然走完或发生了跨时间休眠，物理客观真理拥有最高权威性；
        // 必须立即解除死锁，以当前真实物理目标 rawTargetRemainingMs 重新确立基线，坚决杜绝在电池有电时向 UI 伪造或输出 0L（即 "--"）。
        if (decayedRemainingMs <= 0L && rawTargetRemainingMs > 0L) {
            dimensionStates[dimension] = DimensionState(
                lastSmoothedRemainingMs = rawTargetRemainingMs,
                lastTimestampMs = currentTimestampMs,
                lastBatteryLevel = batteryLevelPercent,
                hasAuthoritativeLongTerm = hasAuthoritativeLongTerm || prevState.hasAuthoritativeLongTerm,
                lastActiveDurationMs = activeDurationMs
            )
            return rawTargetRemainingMs
        }

        // 2. 根据工况突变状态与目标差值执行非对称自适应阻尼滤波
        val smoothedMs = when {
            // Case A: 确认发生重载工况突变且物理目标续航显著缩短（如启动游戏）
            isRegimeChanging && rawTargetRemainingMs < decayedRemainingMs -> {
                val alpha = 1.0 - exp(-elapsedSec / TAU_HEAVY_SEC)
                val targetDiff = (rawTargetRemainingMs - decayedRemainingMs).toDouble()
                val blended = decayedRemainingMs + (alpha * targetDiff)
                blended.toLong().coerceIn(rawTargetRemainingMs, decayedRemainingMs)
            }

            // Case B: 处于退出突变后的连续衰减过渡期且目标变小
            recoveryDecayRatio > 0.0 && rawTargetRemainingMs < decayedRemainingMs -> {
                val effectiveTau = TAU_HEAVY_SEC + (1.0 - recoveryDecayRatio) * (TAU_STEADY_SEC - TAU_HEAVY_SEC)
                val alpha = 1.0 - exp(-elapsedSec / effectiveTau)
                val targetDiff = (rawTargetRemainingMs - decayedRemainingMs).toDouble()
                val blended = decayedRemainingMs + (alpha * targetDiff)
                blended.toLong().coerceIn(rawTargetRemainingMs, decayedRemainingMs)
            }

            // Case C: 稳态放电或工况持续加重（rawTargetRemainingMs <= decayedRemainingMs）
            rawTargetRemainingMs <= decayedRemainingMs -> {
                if (elapsedMs < 120_000L && activeDeltaMs > 0L) {
                    // 短时刷新（< 2 分钟）且本维度确实正在消耗：严格跟随自身增量时间自然流逝，过滤微小白噪声
                    decayedRemainingMs
                } else if (elapsedMs < 120_000L) {
                    // 短时刷新但本维度当前未消耗（例如亮屏期间看息屏）：保持防抖或温和向真实电量消耗靠拢
                    decayedRemainingMs
                } else {
                    // 长周期自然稳态收敛（挂钟 >= 2 分钟，涵盖息屏后其他维度电量同步跟进）
                    val alpha = 1.0 - exp(-elapsedSec / TAU_STEADY_SEC)
                    val targetDiff = (rawTargetRemainingMs - decayedRemainingMs).toDouble()
                    val blended = decayedRemainingMs + (alpha * targetDiff)
                    blended.toLong().coerceIn(rawTargetRemainingMs, decayedRemainingMs)
                }
            }

            // Case D: 物理目标续航变长（rawTargetRemainingMs > decayedRemainingMs，如退出游戏看小说、息屏待机）
            // 严格遵循「单向非递增准则（Monotonic Non-Increasing）」与「动态流速时间缩放」：
            // 在未接入外源物理充能时，严禁表显续航无故逆向升高；输出自然衰减后的 decayedRemainingMs
            else -> {
                decayedRemainingMs
            }
        }

        // 保存当前维度的连续时序状态
        dimensionStates[dimension] = DimensionState(
            lastSmoothedRemainingMs = smoothedMs,
            lastTimestampMs = currentTimestampMs,
            lastBatteryLevel = batteryLevelPercent,
            hasAuthoritativeLongTerm = hasAuthoritativeLongTerm || prevState.hasAuthoritativeLongTerm,
            lastActiveDurationMs = activeDurationMs ?: prevState.lastActiveDurationMs
        )

        return smoothedMs
    }
}
