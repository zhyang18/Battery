package com.battery.analysis.domain.capacity.estimator

import com.battery.analysis.domain.capacity.model.CapacitySample
import com.battery.analysis.domain.capacity.model.CounterConsistency
import com.battery.analysis.domain.capacity.model.CounterQuality
import com.battery.analysis.util.BatteryUnitNormalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 电量计硬件 CHARGE_COUNTER 交叉一致性检验结果实体。
 *
 * @property consistency 一致性判定状态 [CounterConsistency]
 * @property counterQuality Counter 硬件数据质量状态 [CounterQuality]
 * @property qIntegralMah 梯形微积分算得的有效放电净电量（mAh）
 * @property qCounterMah 电量计 CHARGE_COUNTER 差值算得的物理电量（mAh），若不支持则为 null
 * @property relativeDifferencePercent 相对偏差百分比（0.0 ~ 100.0%）
 * @property counterStartUah 有效起点处的电量计原始读数（uAh）
 * @property counterEndUah 有效终点处的电量计原始读数（uAh）
 * @property details 校验详细说明文字
 */
data class CounterConsistencyResult(
    val consistency: CounterConsistency,
    val counterQuality: CounterQuality,
    val qIntegralMah: Double,
    val qCounterMah: Double?,
    val relativeDifferencePercent: Double?,
    val counterStartUah: Long?,
    val counterEndUah: Long?,
    val details: String
)

/**
 * 放电电量计 CHARGE_COUNTER 交叉验证器（DischargeCounterConsistencyChecker）。
 *
 * 核心技术规范（遵循第二阶段 P1-B 补充指示）：
 * 1. 时间戳严格对齐：Counter 的起止点必须与有效放电积分起止点 [t_effective, t_end] 严格保持一致（第一次 99% 的历史读数），严禁从 100% 拔电处提前读取；
 * 2. 严格过滤 Sentinel 哨兵值：过滤 Integer.MIN_VALUE 与 Long.MIN_VALUE 及无效读数；
 * 3. 细分数据质量（CounterQuality）：识别 STALE（停滞不更新）、NON_MONOTONIC（逆向倒流）、RESET（异常清零回绕）、UNAVAILABLE（不支持）；
 * 4. 独立印证非篡改：仅用于检验库仑梯形积分的可信度，Counter 异常或不一致不直接否定电流积分，绝不用 Counter 强行篡改积分结果；
 * 5. 容差评定：正常单调情况下，相对偏差 DQ <= 5.0% 判定为 AGREE；DQ > 5.0% 判定为 DIVERGE。
 */
object DischargeCounterConsistencyChecker {

    /** 判定为一致的最大允许相对偏差百分比（5.0%） */
    const val MAX_AGREE_DIFFERENCE_PERCENT: Double = 5.0

    /** 放电期间允许 Counter 偶发微小跳变的最大反向容差（50,000 uAh = 50 mAh） */
    private const val MAX_ALLOWABLE_COUNTER_RISE_UAH: Long = 50_000L

    /** 判定 Counter 停滞（STALE）的最小积分电量门限（100 mAh） */
    private const val STALE_MIN_INTEGRAL_MAH: Double = 100.0

    /** 判定 Counter 停滞的最大读数变动阈值（5,000 uAh = 5 mAh） */
    private const val STALE_MAX_COUNTER_DELTA_UAH: Long = 5_000L

    /** 独立硬件库仑计模式最小认可物理放电电量（mAh），防止粗粒度量化停滞读数通过校验 */
    private const val STANDALONE_MIN_COUNTER_DELTA_MAH: Double = 50.0

    /**
     * 查找有效起点/终点处对应的硬件库仑计读数与换算后的毫安时值。
     * 优先严格取边界点自身读数；若边界点缺失，仅允许在 60 秒内且同一整数 SOC 下采纳最近邻读数，绝不跨 SOC 阶跃错位读取。
     *
     * @param effectiveSamples 有效放电采样序列
     * @param fromStart 是否查找起点（true 为起点，false 为终点）
     * @return Pair(原始 Counter 读数, 归一化后的 mAh 值)，不可用时返回 Pair(null, null)
     */
    private fun resolveBoundaryCounter(
        effectiveSamples: List<CapacitySample>,
        fromStart: Boolean
    ): Pair<Long?, Double?> {
        if (effectiveSamples.isEmpty()) return Pair(null, null)
        val anchor = if (fromStart) effectiveSamples.first() else effectiveSamples.last()
        val anchorSocPct = anchor.socFraction?.let { (it * 100.0).roundToInt() }

        val direct = anchor.chargeCounterUah
        if (isValidCounterReading(direct)) {
            val mah = BatteryUnitNormalizer.normalizeChargeCounterToMah(direct!!, anchorSocPct).toDouble()
            return Pair(direct, mah.takeIf { it > 0.0 })
        }

        val indices = if (fromStart) effectiveSamples.indices else effectiveSamples.indices.reversed()
        for (idx in indices) {
            val pt = effectiveSamples[idx]
            if (abs(pt.timestampMs - anchor.timestampMs) > 60_000L) break
            val ptSocPct = pt.socFraction?.let { (it * 100.0).roundToInt() }
            if (anchorSocPct != null && ptSocPct != null && ptSocPct != anchorSocPct) break
            val reading = pt.chargeCounterUah
            if (isValidCounterReading(reading)) {
                val mah = BatteryUnitNormalizer.normalizeChargeCounterToMah(reading!!, ptSocPct ?: anchorSocPct).toDouble()
                return Pair(reading, mah.takeIf { it > 0.0 })
            }
        }
        return Pair(null, null)
    }

    /**
     * 对有效放电区间的硬件 CHARGE_COUNTER 进行独立物理可用性审计（轨道 A）。
     * 用于在息屏省电导致软件采样存在时间断层时，校验硬件库仑计首尾差分是否单调、非停滞且处于合理物理区间。
     *
     * @param effectiveSamples 有效放电区间采样序列（起点已对齐至首次稳定低于 100% 的 t_effective）
     * @param effectiveDeltaSoc 有效 SOC 变化跨度（0.0 ~ 1.0）
     * @return 独立审计结果实体 [CounterConsistencyResult]
     */
    fun evaluateStandalone(
        effectiveSamples: List<CapacitySample>,
        effectiveDeltaSoc: Double
    ): CounterConsistencyResult {
        if (effectiveSamples.size < 2 || effectiveDeltaSoc <= 0.0) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.UNAVAILABLE,
                counterQuality = CounterQuality.UNAVAILABLE,
                qIntegralMah = 0.0,
                qCounterMah = null,
                relativeDifferencePercent = null,
                counterStartUah = null,
                counterEndUah = null,
                details = "有效采样点或 SOC 跨度不足，无法执行独立 Counter 评估"
            )
        }

        val (rawStart, startMah) = resolveBoundaryCounter(effectiveSamples, fromStart = true)
        val (rawEnd, endMah) = resolveBoundaryCounter(effectiveSamples, fromStart = false)
        if (rawStart == null || rawEnd == null || startMah == null || endMah == null) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.UNAVAILABLE,
                counterQuality = CounterQuality.UNAVAILABLE,
                qIntegralMah = 0.0,
                qCounterMah = null,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = "起点或终点缺失有效的 CHARGE_COUNTER 硬件读数"
            )
        }

        // 检查全序列中间有效读数是否单调递减，防止中途发生回绕、重置或异常逆向跳涨
        val nonNullStartMah: Double = startMah
        val nonNullEndMah: Double = endMah
        var prevValidMah: Double = nonNullStartMah
        for (sample in effectiveSamples) {
            val raw = sample.chargeCounterUah ?: continue
            if (!isValidCounterReading(raw)) continue
            val socPct = sample.socFraction?.let { (it * 100.0).roundToInt() }
            val curMah = BatteryUnitNormalizer.normalizeChargeCounterToMah(raw, socPct).toDouble()
            if (curMah > prevValidMah + 50.0) {
                return CounterConsistencyResult(
                    consistency = CounterConsistency.INVALID,
                    counterQuality = CounterQuality.NON_MONOTONIC,
                    qIntegralMah = 0.0,
                    qCounterMah = null,
                    relativeDifferencePercent = null,
                    counterStartUah = rawStart,
                    counterEndUah = rawEnd,
                    details = String.format(java.util.Locale.US, "CHARGE_COUNTER 序列发生非单调逆向跳涨(%.1f -> %.1f mAh)", prevValidMah, curMah)
                )
            }
            if (curMah < prevValidMah) {
                prevValidMah = curMah
            }
        }

        val qCounterMah = nonNullStartMah - nonNullEndMah
        if (qCounterMah <= 0.0) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.RESET,
                qIntegralMah = 0.0,
                qCounterMah = qCounterMah,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = "CHARGE_COUNTER 首尾差值非正，判定为未更新或发生回绕清零"
            )
        }

        if (effectiveDeltaSoc >= 0.10 && qCounterMah < STANDALONE_MIN_COUNTER_DELTA_MAH) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.STALE,
                qIntegralMah = 0.0,
                qCounterMah = qCounterMah,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = String.format(java.util.Locale.US, "CHARGE_COUNTER 停滞量化不足(跨度%.0f%% 变化仅 %.1f mAh)", effectiveDeltaSoc * 100.0, qCounterMah)
            )
        }

        val impliedFcc = qCounterMah / effectiveDeltaSoc
        if (impliedFcc < 500.0 || impliedFcc > 25000.0) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.RESET,
                qIntegralMah = 0.0,
                qCounterMah = qCounterMah,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = String.format(java.util.Locale.US, "CHARGE_COUNTER 推算容量(%.0f mAh)超出物理合理范围", impliedFcc)
            )
        }

        return CounterConsistencyResult(
            consistency = CounterConsistency.HARDWARE_ONLY,
            counterQuality = CounterQuality.NORMAL,
            qIntegralMah = qCounterMah,
            qCounterMah = qCounterMah,
            relativeDifferencePercent = 0.0,
            counterStartUah = rawStart,
            counterEndUah = rawEnd,
            details = String.format(java.util.Locale.US, "硬件库仑计独立差分: %.1f mAh (推算 FCC %.0f mAh)", qCounterMah, impliedFcc)
        )
    }

    /**
     * 对有效放电区间的梯形微积分电量与电量计 CHARGE_COUNTER 进行交叉一致性验证。
     *
     * @param effectiveSamples 有效放电积分采样点序列（起始点严格对齐 t_effective 处的首次低于 100% 采样点）
     * @param qIntegralMah 梯形微积分算得的有效物理电荷量（mAh）
     * @return 交叉一致性验证结果实体 [CounterConsistencyResult]
     */
    fun check(
        effectiveSamples: List<CapacitySample>,
        qIntegralMah: Double
    ): CounterConsistencyResult {
        if (effectiveSamples.size < 2 || qIntegralMah <= 0.0) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.UNAVAILABLE,
                counterQuality = CounterQuality.UNAVAILABLE,
                qIntegralMah = qIntegralMah,
                qCounterMah = null,
                relativeDifferencePercent = null,
                counterStartUah = null,
                counterEndUah = null,
                details = "有效放电采样点不足或积分电量为0，无法执行Counter比对"
            )
        }

        // 起点必须严格对应有效起点 t_effective 处的采样点（即首次 99% 的历史读数）
        val startSample = effectiveSamples.first()
        val endSample = effectiveSamples.last()

        val ccStart = startSample.chargeCounterUah
        val ccEnd = endSample.chargeCounterUah

        // 1. 严格过滤 Sentinel 哨兵值与不支持状态（严控起点严格对齐 effectiveSamples.first()）
        if (!isValidCounterReading(ccStart) || !isValidCounterReading(ccEnd)) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.UNAVAILABLE,
                counterQuality = CounterQuality.UNAVAILABLE,
                qIntegralMah = qIntegralMah,
                qCounterMah = null,
                relativeDifferencePercent = null,
                counterStartUah = ccStart,
                counterEndUah = ccEnd,
                details = "设备未上报有效的 CHARGE_COUNTER 硬件读数或命中哨兵值"
            )
        }

        val rawStart = ccStart!!
        val rawEnd = ccEnd!!
        val startSocPct = startSample.socFraction?.let { (it * 100.0).roundToInt() }
        val endSocPct = endSample.socFraction?.let { (it * 100.0).roundToInt() }
        val startMah = BatteryUnitNormalizer.normalizeChargeCounterToMah(rawStart, startSocPct).toDouble()
        val endMah = BatteryUnitNormalizer.normalizeChargeCounterToMah(rawEnd, endSocPct).toDouble()
        val qCounterMah = startMah - endMah

        // 2. 检测 Counter 停滞（STALE）：微积分已有显著累加（>=100mAh），但 Counter 读数几乎未刷新（< 5mAh）
        if (qIntegralMah >= STALE_MIN_INTEGRAL_MAH && abs(qCounterMah) < (STALE_MAX_COUNTER_DELTA_UAH / 1000.0)) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.STALE,
                qIntegralMah = qIntegralMah,
                qCounterMah = qCounterMah,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = String.format(java.util.Locale.US, "CHARGE_COUNTER 读数停滞未刷新(放电已达 %.1f mAh, Counter 变化仅 %.2f mAh)", qIntegralMah, qCounterMah)
            )
        }

        // 3. 检测非单调倒流（NON_MONOTONIC）：放电期间 Counter 明显反向增大（> 50 mAh）
        if (endMah > (startMah + (MAX_ALLOWABLE_COUNTER_RISE_UAH / 1000.0))) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.NON_MONOTONIC,
                qIntegralMah = qIntegralMah,
                qCounterMah = null,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = String.format(java.util.Locale.US, "CHARGE_COUNTER 发生非单调异常倒流(起点: %d uAh, 终点: %d uAh)", rawStart, rawEnd)
            )
        }

        // 4. 校验 Counter 放出电荷量有效性
        if (qCounterMah <= 0.0) {
            return CounterConsistencyResult(
                consistency = CounterConsistency.INVALID,
                counterQuality = CounterQuality.RESET,
                qIntegralMah = qIntegralMah,
                qCounterMah = qCounterMah,
                relativeDifferencePercent = null,
                counterStartUah = rawStart,
                counterEndUah = rawEnd,
                details = "CHARGE_COUNTER 差值非正，判定为硬件读数未更新或发生回绕清零"
            )
        }

        // 5. 计算相对偏差 DQ = (|Q_integral - Q_counter| / max(Q_integral, Q_counter)) * 100%
        val maxQ = max(qIntegralMah, qCounterMah)
        val diffPercent = if (maxQ > 0.0) {
            (abs(qIntegralMah - qCounterMah) / maxQ) * 100.0
        } else 0.0

        val consistency = if (diffPercent <= MAX_AGREE_DIFFERENCE_PERCENT) {
            CounterConsistency.AGREE
        } else {
            CounterConsistency.DIVERGE
        }

        val details = String.format(
            java.util.Locale.US,
            "积分: %.1f mAh, Counter: %.1f mAh, 相对偏差: %.2f%% (%s)",
            qIntegralMah, qCounterMah, diffPercent, consistency.name
        )

        return CounterConsistencyResult(
            consistency = consistency,
            counterQuality = CounterQuality.NORMAL,
            qIntegralMah = qIntegralMah,
            qCounterMah = qCounterMah,
            relativeDifferencePercent = diffPercent,
            counterStartUah = rawStart,
            counterEndUah = rawEnd,
            details = details
        )
    }

    /**
     * 校验 Counter 读数是否合法（排除 null、<=0 以及 Android 官方哨兵值 Integer.MIN_VALUE 和 Long.MIN_VALUE）。
     *
     * @param reading 原始读取值
     * @return 是否为有效的物理电量计读数
     */
    fun isValidCounterReading(reading: Long?): Boolean {
        if (reading == null) return false
        if (reading <= 0L) return false
        if (reading == Int.MIN_VALUE.toLong()) return false
        if (reading == Long.MIN_VALUE) return false
        return true
    }
}
